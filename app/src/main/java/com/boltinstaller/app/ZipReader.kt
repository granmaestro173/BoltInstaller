package com.boltinstaller.app

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.channels.WritableByteChannel
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream

class ZipEntryInfo(
    val name: String,
    val method: Int,
    val crc: Long,
    val compressedSize: Long,
    val size: Long,
    val localHeaderOffset: Long,
) {
    val isDirectory get() = name.endsWith("/")

    @Volatile
    internal var dataOffset = -1L
}

/**
 * Minimal random-access ZIP reader that works directly on a FileChannel (positional reads),
 * so content:// files never have to be copied or unpacked. Reads are thread-safe (pread),
 * which lets several splits stream into the install session in parallel.
 *
 * [base]/[length] describe a byte range of the channel, so an uncompressed APK stored
 * inside a bundle can be opened in place as its own ZIP.
 */
class ZipReader(val channel: FileChannel, private val base: Long, private val length: Long) {

    val entries: List<ZipEntryInfo> = readCentralDirectory()

    private fun readFully(pos: Long, n: Int): ByteBuffer {
        val b = ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN)
        var p = base + pos
        while (b.hasRemaining()) {
            val r = channel.read(b, p)
            if (r < 0) throw EOFException("Unexpected end of file")
            p += r
        }
        b.flip()
        return b
    }

    private fun u16(b: ByteBuffer, i: Int) = b.getShort(i).toInt() and 0xffff
    private fun u32(b: ByteBuffer, i: Int) = b.getInt(i).toLong() and 0xffffffffL

    private fun readCentralDirectory(): List<ZipEntryInfo> {
        if (length < 22) throw IOException("Not a ZIP/APK file")
        val tailLen = minOf(length, 22L + 65535L).toInt()
        val tailStart = length - tailLen
        val tail = readFully(tailStart, tailLen)
        var eocd = -1
        for (i in tailLen - 22 downTo 0) {
            if (tail.getInt(i) == 0x06054b50) { eocd = i; break }
        }
        if (eocd < 0) throw IOException("Not a ZIP/APK file")

        var count = u16(tail, eocd + 10).toLong()
        var cdSize = u32(tail, eocd + 12)
        var cdOff = u32(tail, eocd + 16)

        if (count == 0xffffL || cdSize == MAX32 || cdOff == MAX32) {
            val locPos = tailStart + eocd - 20
            if (locPos >= 0) {
                val loc = readFully(locPos, 20)
                if (loc.getInt(0) == 0x07064b50) {
                    val z = readFully(loc.getLong(8), 56)
                    if (z.getInt(0) == 0x06064b50) {
                        count = z.getLong(32)
                        cdSize = z.getLong(40)
                        cdOff = z.getLong(48)
                    }
                }
            }
        }
        if (cdSize > Int.MAX_VALUE || cdOff + cdSize > length) throw IOException("Corrupt ZIP central directory")

        val cd = readFully(cdOff, cdSize.toInt())
        val list = ArrayList<ZipEntryInfo>(count.coerceIn(0, 65536).toInt())
        var p = 0
        while (p + 46 <= cd.limit() && cd.getInt(p) == 0x02014b50) {
            val method = u16(cd, p + 10)
            val crc = u32(cd, p + 16)
            var csize = u32(cd, p + 20)
            var usize = u32(cd, p + 24)
            val nlen = u16(cd, p + 28)
            val xlen = u16(cd, p + 30)
            val clen = u16(cd, p + 32)
            var loff = u32(cd, p + 42)
            val nameBytes = ByteArray(nlen)
            cd.position(p + 46)
            cd.get(nameBytes)

            if (usize == MAX32 || csize == MAX32 || loff == MAX32) {
                var x = p + 46 + nlen
                val xEnd = x + xlen
                while (x + 4 <= xEnd) {
                    val id = u16(cd, x)
                    val sz = u16(cd, x + 2)
                    if (id == 1) {
                        var q = x + 4
                        if (usize == MAX32) { usize = cd.getLong(q); q += 8 }
                        if (csize == MAX32) { csize = cd.getLong(q); q += 8 }
                        if (loff == MAX32) { loff = cd.getLong(q) }
                        break
                    }
                    x += 4 + sz
                }
            }
            list.add(ZipEntryInfo(String(nameBytes, Charsets.UTF_8), method, crc, csize, usize, loff))
            p += 46 + nlen + xlen + clen
        }
        return list
    }

    /** Offset of the entry's data, relative to the channel start. */
    fun absoluteDataOffset(e: ZipEntryInfo): Long {
        if (e.dataOffset < 0) {
            val h = readFully(e.localHeaderOffset, 30)
            if (h.getInt(0) != 0x04034b50) throw IOException("Corrupt entry: ${e.name}")
            e.dataOffset = e.localHeaderOffset + 30 + u16(h, 26) + u16(h, 28)
        }
        return base + e.dataOffset
    }

    fun openStream(e: ZipEntryInfo): InputStream {
        val start = absoluteDataOffset(e)
        return when (e.method) {
            0 -> RangeInputStream(channel, start, e.size, pad = false)
            8 -> {
                val inflater = Inflater(true)
                object : InflaterInputStream(RangeInputStream(channel, start, e.compressedSize, pad = true), inflater, 1 shl 16) {
                    private var finished = false
                    override fun close() {
                        if (!finished) { finished = true; super.close(); inflater.end() }
                    }
                }
            }
            else -> throw IOException("Unsupported compression in ${e.name}")
        }
    }

    /** Copies the entry's stored bytes verbatim (no decompression). */
    fun transferRaw(e: ZipEntryInfo, dst: WritableByteChannel) {
        var pos = absoluteDataOffset(e)
        val end = pos + e.compressedSize
        while (pos < end) {
            val n = channel.transferTo(pos, end - pos, dst)
            if (n <= 0) throw IOException("Short transfer for ${e.name}")
            pos += n
        }
    }

    private class RangeInputStream(
        private val ch: FileChannel,
        private var pos: Long,
        private var remaining: Long,
        private val pad: Boolean,
    ) : InputStream() {
        private var padded = false

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) <= 0) -1 else one[0].toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (remaining <= 0) {
                // Inflater in "nowrap" mode may need one extra dummy byte.
                if (pad && !padded) { padded = true; b[off] = 0; return 1 }
                return -1
            }
            val bb = ByteBuffer.wrap(b, off, minOf(len.toLong(), remaining).toInt())
            val n = ch.read(bb, pos)
            if (n < 0) throw EOFException()
            pos += n
            remaining -= n
            return n
        }

        override fun available(): Int = minOf(remaining, Int.MAX_VALUE.toLong()).toInt()
    }

    companion object {
        const val MAX32 = 0xffffffffL
    }
}
