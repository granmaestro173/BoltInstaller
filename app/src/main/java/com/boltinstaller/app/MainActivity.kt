package com.boltinstaller.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.format.DateUtils
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : Activity() {

    private val ui = Handler(Looper.getMainLooper())
    private val bg = Executors.newSingleThreadExecutor()
    private val adapter = FileAdapter()
    private lateinit var permCard: View
    private lateinit var status: TextView
    private var scanToken = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        permCard = findViewById(R.id.permCard)
        status = findViewById(R.id.status)

        findViewById<Button>(R.id.openFile).setOnClickListener { pickFile() }
        findViewById<Button>(R.id.grant).setOnClickListener { requestAccess() }
        findViewById<Button>(R.id.playProtect).setOnClickListener { openPlayProtectSettings() }
        val replaceValue = findViewById<TextView>(R.id.replaceValue)
        replaceValue.text = Prefs.replaceLabel(this, Prefs.replaceMode(this))
        findViewById<View>(R.id.replaceRow).setOnClickListener {
            val modes = intArrayOf(Prefs.REPLACE_OFF, Prefs.REPLACE_ON_CONFLICT, Prefs.REPLACE_ALWAYS)
            AlertDialog.Builder(this)
                .setTitle(R.string.replace_title)
                .setSingleChoiceItems(
                    modes.map { Prefs.replaceLabel(this, it) }.toTypedArray(),
                    modes.indexOf(Prefs.replaceMode(this)),
                ) { dialog, which ->
                    Prefs.setReplaceMode(this, modes[which])
                    replaceValue.text = Prefs.replaceLabel(this, modes[which])
                    dialog.dismiss()
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }

        val list = findViewById<ListView>(R.id.list)
        list.adapter = adapter
        list.emptyView = findViewById(R.id.empty)
        list.setOnItemClickListener { _, _, pos, _ ->
            startActivity(Intent(this, InstallActivity::class.java).putExtra(InstallActivity.EXTRA_PATH, adapter.getItem(pos).path))
        }
        list.setOnItemLongClickListener { _, _, pos, _ -> confirmDelete(adapter.getItem(pos)); true }
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun hasAccess(): Boolean =
        if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    private fun refresh() {
        if (!hasAccess()) {
            permCard.visibility = View.VISIBLE
            status.setText(R.string.scan_need_access)
            adapter.set(emptyList())
            return
        }
        permCard.visibility = View.GONE
        val token = ++scanToken
        bg.execute {
            val t0 = SystemClock.elapsedRealtime()
            val files = Scanner.scan()
            val ms = SystemClock.elapsedRealtime() - t0
            ui.post {
                if (token != scanToken || isDestroyed) return@post
                adapter.set(files)
                status.text = resources.getQuantityString(R.plurals.scan_result, files.size, files.size, ms)
            }
        }
    }

    /** Opens Play Protect's settings screen (inside Google Play services), with fallbacks. */
    private fun openPlayProtectSettings() {
        val candidates = listOf(
            Intent().setClassName("com.google.android.gms", "com.google.android.gms.security.settings.VerifyAppsSettingsActivity"),
            Intent("com.google.android.gms.settings.VERIFY_APPS_SETTINGS"),
        )
        for (i in candidates) {
            try {
                startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                Toast.makeText(this, R.string.play_protect_toast, Toast.LENGTH_LONG).show()
                return
            } catch (_: Exception) { }
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.play_protect_title)
            .setMessage(R.string.play_protect_manual)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun requestAccess() {
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
            } catch (_: Exception) {
                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }
        } else {
            requestPermissions(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE), 1)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        refresh()
    }

    private fun pickFile() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("*/*")
        @Suppress("DEPRECATION")
        startActivityForResult(i, REQ_PICK)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (requestCode == REQ_PICK && resultCode == RESULT_OK && uri != null) {
            startActivity(
                Intent(this, InstallActivity::class.java)
                    .setData(uri)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            )
        }
    }

    private fun confirmDelete(f: File) {
        AlertDialog.Builder(this)
            .setTitle(R.string.delete_title)
            .setMessage(f.name)
            .setPositiveButton(R.string.delete) { _, _ -> f.delete(); refresh() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    override fun onDestroy() {
        super.onDestroy()
        bg.shutdownNow()
    }

    private inner class FileAdapter : BaseAdapter() {
        private var items: List<File> = emptyList()
        private val sizes = HashMap<String, Long>()
        private val times = HashMap<String, Long>()

        fun set(list: List<File>) {
            items = list
            sizes.clear(); times.clear()
            notifyDataSetChanged()
        }

        override fun getCount() = items.size
        override fun getItem(position: Int) = items[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val v = convertView ?: layoutInflater.inflate(R.layout.item_file, parent, false)
            val f = items[position]
            val size = sizes.getOrPut(f.path) { f.length() }
            val time = times.getOrPut(f.path) { f.lastModified() }
            v.findViewById<TextView>(R.id.badge).text = f.extension.uppercase(Locale.ROOT)
            v.findViewById<TextView>(R.id.name).text = f.name
            v.findViewById<TextView>(R.id.sub).text = getString(
                R.string.file_meta,
                Format.size(size),
                DateUtils.getRelativeTimeSpanString(time, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS),
                f.parentFile?.name ?: "",
            )
            return v
        }
    }

    companion object {
        private const val REQ_PICK = 42
    }
}

object Scanner {
    private val EXTS = setOf("apk", "xapk", "apks", "apkm")

    fun scan(): List<File> {
        val root = Environment.getExternalStorageDirectory()
        val out = ArrayList<File>()
        val seen = HashSet<String>()

        fun walk(dir: File, depth: Int) {
            val list = dir.listFiles() ?: return
            for (f in list) {
                val n = f.name
                if (n.startsWith(".")) continue
                val dot = n.lastIndexOf('.')
                if (dot > 0 && n.substring(dot + 1).lowercase(Locale.ROOT) in EXTS) {
                    if (f.isFile && seen.add(f.path)) out.add(f)
                } else if (depth > 0 && f.isDirectory && !(dir == root && n == "Android")) {
                    walk(f, depth - 1)
                }
            }
        }

        walk(root, 0)
        for (d in listOf(Environment.DIRECTORY_DOWNLOADS, Environment.DIRECTORY_DOCUMENTS, "Telegram", "Bluetooth", "APKs")) {
            walk(File(root, d), 4)
        }
        walk(File(root, "Android/media/org.telegram.messenger"), 4)
        val mtime = out.associateWith { it.lastModified() }
        return out.sortedByDescending { mtime[it] }
    }
}

object Format {
    fun size(b: Long): String = when {
        b < 1024 -> "$b B"
        b < 1024L * 1024 -> String.format(Locale.US, "%.0f KB", b / 1024.0)
        b < 1024L * 1024 * 1024 -> String.format(Locale.US, "%.1f MB", b / 1048576.0)
        else -> String.format(Locale.US, "%.2f GB", b / 1073741824.0)
    }
}
