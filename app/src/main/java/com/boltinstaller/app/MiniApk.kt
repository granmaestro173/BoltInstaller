package com.boltinstaller.app

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.zip.CRC32
import java.util.zip.ZipInputStream

/**
 * Builds a tiny APK that contains only the manifest and resources (no code, libs or assets),
 * so Android can read the app name/icon/version in milliseconds without touching the
 * heavy parts of the package.
 */
object MiniApk {

    private fun keep(name: String) =
        name == "AndroidManifest.xml" || name == "resources.arsc" || name.startsWith("res/")

    /** Raw-copies entries out of a randomly accessible APK (fast path). */
    fun fromReader(reader: ZipReader, out: File) {
        FileOutputStream(out).use { fos ->
            val w = ZipWriter(fos.channel)
            for (e in reader.entries) {
                if (e.isDirectory || !keep(e.name)) continue
                w.add(e.name, e.method, e.crc, e.compressedSize, e.size) { dst -> reader.transferRaw(e, dst) }
            }
            w.finish()
        }
    }

    /** Streams a compressed APK once and keeps only the entries we need. */
    fun fromStream(input: InputStream, out: File) {
        ZipInputStream(BufferedInputStream(input, 1 shl 16)).use { zin ->
            FileOutputStream(out).use { fos ->
                val w = ZipWriter(fos.channel)
                val buf = ByteArrayOutputStream(1 shl 16)
                while (true) {
                    val e = zin.nextEntry ?: break
                    if (e.isDirectory || !keep(e.name)) continue
                    buf.reset()
                    zin.copyTo(buf, 1 shl 16)
                    val bytes = buf.toByteArray()
                    val crc = CRC32().apply { update(bytes) }.value
                    w.add(e.name, 0, crc, bytes.size.toLong(), bytes.size.toLong()) { dst ->
                        val bb = ByteBuffer.wrap(bytes)
                        while (bb.hasRemaining()) dst.write(bb)
                    }
                }
                w.finish()
            }
        }
    }

    private class ZipWriter(private val ch: FileChannel) {
        private class Rec(val name: ByteArray, val method: Int, val crc: Long, val csize: Long, val size: Long, val offset: Long)

        private val recs = ArrayList<Rec>()

        fun add(name: String, method: Int, crc: Long, csize: Long, size: Long, body: (FileChannel) -> Unit) {
            val nb = name.toByteArray(Charsets.UTF_8)
            val offset = ch.position()
            // Keep uncompressed entries 4-byte aligned (Android requires it for resources.arsc).
            val pad = if (method == 0) ((4 - ((offset + 30 + nb.size) % 4)) % 4).toInt() else 0
            val h = ByteBuffer.allocate(30 + nb.size + pad).order(ByteOrder.LITTLE_ENDIAN)
            h.putInt(0x04034b50)
            h.putShort(20)
            h.putShort(0x0800)
            h.putShort(method.toShort())
            h.putShort(0)
            h.putShort(0x21)
            h.putInt(crc.toInt())
            h.putInt(csize.toInt())
            h.putInt(size.toInt())
            h.putShort(nb.size.toShort())
            h.putShort(pad.toShort())
            h.put(nb)
            h.position(h.capacity())
            h.flip()
            while (h.hasRemaining()) ch.write(h)
            body(ch)
            recs.add(Rec(nb, method, crc, csize, size, offset))
        }

        fun finish() {
            val cdStart = ch.position()
            for (r in recs) {
                val c = ByteBuffer.allocate(46 + r.name.size).order(ByteOrder.LITTLE_ENDIAN)
                c.putInt(0x02014b50)
                c.putShort(20)
                c.putShort(20)
                c.putShort(0x0800)
                c.putShort(r.method.toShort())
                c.putShort(0)
                c.putShort(0x21)
                c.putInt(r.crc.toInt())
                c.putInt(r.csize.toInt())
                c.putInt(r.size.toInt())
                c.putShort(r.name.size.toShort())
                c.putShort(0)
                c.putShort(0)
                c.putShort(0)
                c.putShort(0)
                c.putInt(0)
                c.putInt(r.offset.toInt())
                c.put(r.name)
                c.flip()
                while (c.hasRemaining()) ch.write(c)
            }
            val cdSize = ch.position() - cdStart
            val e = ByteBuffer.allocate(22).order(ByteOrder.LITTLE_ENDIAN)
            e.putInt(0x06054b50)
            e.putShort(0)
            e.putShort(0)
            e.putShort(recs.size.toShort())
            e.putShort(recs.size.toShort())
            e.putInt(cdSize.toInt())
            e.putInt(cdStart.toInt())
            e.putShort(0)
            e.flip()
            while (e.hasRemaining()) ch.write(e)
        }
    }
}
