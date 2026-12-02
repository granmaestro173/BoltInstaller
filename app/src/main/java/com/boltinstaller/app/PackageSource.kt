package com.boltinstaller.app

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.OpenableColumns
import android.system.Os
import android.system.OsConstants
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.Locale

/**
 * An opened APK / XAPK / APKS / APKM / ZIP. Opening only reads the ZIP directory and a few
 * small metadata files — nothing is unpacked to storage.
 */
class PackageSource private constructor(
    val displayName: String,
    private val stream: FileInputStream,
    private val pfd: ParcelFileDescriptor?,
    private val directPath: String?,
    private val ownedFile: File?,
) : Closeable {

    val channel = stream.channel!!
    val sizeBytes: Long = channel.size()
    lateinit var outer: ZipReader
        private set
    var isBundle = false
        private set
    var formatName = "APK"
        private set
    val parts = ArrayList<Part>()
    val obb = ArrayList<ZipEntryInfo>()

    var packageName: String? = null
    var label: CharSequence? = null
    var versionName: String? = null
    var versionCode = -1L
    var icon: Drawable? = null
    var readMillis = 0L
        private set

    private val temps = ArrayList<File>()

    private fun load(ctx: Context) {
        val t0 = SystemClock.elapsedRealtime()
        outer = ZipReader(channel, 0, sizeBytes)
        val byName = outer.entries.associateBy { it.name }

        if (byName.containsKey("AndroidManifest.xml")) {
            formatName = "APK"
            parts.add(Part("base.apk", displayName, sizeBytes, SplitKind.BASE, "", channel, null, null))
            readPlainInfo(ctx)
        } else {
            isBundle = true
            formatName = when (displayName.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
                "xapk" -> "XAPK"
                "apks" -> "APKS"
                "apkm" -> "APKM"
                "zip" -> "ZIP"
                else -> "Bundle"
            }
            readMetadata(ctx, byName)

            var apks = outer.entries.filter { !it.isDirectory && it.name.endsWith(".apk", ignoreCase = true) }
            // bundletool .apks files also carry standalone/universal APKs; only splits/ are installable together.
            if (apks.any { it.name.startsWith("splits/") }) apks = apks.filter { it.name.startsWith("splits/") }
            if (apks.isEmpty()) throw IOException(ctx.getString(R.string.err_no_apks))

            val used = HashSet<String>()
            for (e in apks) {
                val (kind, q) = Splits.classify(e.name, packageName)
                var sn = e.name.substringAfterLast('/').replace(Regex("[^A-Za-z0-9._-]"), "_")
                while (!used.add(sn)) sn = "_$sn"
                parts.add(Part(sn, e.name, e.size, kind, q, channel, outer, e))
            }
            if (parts.none { it.kind == SplitKind.BASE }) {
                (parts.filter { it.kind == SplitKind.FEATURE }.maxByOrNull { it.size } ?: parts.maxByOrNull { it.size })
                    ?.kind = SplitKind.BASE
            }
            parts.sortBy { it.kind.ordinal }
            Splits.applySmartSelection(ctx, parts)

            obb.addAll(outer.entries.filter { !it.isDirectory && it.name.endsWith(".obb", ignoreCase = true) })

            if (label == null || icon == null || packageName == null || versionCode < 0) readBaseInfo(ctx)
        }
        readMillis = SystemClock.elapsedRealtime() - t0
    }

    /** XAPK manifest.json / APKM info.json / SAI meta: instant name, version and icon. */
    private fun readMetadata(ctx: Context, byName: Map<String, ZipEntryInfo>) {
        val metaEntry = listOf("manifest.json", "info.json", "meta.sai_v2.json", "meta.sai_v1.json")
            .firstNotNullOfOrNull { byName[it] }
        if (metaEntry != null && metaEntry.size < 4_000_000) {
            try {
                val json = JSONObject(outer.openStream(metaEntry).use { it.readBytes() }.toString(Charsets.UTF_8))
                fun str(vararg keys: String) = keys.firstNotNullOfOrNull { k -> json.optString(k).takeIf { it.isNotEmpty() } }
                packageName = str("package_name", "pname", "package")
                label = str("name", "app_name", "label")
                versionName = str("version_name", "release_version", "versionName")
                versionCode = str("version_code", "versioncode", "versionCode")?.toLongOrNull() ?: -1L
            } catch (_: Exception) { /* fall back to reading the base APK */ }
        }
        val iconEntry = byName["icon.png"] ?: byName["icon"]
        if (iconEntry != null && iconEntry.size < 8_000_000) {
            try {
                val bmp = outer.openStream(iconEntry).use { BitmapFactory.decodeStream(it) }
                if (bmp != null) icon = BitmapDrawable(ctx.resources, bmp)
            } catch (_: Exception) { }
        }
    }

    private fun readPlainInfo(ctx: Context) {
        val path = directPath ?: pfd?.let { "/proc/self/fd/${it.fd}" }
        if (path != null && parseArchive(ctx, path)) return
        val mini = tempFile(ctx, "mini")
        MiniApk.fromReader(outer, mini)
        parseArchive(ctx, mini.path)
    }

    private fun readBaseInfo(ctx: Context) {
        val base = parts.firstOrNull { it.kind == SplitKind.BASE } ?: return
        val e = outer.entries.firstOrNull { it.name == base.entryName } ?: return
        val mini = tempFile(ctx, "mini")
        try {
            if (e.method == 0) {
                MiniApk.fromReader(ZipReader(channel, outer.absoluteDataOffset(e), e.size), mini)
            } else {
                MiniApk.fromStream(outer.openStream(e), mini)
            }
            parseArchive(ctx, mini.path)
        } catch (_: Exception) { }
    }

    private fun parseArchive(ctx: Context, path: String): Boolean {
        val pm = ctx.packageManager
        val pi = try { pm.getPackageArchiveInfo(path, 0) } catch (_: Exception) { null } ?: return false
        val ai = pi.applicationInfo ?: return false
        ai.sourceDir = path
        ai.publicSourceDir = path
        if (packageName == null) packageName = pi.packageName
        if (versionName == null) versionName = pi.versionName
        if (versionCode < 0) {
            versionCode = if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else @Suppress("DEPRECATION") pi.versionCode.toLong()
        }
        if (label == null || label == packageName) label = try { ai.loadLabel(pm) } catch (_: Exception) { null }
        if (icon == null) icon = try { ai.loadIcon(pm) } catch (_: Exception) { null }
        return true
    }

    private fun tempFile(ctx: Context, prefix: String): File =
        File(ctx.cacheDir, "$prefix-${System.nanoTime()}.apk").also { temps.add(it) }

    /** Copies bundled OBB data to Android/obb after a successful install. Returns files copied. */
    fun copyObb(): Int {
        val pkg = packageName ?: return 0
        val root = Environment.getExternalStorageDirectory()
        var n = 0
        for (e in obb) {
            val rel = if (e.name.startsWith("Android/obb/", ignoreCase = true)) e.name.substring(12)
            else "$pkg/${e.name.substringAfterLast('/')}"
            if (rel.split('/').any { it == ".." }) continue
            val target = File(root, "Android/obb/$rel")
            target.parentFile?.mkdirs()
            val tmp = File(target.path + ".part")
            FileOutputStream(tmp).use { out ->
                if (e.method == 0) outer.transferRaw(e, out.channel)
                else outer.openStream(e).use { it.copyTo(out, 1 shl 20) }
            }
            target.delete()
            if (!tmp.renameTo(target)) throw IOException("Could not write ${target.path}")
            n++
        }
        return n
    }

    override fun close() {
        try { stream.close() } catch (_: Exception) { }
        temps.forEach { it.delete() }
        ownedFile?.delete()
    }

    companion object {
        fun open(ctx: Context, uri: Uri?, path: String?): PackageSource {
            if (path != null || uri?.scheme == "file") {
                val f = File(path ?: uri!!.path!!)
                return finish(ctx, PackageSource(f.name, FileInputStream(f), null, f.path, null))
            }
            requireNotNull(uri)
            val name = queryName(ctx, uri) ?: uri.lastPathSegment?.substringAfterLast('/') ?: "package.apk"
            val pfd = ctx.contentResolver.openFileDescriptor(uri, "r") ?: throw IOException("Can't open file")

            val seekable = try {
                Os.lseek(pfd.fileDescriptor, 0, OsConstants.SEEK_SET); true
            } catch (_: Exception) { false }

            if (seekable) {
                return finish(ctx, PackageSource(name, ParcelFileDescriptor.AutoCloseInputStream(pfd), pfd, null, null))
            }
            // Streamed source (pipe): we have to land it on disk once.
            val tmp = File(ctx.cacheDir, "incoming-${System.nanoTime()}.bin")
            try {
                ParcelFileDescriptor.AutoCloseInputStream(pfd).use { inp ->
                    FileOutputStream(tmp).use { out -> inp.copyTo(out, 1 shl 20) }
                }
            } catch (t: Throwable) { tmp.delete(); throw t }
            return finish(ctx, PackageSource(name, FileInputStream(tmp), null, tmp.path, tmp))
        }

        private fun finish(ctx: Context, src: PackageSource): PackageSource {
            try {
                src.load(ctx)
                return src
            } catch (t: Throwable) {
                src.close()
                throw t
            }
        }

        private fun queryName(ctx: Context, uri: Uri): String? = try {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst() && !c.isNull(0)) c.getString(0) else null
            }
        } catch (_: Exception) { null }

        fun installedVersion(pm: PackageManager, pkg: String): Pair<String?, Long>? = try {
            val pi = pm.getPackageInfo(pkg, 0)
            pi.versionName to (if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else @Suppress("DEPRECATION") pi.versionCode.toLong())
        } catch (_: PackageManager.NameNotFoundException) { null }
    }
}
