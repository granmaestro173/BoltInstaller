package com.boltinstaller.app

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

class InstallActivity : Activity(), InstallEvents.Listener {

    private val ui = Handler(Looper.getMainLooper())
    private val bg = Executors.newSingleThreadExecutor()
    private var source: PackageSource? = null
    private var sessionId = -1
    private val written = AtomicLong()
    private var totalBytes = 0L
    private var installStart = 0L
    private var busy = false
    private var pendingInstall = false
    private var obbPermissionAsked = false
    private var autoReplaceTried = false

    private lateinit var loading: View
    private lateinit var content: View
    private lateinit var icon: ImageView
    private lateinit var label: TextView
    private lateinit var pkg: TextView
    private lateinit var version: TextView
    private lateinit var state: TextView
    private lateinit var meta: TextView
    private lateinit var replaceBox: CheckBox
    private lateinit var splitsTitle: TextView
    private lateinit var splits: LinearLayout
    private lateinit var progress: ProgressBar
    private lateinit var progressText: TextView
    private lateinit var result: TextView
    private lateinit var secondary: Button
    private lateinit var primary: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_install)
        loading = findViewById(R.id.loading)
        content = findViewById(R.id.content)
        icon = findViewById(R.id.icon)
        label = findViewById(R.id.label)
        pkg = findViewById(R.id.pkg)
        version = findViewById(R.id.version)
        state = findViewById(R.id.state)
        meta = findViewById(R.id.meta)
        replaceBox = findViewById(R.id.replaceBox)
        splitsTitle = findViewById(R.id.splitsTitle)
        splits = findViewById(R.id.splits)
        progress = findViewById(R.id.progress)
        progressText = findViewById(R.id.progressText)
        result = findViewById(R.id.result)
        secondary = findViewById(R.id.secondary)
        primary = findViewById(R.id.primary)

        secondary.setOnClickListener { finish() }
        primary.isEnabled = false
        InstallEvents.listener = this

        val path = intent.getStringExtra(EXTRA_PATH)
        val uri: Uri? = intent.data ?: streamExtra(intent)
        if (uri == null && path == null) {
            showError(getString(R.string.err_no_file))
            return
        }
        bg.execute {
            try {
                val src = PackageSource.open(applicationContext, uri, path)
                ui.post {
                    if (isDestroyed) src.close() else { source = src; showInfo(src) }
                }
            } catch (t: Throwable) {
                ui.post { showError(getString(R.string.err_read, t.message ?: t.javaClass.simpleName)) }
            }
        }
    }

    private fun streamExtra(i: Intent): Uri? {
        if (i.action != Intent.ACTION_SEND) return null
        return if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        else @Suppress("DEPRECATION") i.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
    }

    private fun showInfo(src: PackageSource) {
        loading.visibility = View.GONE
        content.visibility = View.VISIBLE
        src.icon?.let { icon.setImageDrawable(it) }
        label.text = src.label ?: src.displayName
        pkg.text = src.packageName ?: src.displayName
        version.text = when {
            src.versionName != null && src.versionCode >= 0 -> getString(R.string.version_fmt, src.versionName, src.versionCode)
            src.versionName != null -> src.versionName
            else -> ""
        }

        val installed = src.packageName?.let { PackageSource.installedVersion(packageManager, it) }
        state.text = when {
            installed == null -> getString(R.string.state_new)
            src.versionCode < 0 || src.versionCode == installed.second -> getString(R.string.state_reinstall)
            src.versionCode > installed.second -> getString(R.string.state_update, installed.first ?: installed.second.toString())
            else -> getString(R.string.state_downgrade, installed.first ?: installed.second.toString())
        }

        val canReplace = installed != null && src.packageName != packageName
        replaceBox.visibility = if (canReplace) View.VISIBLE else View.GONE
        replaceBox.isChecked = canReplace && Prefs.replaceMode(this) == Prefs.REPLACE_ALWAYS

        if (src.isBundle) {
            splitsTitle.visibility = View.VISIBLE
            splits.removeAllViews()
            for (p in src.parts) {
                val cb = layoutInflater.inflate(R.layout.item_split, splits, false) as CheckBox
                cb.text = getString(R.string.split_row, Splits.describe(this, p), Format.size(p.size))
                cb.isChecked = p.selected || p.kind == SplitKind.BASE
                cb.isEnabled = p.kind != SplitKind.BASE
                cb.setOnCheckedChangeListener { _, checked -> p.selected = checked; updateMeta(src) }
                splits.addView(cb)
            }
        }
        updateMeta(src)
        primary.setText(R.string.install)
        primary.isEnabled = true
        primary.setOnClickListener { startInstall() }
    }

    private fun updateMeta(src: PackageSource) {
        val sb = StringBuilder()
        sb.append(src.formatName).append(" · ").append(Format.size(src.sizeBytes))
        if (src.isBundle) {
            val sel = src.parts.filter { it.selected }
            sb.append('\n').append(getString(R.string.meta_splits, sel.size, src.parts.size, Format.size(sel.sumOf { it.size })))
        }
        if (src.obb.isNotEmpty()) sb.append('\n').append(getString(R.string.meta_obb, src.obb.size))
        sb.append('\n').append(getString(R.string.meta_read, src.readMillis))
        meta.text = sb
    }

    private fun startInstall() {
        val src = source ?: return
        if (busy) return
        if (Build.VERSION.SDK_INT >= 26 && !packageManager.canRequestPackageInstalls()) {
            pendingInstall = true
            Toast.makeText(this, R.string.allow_install_toast, Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
            return
        }
        if (src.obb.isNotEmpty() && Build.VERSION.SDK_INT <= 29 && !obbPermissionAsked &&
            checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            obbPermissionAsked = true
            pendingInstall = true
            requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), REQ_STORAGE)
            return
        }

        val target = src.packageName
        if (replaceBox.visibility == View.VISIBLE && replaceBox.isChecked && target != null &&
            PackageSource.installedVersion(packageManager, target) != null
        ) {
            beginUninstall(target)
            return
        }

        val parts = src.parts.filter { it.selected || it.kind == SplitKind.BASE }
        busy = true
        replaceBox.isEnabled = false
        primary.isEnabled = false
        secondary.isEnabled = false
        for (i in 0 until splits.childCount) splits.getChildAt(i).isEnabled = false
        result.visibility = View.GONE
        progress.visibility = View.VISIBLE
        progressText.visibility = View.VISIBLE
        progress.isIndeterminate = false
        progress.max = 1000
        progress.progress = 0
        totalBytes = parts.sumOf { it.size }.coerceAtLeast(1)
        written.set(0)
        installStart = SystemClock.elapsedRealtime()
        ui.post(ticker)

        bg.execute {
            try {
                val sid = Installer.install(applicationContext, src, parts, written)
                ui.post {
                    if (sessionId == -1) sessionId = sid
                    progress.isIndeterminate = true
                    progressText.setText(R.string.waiting_system)
                }
            } catch (t: Throwable) {
                ui.post { onFinished(false, getString(R.string.err_install, t.message ?: t.javaClass.simpleName), null) }
            }
        }
    }

    private val ticker = object : Runnable {
        override fun run() {
            if (!busy || progress.isIndeterminate) return
            val w = written.get()
            val secs = (SystemClock.elapsedRealtime() - installStart).coerceAtLeast(1) / 1000.0
            progress.progress = (w * 1000 / totalBytes).toInt()
            progressText.text = getString(R.string.progress_fmt, Format.size(w), Format.size(totalBytes), Format.size((w / secs).toLong()))
            ui.postDelayed(this, 50)
        }
    }

    override fun onResume() {
        super.onResume()
        if (pendingInstall && (Build.VERSION.SDK_INT < 26 || packageManager.canRequestPackageInstalls())) {
            pendingInstall = false
            startInstall()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_STORAGE && pendingInstall) {
            pendingInstall = false
            startInstall()
        }
    }

    /** Uninstalls the current version, then installs the new file when Android reports success. */
    private fun beginUninstall(pkgName: String) {
        busy = true
        primary.isEnabled = false
        secondary.isEnabled = false
        replaceBox.isEnabled = false
        for (i in 0 until splits.childCount) splits.getChildAt(i).isEnabled = false
        result.visibility = View.GONE
        progress.visibility = View.VISIBLE
        progress.isIndeterminate = true
        progressText.visibility = View.VISIBLE
        progressText.setText(R.string.uninstalling)
        try {
            Installer.uninstall(applicationContext, pkgName)
        } catch (e: Exception) {
            onFinished(false, getString(R.string.uninstall_failed, e.message ?: ""), null)
        }
    }

    override fun onUninstallResult(status: Int, message: String?) {
        ui.post {
            if (status == PackageInstaller.STATUS_SUCCESS) {
                busy = false
                replaceBox.isChecked = false
                replaceBox.visibility = View.GONE
                state.setText(R.string.state_new)
                startInstall()
            } else {
                val why = if (status == PackageInstaller.STATUS_FAILURE_ABORTED) getString(R.string.fail_aborted) else message ?: ""
                onFinished(false, getString(R.string.uninstall_failed, why), null)
            }
        }
    }

    override fun onUserAction(confirm: Intent) {
        ui.post {
            try { startActivity(confirm) } catch (e: Exception) { onFinished(false, e.message ?: "", null) }
        }
    }

    override fun onResult(sessionId: Int, status: Int, message: String?) {
        ui.post {
            if (this.sessionId != -1 && sessionId != this.sessionId) return@post
            if (status == PackageInstaller.STATUS_SUCCESS) {
                val src = source
                if (src != null && src.obb.isNotEmpty()) {
                    progressText.setText(R.string.copying_obb)
                    bg.execute {
                        val note = try {
                            getString(R.string.obb_done, src.copyObb())
                        } catch (t: Throwable) {
                            getString(R.string.obb_failed, t.message ?: "")
                        }
                        ui.post { onFinished(true, null, note) }
                    }
                } else {
                    onFinished(true, null, null)
                }
            } else {
                val pkgName = source?.packageName
                if (status == PackageInstaller.STATUS_FAILURE_CONFLICT && !autoReplaceTried && pkgName != null &&
                    pkgName != packageName && Prefs.replaceMode(this) != Prefs.REPLACE_OFF &&
                    PackageSource.installedVersion(packageManager, pkgName) != null
                ) {
                    autoReplaceTried = true
                    beginUninstall(pkgName)
                } else {
                    onFinished(false, Installer.describeFailure(this, status, message), status)
                }
            }
        }
    }

    private fun onFinished(success: Boolean, error: String?, extra: Any?) {
        busy = false
        sessionId = -1
        progress.visibility = View.GONE
        progressText.visibility = View.GONE
        result.visibility = View.VISIBLE
        secondary.isEnabled = true
        replaceBox.isEnabled = true
        val src = source
        if (success) {
            val secs = (SystemClock.elapsedRealtime() - installStart) / 1000.0
            var text = getString(R.string.installed_in, secs)
            if (extra is String) text += "\n$extra"
            result.text = text
            result.setTextColor(getColor(R.color.accent))
            secondary.setText(R.string.done)
            val launch = src?.packageName?.let { packageManager.getLaunchIntentForPackage(it) }
            if (launch != null) {
                primary.setText(R.string.open)
                primary.isEnabled = true
                primary.setOnClickListener { startActivity(launch); finish() }
            } else {
                primary.visibility = View.GONE
            }
        } else {
            result.text = error
            result.setTextColor(getColor(R.color.danger))
            for (i in 0 until splits.childCount) {
                val v = splits.getChildAt(i)
                v.isEnabled = src?.parts?.getOrNull(i)?.kind != SplitKind.BASE
            }
            val pkgName = src?.packageName
            if (extra == PackageInstaller.STATUS_FAILURE_CONFLICT && pkgName != null &&
                PackageSource.installedVersion(packageManager, pkgName) != null
            ) {
                primary.setText(R.string.uninstall_existing)
                primary.isEnabled = true
                primary.setOnClickListener {
                    startActivity(Intent(Intent.ACTION_DELETE, Uri.parse("package:$pkgName")))
                    primary.setText(R.string.install)
                    primary.setOnClickListener { startInstall() }
                }
            } else if (src != null) {
                primary.setText(R.string.retry)
                primary.isEnabled = true
                primary.setOnClickListener { startInstall() }
            }
        }
    }

    private fun showError(msg: String) {
        loading.visibility = View.GONE
        content.visibility = View.VISIBLE
        label.setText(R.string.cant_open)
        pkg.text = ""
        version.text = ""
        state.visibility = View.GONE
        meta.text = ""
        result.visibility = View.VISIBLE
        result.text = msg
        result.setTextColor(getColor(R.color.danger))
        primary.visibility = View.GONE
        secondary.setText(R.string.close)
    }

    override fun onDestroy() {
        super.onDestroy()
        if (InstallEvents.listener === this) InstallEvents.listener = null
        ui.removeCallbacksAndMessages(null)
        val src = source
        source = null
        // Let a running session write finish; the closing task queues behind it.
        bg.execute { src?.close() }
        bg.shutdown()
    }

    companion object {
        const val EXTRA_PATH = "com.boltinstaller.app.PATH"
        private const val REQ_STORAGE = 7
    }
}
