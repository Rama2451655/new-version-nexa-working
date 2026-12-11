package com.triovision.foldersync

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.text.format.Formatter
import android.view.View
import android.view.WindowManager
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import com.google.android.material.chip.Chip
import com.google.android.material.snackbar.Snackbar
import com.triovision.foldersync.databinding.ActivityMainBinding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {

    companion object {
        private const val DEFAULT_HELPER = "Leave empty to use the OneDrive root"
    }

    private class Item(val file: File, val size: Long, val display: String, val remotePath: String)

    private lateinit var b: ActivityMainBinding
    private lateinit var store: TokenStore
    private lateinit var auth: AuthManager
    private lateinit var graph: GraphClient

    private val folders = mutableListOf<String>()
    private val logLines = ArrayDeque<String>()
    private var uploadJob: Job? = null
    private var busy = false

    private val prefs by lazy { getSharedPreferences("settings", Context.MODE_PRIVATE) }

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { updateControls() }

    private val pickFolders =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
            if (r.resultCode == RESULT_OK) {
                val list = r.data?.getStringArrayListExtra("folders") ?: arrayListOf()
                // drop folders that are already inside another selected folder
                val clean = list.filter { p -> list.none { o -> o != p && p.startsWith("$o/") } }
                folders.clear()
                folders.addAll(clean)
                saveFolders()
                renderFolders()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)

        val http = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS)
            .build()
        store = TokenStore(this)
        auth = AuthManager(store, http)
        graph = GraphClient(http, auth)

        b.etPath.setText(prefs.getString("dest", ""))
        prefs.getString("folders", "").orEmpty().split("\n")
            .filter { it.isNotBlank() && File(it).isDirectory }
            .forEach { folders.add(it) }

        b.etPath.doAfterTextChanged {
            b.tilPath.helperText = DEFAULT_HELPER
            updatePreview()
        }
        b.btnSignIn.setOnClickListener { auth.signIn(this) }
        b.btnSignOut.setOnClickListener {
            auth.signOut()
            updateControls()
            msg("Signed out")
        }
        b.btnPaste.setOnClickListener { pastePath() }
        b.btnCheck.setOnClickListener { checkPath() }
        b.btnAllow.setOnClickListener { requestStorageAccess() }
        b.btnBrowse.setOnClickListener {
            if (!hasStorageAccess()) {
                requestStorageAccess()
            } else {
                pickFolders.launch(
                    Intent(this, FolderPickerActivity::class.java)
                        .putStringArrayListExtra("selected", ArrayList(folders))
                )
            }
        }
        b.btnUpload.setOnClickListener { startUpload() }
        b.btnCancel.setOnClickListener { uploadJob?.cancel() }

        handleIntent(intent)
        renderFolders()
        updatePreview()
    }

    override fun onResume() {
        super.onResume()
        updateControls()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    // ---------------- sign-in ----------------

    private fun handleIntent(intent: Intent?) {
        val data = intent?.data ?: return
        if (data.scheme != "folderbridge" || data.host != "auth") return
        intent.data = null
        if (!auth.hasPendingSignIn()) return
        lifecycleScope.launch {
            msg("Finishing sign-in…")
            try {
                auth.handleRedirect(data)
                store.userName = try { graph.me() } catch (_: Exception) { null }
                msg("Signed in")
            } catch (e: Exception) {
                msg("Sign-in failed: ${e.message}")
            }
            updateControls()
        }
    }

    // ---------------- storage access ----------------

    private fun hasStorageAccess(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED
        }

    private fun requestStorageAccess() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                startActivity(
                    Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName"))
                )
            } catch (_: Exception) {
                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }
        } else {
            permissionLauncher.launch(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
    }

    // ---------------- destination path ----------------

    private fun pastePath() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        val text = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()
        if (text.isNullOrBlank()) msg("Clipboard is empty") else b.etPath.setText(normalizeRemotePath(text))
    }

    private fun checkPath() {
        if (!auth.isSignedIn()) { msg("Sign in first"); return }
        val path = normalizeRemotePath(b.etPath.text.toString())
        b.etPath.setText(path)
        lifecycleScope.launch {
            b.tilPath.helperText = "Checking…"
            try {
                b.tilPath.helperText = when (graph.checkFolder(path)) {
                    FolderState.EXISTS -> "Folder exists in OneDrive"
                    FolderState.MISSING -> "Doesn't exist yet - it will be created on upload"
                    FolderState.IS_FILE -> "That path is a file, not a folder"
                }
            } catch (e: Exception) {
                b.tilPath.helperText = "Could not check: ${e.message}"
            }
        }
    }

    private fun updatePreview() {
        val dest = normalizeRemotePath(b.etPath.text.toString())
        val where = if (dest.isEmpty()) "OneDrive" else "OneDrive / " + dest.replace("/", " / ")
        b.tvPathHint.text = "Each folder is saved inside:  $where"
    }

    // ---------------- folders ----------------

    private fun saveFolders() {
        prefs.edit().putString("folders", folders.joinToString("\n")).apply()
    }

    private fun renderFolders() {
        b.chipGroup.removeAllViews()
        b.tvNoFolders.visibility = if (folders.isEmpty()) View.VISIBLE else View.GONE
        for (path in folders.toList()) {
            val chip = Chip(this)
            chip.text = File(path).name
            chip.tooltipText = path
            chip.setChipIconResource(R.drawable.ic_folder)
            chip.isChipIconVisible = true
            chip.isCloseIconVisible = true
            chip.setOnCloseIconClickListener {
                if (!busy) {
                    folders.remove(path)
                    saveFolders()
                    renderFolders()
                }
            }
            b.chipGroup.addView(chip)
        }
        updateControls()
    }

    // ---------------- upload ----------------

    private fun startUpload() {
        if (!auth.isSignedIn()) { msg("Sign in to OneDrive first"); return }
        if (folders.isEmpty()) { msg("Select at least one folder"); return }
        val dest = normalizeRemotePath(b.etPath.text.toString())
        b.etPath.setText(dest)
        prefs.edit().putString("dest", dest).apply()
        uploadJob = lifecycleScope.launch { runUpload(dest) }
    }

    private suspend fun runUpload(dest: String) {
        setBusy(true)
        logLines.clear()
        b.tvLog.text = ""
        b.tvLog.visibility = View.GONE
        b.cardProgress.visibility = View.VISIBLE
        b.tvStatus.text = "Scanning folders…"
        b.tvPercent.text = "0%"
        b.tvCounts.text = ""
        b.tvSpeed.text = ""
        b.tvCurrent.text = ""
        b.progress.progress = 0
        var ok = 0
        var failed = 0
        try {
            val items = withContext(Dispatchers.IO) { collect(dest) }
            if (items.isEmpty()) {
                b.tvStatus.text = "No files found in the selected folders."
                return
            }
            val total = items.sumOf { it.size }
            var done = 0L
            val startMs = System.currentTimeMillis()
            b.tvStatus.text = "Uploading…"

            for ((index, item) in items.withIndex()) {
                currentCoroutineContext().ensureActive()
                b.tvCurrent.text = item.display
                showProgress(done, total, index, items.size, startMs)
                try {
                    graph.uploadFile(contentResolver, Uri.fromFile(item.file), item.size, item.remotePath) { delta ->
                        done += delta
                        val d = done
                        runOnUiThread { showProgress(d, total, index, items.size, startMs) }
                    }
                    ok++
                } catch (e: CancellationException) {
                    throw e
                } catch (e: NotSignedInException) {
                    b.tvStatus.text = "Session expired - sign in again, then retry"
                    b.tvCurrent.text = ""
                    updateControls()
                    return
                } catch (e: Exception) {
                    failed++
                    log("x ${item.display}: ${e.message}")
                }
            }
            showProgress(if (failed == 0) total else done, total, items.size, items.size, startMs)
            if (failed == 0) b.progress.setProgressCompat(1000, true)
            b.tvCurrent.text = ""
            b.tvSpeed.text = ""
            b.tvStatus.text = if (failed == 0) "Upload complete" else "Finished with $failed error(s)"
            b.tvCounts.text = "$ok of ${items.size} files uploaded · ${Formatter.formatFileSize(this, total)}"
        } catch (e: CancellationException) {
            b.tvStatus.text = "Cancelled"
            b.tvCurrent.text = ""
            throw e
        } finally {
            setBusy(false)
        }
    }

    private fun collect(dest: String): List<Item> {
        val out = mutableListOf<Item>()
        for (path in folders) {
            val root = File(path)
            if (!root.isDirectory) continue
            val rootName = sanitizeName(root.name)
            root.walkTopDown().forEach { f ->
                if (!f.isFile || !f.canRead()) return@forEach
                val relPath = f.relativeTo(root).path
                val parts = relPath.split(File.separatorChar)
                if (parts.any { it.startsWith(".") }) return@forEach
                val rel = parts.joinToString("/") { sanitizeName(it) }
                val remote = listOf(dest, rootName, rel).filter { it.isNotEmpty() }.joinToString("/")
                out.add(Item(f, f.length(), "$rootName/$rel", remote))
            }
        }
        return out
    }

    // ---------------- UI helpers ----------------

    private fun showProgress(done: Long, total: Long, filesDone: Int, fileCount: Int, startMs: Long) {
        val raw = if (total > 0) done * 1000 / total else filesDone * 1000L / maxOf(fileCount, 1)
        val permille = raw.toInt().coerceIn(0, 1000)
        b.progress.setProgressCompat(permille, true)
        b.tvPercent.text = "${permille / 10}%"
        b.tvCounts.text = "$filesDone of $fileCount files · " +
            "${Formatter.formatFileSize(this, done)} of ${Formatter.formatFileSize(this, total)}"
        val sec = (System.currentTimeMillis() - startMs) / 1000.0
        if (sec >= 2 && done > 0) {
            val speed = done / sec
            val eta = ((total - done) / speed).toLong()
            b.tvSpeed.text = "${Formatter.formatFileSize(this, speed.toLong())}/s · ${formatEta(eta)}"
        }
    }

    private fun formatEta(s: Long): String = when {
        s < 60 -> "${s}s left"
        s < 3600 -> "${s / 60} min left"
        else -> "${s / 3600} h ${(s % 3600) / 60} min left"
    }

    private fun setBusy(value: Boolean) {
        busy = value
        if (value) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        updateControls()
    }

    private fun updateControls() {
        val signedIn = auth.isSignedIn()
        val access = hasStorageAccess()
        val name = store.userName
        b.tvAccountName.text = if (signedIn) (name ?: "OneDrive account") else "Not signed in"
        b.tvInitial.text = if (signedIn && !name.isNullOrBlank()) name.first().uppercase() else "?"
        b.tvAccountStatus.text = if (signedIn) "Connected to OneDrive" else "Sign in to start uploading"
        b.btnSignIn.visibility = if (signedIn) View.GONE else View.VISIBLE
        b.btnSignOut.visibility = if (signedIn) View.VISIBLE else View.GONE
        b.btnSignOut.isEnabled = !busy

        b.cardPermission.visibility = if (access) View.GONE else View.VISIBLE
        b.tvFolderCount.text = "${folders.size} selected"
        b.btnBrowse.isEnabled = !busy
        b.btnPaste.isEnabled = !busy
        b.btnCheck.isEnabled = signedIn && !busy
        b.etPath.isEnabled = !busy

        b.btnUpload.visibility = if (busy) View.GONE else View.VISIBLE
        b.btnCancel.visibility = if (busy) View.VISIBLE else View.GONE
        b.btnUpload.isEnabled = signedIn && access && folders.isNotEmpty() && !busy
        b.btnUpload.text = when (folders.size) {
            0 -> "Upload"
            1 -> "Upload 1 folder"
            else -> "Upload ${folders.size} folders"
        }

        val hint = when {
            busy -> null
            !signedIn -> "Sign in to OneDrive to continue"
            !access -> "Allow file access to read your folders"
            folders.isEmpty() -> "Select at least one folder to upload"
            else -> null
        }
        b.tvHint.text = hint ?: ""
        b.tvHint.visibility = if (hint == null) View.GONE else View.VISIBLE
    }

    private fun log(line: String) {
        logLines.addLast(line)
        while (logLines.size > 200) logLines.removeFirst()
        b.tvLog.text = logLines.joinToString("\n")
        b.tvLog.visibility = View.VISIBLE
    }

    private fun msg(s: String) = Snackbar.make(b.root, s, Snackbar.LENGTH_LONG).show()
}
