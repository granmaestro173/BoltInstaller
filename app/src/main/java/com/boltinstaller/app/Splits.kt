package com.boltinstaller.app

import android.content.Context
import android.os.Build
import java.io.InputStream
import java.nio.channels.FileChannel
import java.util.Locale

enum class SplitKind { BASE, FEATURE, ABI, DENSITY, LANGUAGE, OTHER }

/** One APK that will be written into the install session. */
class Part(
    val sessionName: String,
    val entryName: String,
    val size: Long,
    var kind: SplitKind,
    val qualifier: String,
    val channel: FileChannel,
    private val reader: ZipReader?,
    private val entry: ZipEntryInfo?,
) {
    var selected = true

    /** (absolute offset, length) when the bytes can be copied verbatim with zero decompression. */
    fun rawRange(): LongArray? = when {
        entry == null -> longArrayOf(0L, size)
        entry.method == 0 -> longArrayOf(reader!!.absoluteDataOffset(entry), entry.size)
        else -> null
    }

    fun openStream(): InputStream = reader!!.openStream(entry!!)
}

object Splits {
    private val ABIS = setOf("armeabi", "armeabi_v7a", "arm64_v8a", "x86", "x86_64", "mips", "mips64", "riscv64")
    private val DPI = mapOf(
        "ldpi" to 120, "mdpi" to 160, "tvdpi" to 213, "hdpi" to 240,
        "xhdpi" to 320, "xxhdpi" to 480, "xxxhdpi" to 640,
    )
    private val LANG = Regex("^[a-z]{2,3}([_-][a-z0-9]{2,8})?$")

    private fun byQualifier(q: String): SplitKind = when {
        q in ABIS -> SplitKind.ABI
        q in DPI -> SplitKind.DENSITY
        LANG.matches(q) -> SplitKind.LANGUAGE
        else -> SplitKind.OTHER
    }

    /** Works for XAPK/APKM ("config.arm64_v8a.apk", "split_config.xxhdpi.apk") and bundletool APKS ("base-en.apk"). */
    fun classify(path: String, packageName: String?): Pair<SplitKind, String> {
        val n = path.substringAfterLast('/').lowercase(Locale.ROOT).removeSuffix(".apk")
        if (n == "base" || n == "base-master" || (packageName != null && n == packageName.lowercase(Locale.ROOT))) {
            return SplitKind.BASE to ""
        }
        val c = n.lastIndexOf("config.")
        if (c >= 0) {
            val q = n.substring(c + 7)
            return byQualifier(q) to q
        }
        val dash = n.lastIndexOf('-')
        if (dash > 0) {
            val q = n.substring(dash + 1)
            if (q == "master") return SplitKind.FEATURE to n.substring(0, dash)
            val k = byQualifier(q)
            if (k != SplitKind.OTHER) return k to q
        }
        return SplitKind.FEATURE to n.removePrefix("split_")
    }

    /** Pre-selects only the splits this device needs: one CPU type, one screen density, its languages. */
    fun applySmartSelection(ctx: Context, parts: List<Part>) {
        val abiParts = parts.filter { it.kind == SplitKind.ABI }
        if (abiParts.isNotEmpty()) {
            val have = abiParts.map { it.qualifier }.toSet()
            val pick = Build.SUPPORTED_ABIS
                .map { it.replace('-', '_').lowercase(Locale.ROOT) }
                .firstOrNull { it in have }
            abiParts.forEach { it.selected = pick == null || it.qualifier == pick }
        }

        val dParts = parts.filter { it.kind == SplitKind.DENSITY }
        if (dParts.isNotEmpty()) {
            val dev = ctx.resources.displayMetrics.densityDpi
            val avail = dParts.map { it.qualifier }.distinct().sortedBy { DPI.getValue(it) }
            val pick = avail.firstOrNull { DPI.getValue(it) >= dev } ?: avail.last()
            dParts.forEach { it.selected = it.qualifier == pick }
        }

        val lParts = parts.filter { it.kind == SplitKind.LANGUAGE }
        if (lParts.isNotEmpty()) {
            val locales = ctx.resources.configuration.locales
            val want = HashSet<String>()
            for (i in 0 until locales.size()) want.add(locales[i].language.lowercase(Locale.ROOT))
            fun lang(q: String) = q.split('_', '-')[0]
            val matched = lParts.filter { lang(it.qualifier) in want }
            val keep = matched.ifEmpty { lParts.filter { lang(it.qualifier) == "en" }.ifEmpty { lParts } }.toSet()
            lParts.forEach { it.selected = it in keep }
        }
    }

    fun describe(ctx: Context, p: Part): String = when (p.kind) {
        SplitKind.BASE -> ctx.getString(R.string.split_base)
        SplitKind.FEATURE -> ctx.getString(R.string.split_feature, p.qualifier)
        SplitKind.ABI -> ctx.getString(R.string.split_abi, p.qualifier.replace('_', '-'))
        SplitKind.DENSITY -> ctx.getString(R.string.split_density, p.qualifier)
        SplitKind.LANGUAGE -> ctx.getString(R.string.split_language, Locale.forLanguageTag(p.qualifier.replace('_', '-')).displayName.ifEmpty { p.qualifier })
        SplitKind.OTHER -> p.entryName.substringAfterLast('/')
    }
}
