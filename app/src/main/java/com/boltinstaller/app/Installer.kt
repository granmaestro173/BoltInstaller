package com.boltinstaller.app

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

object Installer {
    const val EXTRA_SESSION = "com.boltinstaller.app.SESSION"
    const val EXTRA_OP = "com.boltinstaller.app.OP"
    const val OP_UNINSTALL = "uninstall"
    private const val UNINSTALL_REQUEST = -100

    /** Asks Android to uninstall [pkg]; the system shows its own confirmation dialog. */
    fun uninstall(ctx: Context, pkg: String) {
        val intent = Intent(ctx, InstallResultReceiver::class.java)
            .setPackage(ctx.packageName)
            .putExtra(EXTRA_OP, OP_UNINSTALL)
        var flags = PendingIntent.FLAG_UPDATE_CURRENT
        if (Build.VERSION.SDK_INT >= 31) flags = flags or PendingIntent.FLAG_MUTABLE
        val pending = PendingIntent.getBroadcast(ctx, UNINSTALL_REQUEST, intent, flags)
        ctx.packageManager.packageInstaller.uninstall(pkg, pending.intentSender)
    }
    private const val CHUNK = 8L shl 20

    /**
     * Streams the selected parts straight into a PackageInstaller session (several in parallel)
     * and commits it. Uncompressed data goes through FileChannel.transferTo, i.e. a kernel-side copy.
     */
    fun install(ctx: Context, src: PackageSource, parts: List<Part>, written: AtomicLong): Int {
        val installer = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        src.packageName?.let { params.setAppPackageName(it) }
        params.setSize(parts.sumOf { it.size })
        if (Build.VERSION.SDK_INT >= 26) params.setInstallReason(PackageManager.INSTALL_REASON_USER)
        // Lets Android skip the confirmation for updates of apps this installer installed before.
        if (Build.VERSION.SDK_INT >= 31) params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        if (Build.VERSION.SDK_INT >= 33) params.setPackageSource(PackageInstaller.PACKAGE_SOURCE_LOCAL_FILE)

        val sessionId = installer.createSession(params)
        val session = installer.openSession(sessionId)
        try {
            val threads = parts.size.coerceAtMost(Runtime.getRuntime().availableProcessors().coerceIn(2, 4))
            if (threads <= 1) {
                parts.forEach { writePart(session, it, written) }
            } else {
                val pool = Executors.newFixedThreadPool(threads)
                try {
                    parts.map { p -> pool.submit(Callable { writePart(session, p, written) }) }.forEach { it.get() }
                } catch (e: ExecutionException) {
                    throw e.cause ?: e
                } finally {
                    pool.shutdownNow()
                }
            }

            val intent = Intent(ctx, InstallResultReceiver::class.java)
                .setPackage(ctx.packageName)
                .putExtra(EXTRA_SESSION, sessionId)
            var flags = PendingIntent.FLAG_UPDATE_CURRENT
            if (Build.VERSION.SDK_INT >= 31) flags = flags or PendingIntent.FLAG_MUTABLE
            val pending = PendingIntent.getBroadcast(ctx, sessionId, intent, flags)
            session.commit(pending.intentSender)
            session.close()
            return sessionId
        } catch (t: Throwable) {
            try { session.abandon() } catch (_: Exception) { }
            throw t
        }
    }

    private fun writePart(session: PackageInstaller.Session, part: Part, written: AtomicLong) {
        session.openWrite(part.sessionName, 0, part.size).use { out ->
            val range = part.rawRange()
            val outChannel = (out as? FileOutputStream)?.channel
            if (range != null && outChannel != null) {
                var pos = range[0]
                val end = range[0] + range[1]
                while (pos < end) {
                    val n = part.channel.transferTo(pos, minOf(CHUNK, end - pos), outChannel)
                    if (n <= 0) { copyRange(part, pos, end, out, written); pos = end; break }
                    pos += n
                    written.addAndGet(n)
                }
            } else if (range != null) {
                copyRange(part, range[0], range[0] + range[1], out, written)
            } else {
                part.openStream().use { input ->
                    val buf = ByteArray(1 shl 20)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        written.addAndGet(n.toLong())
                    }
                }
            }
            out.flush()
            session.fsync(out)
        }
    }

    private fun copyRange(part: Part, from: Long, end: Long, out: OutputStream, written: AtomicLong) {
        val buf = java.nio.ByteBuffer.allocate(1 shl 20)
        var pos = from
        while (pos < end) {
            buf.clear()
            buf.limit(minOf(buf.capacity().toLong(), end - pos).toInt())
            val n = part.channel.read(buf, pos)
            if (n < 0) throw IOException("Unexpected end of file")
            out.write(buf.array(), 0, n)
            pos += n
            written.addAndGet(n.toLong())
        }
    }

    fun describeFailure(ctx: Context, status: Int, message: String?): String {
        val base = ctx.getString(
            when (status) {
                PackageInstaller.STATUS_FAILURE_ABORTED -> R.string.fail_aborted
                PackageInstaller.STATUS_FAILURE_BLOCKED -> R.string.fail_blocked
                PackageInstaller.STATUS_FAILURE_CONFLICT -> R.string.fail_conflict
                PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> R.string.fail_incompatible
                PackageInstaller.STATUS_FAILURE_INVALID -> R.string.fail_invalid
                PackageInstaller.STATUS_FAILURE_STORAGE -> R.string.fail_storage
                else -> R.string.fail_generic
            }
        )
        return if (message.isNullOrBlank()) base else "$base\n\n$message"
    }
}

object InstallEvents {
    interface Listener {
        fun onUserAction(confirm: Intent)
        fun onResult(sessionId: Int, status: Int, message: String?)
        fun onUninstallResult(status: Int, message: String?)
    }

    @Volatile
    var listener: Listener? = null
}

class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val sessionId = intent.getIntExtra(Installer.EXTRA_SESSION, -1)
        val listener = InstallEvents.listener

        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            val confirm: Intent = (if (Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
            } else {
                @Suppress("DEPRECATION") intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
            }) ?: return
            if (listener != null) {
                listener.onUserAction(confirm)
            } else {
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                try { ctx.startActivity(confirm) } catch (_: Exception) { }
            }
            return
        }

        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
        if (intent.getStringExtra(Installer.EXTRA_OP) == Installer.OP_UNINSTALL) {
            listener?.onUninstallResult(status, message)
            return
        }
        if (listener != null) {
            listener.onResult(sessionId, status, message)
        } else {
            val text = if (status == PackageInstaller.STATUS_SUCCESS) ctx.getString(R.string.installed_toast)
            else Installer.describeFailure(ctx, status, message)
            Toast.makeText(ctx, text, Toast.LENGTH_LONG).show()
        }
    }
}

object Prefs {
    const val REPLACE_OFF = 0
    const val REPLACE_ON_CONFLICT = 1
    const val REPLACE_ALWAYS = 2

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("bolt", Context.MODE_PRIVATE)

    fun replaceMode(ctx: Context): Int = prefs(ctx).getInt("replace_mode", REPLACE_ON_CONFLICT)

    fun setReplaceMode(ctx: Context, mode: Int) {
        prefs(ctx).edit().putInt("replace_mode", mode).apply()
    }

    fun replaceLabel(ctx: Context, mode: Int): String = ctx.getString(
        when (mode) {
            REPLACE_OFF -> R.string.replace_off
            REPLACE_ALWAYS -> R.string.replace_always
            else -> R.string.replace_conflict
        }
    )
}
