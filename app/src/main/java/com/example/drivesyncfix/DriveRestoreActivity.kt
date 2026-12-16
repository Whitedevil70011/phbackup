package com.example.drivesyncfix

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Build
import android.widget.EditText
import android.provider.DocumentsContract
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.work.*
import com.example.drivesyncfix.databinding.ActivityDriveRestoreBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.*
import org.json.JSONObject
import java.io.File

class DriveRestoreActivity : AppCompatActivity() {
    private lateinit var binding: ActivityDriveRestoreBinding
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var destination: Uri? = null
    private var reportName: String? = null
    private var exportSource: File? = null
    private val prefs by lazy { getSharedPreferences(RestoreWorker.PREFS, Context.MODE_PRIVATE) }
    private val chooseFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            try {
                require(uri.authority == "com.android.externalstorage.documents") { "Choose a folder on the phone or SD card" }
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                PhoneRestoreStorage(this, uri)
                destination = uri
                prefs.edit().putString(RestoreWorker.DESTINATION, uri.toString()).apply()
                showDestination()
            } catch (e: Exception) { toast(e.message ?: "Could not access that folder") }
        }
    }
    private val export = registerForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
        val source = exportSource
        if (uri != null && source != null) scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val output = contentResolver.openOutputStream(uri) ?: error("Cannot open report destination")
                    output.use { out -> source.inputStream().use { it.copyTo(out) } }
                }
                toast(getString(R.string.verify_exported))
            } catch (e: Exception) { if (e is CancellationException) throw e; toast("Export failed: ${e.message}") }
        }
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityDriveRestoreBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.toolbar.setNavigationOnClickListener { finish() }
        destination = prefs.getString(RestoreWorker.DESTINATION, null)?.let { Uri.parse(it) }
        binding.etDriveFolder.setText(prefs.getString(RestoreWorker.SOURCE, ""))
        showDestination()
        binding.btnChooseDestination.setOnClickListener {
            if (Build.VERSION.SDK_INT >= 30 && Environment.isExternalStorageManager()) {
                MaterialAlertDialogBuilder(this).setTitle(R.string.restore_choose_destination)
                    .setItems(arrayOf("Browse internal storage (including root)", "Android folder picker (phone / SD card)")) { _, index ->
                        if (index == 0) browse(Environment.getExternalStorageDirectory()) else chooseFolder.launch(destination?.takeIf { it.scheme == "content" })
                    }.show()
            } else chooseFolder.launch(destination?.takeIf { it.scheme == "content" })
        }
        binding.btnUseSyncFolder.setOnClickListener { chooseSavedPair() }
        binding.btnStartRestore.setOnClickListener { startRestore() }
        binding.btnCancelRestore.setOnClickListener { WorkManager.getInstance(this).cancelUniqueWork(RestoreWorker.WORK_NAME) }
        binding.btnExportRestore.setOnClickListener {
            val report = reportName?.let { File(File(filesDir, "restore_reports"), it) }
            if (report?.isFile == true) { exportSource = report; export.launch(report.name) }
            else toast(getString(R.string.verify_report_missing))
        }
        savedResult()
        WorkManager.getInstance(this).getWorkInfosForUniqueWorkLiveData(RestoreWorker.WORK_NAME).observe(this) { infos ->
            val info = infos.firstOrNull { !it.state.isFinished } ?: infos.maxByOrNull { item ->
                item.tags.firstOrNull { it.startsWith(RestoreWorker.TAG_PREFIX) }?.removePrefix(RestoreWorker.TAG_PREFIX)?.toLongOrNull() ?: 0L
            } ?: return@observe
            val active = !info.state.isFinished
            binding.btnStartRestore.isEnabled = !active
            binding.btnChooseDestination.isEnabled = !active
            binding.btnUseSyncFolder.isEnabled = !active
            binding.etDriveFolder.isEnabled = !active
            binding.btnCancelRestore.visibility = if (active) View.VISIBLE else View.GONE
            binding.restoreProgress.visibility = if (active) View.VISIBLE else View.GONE
            if (active) {
                binding.btnExportRestore.isEnabled = false
                reportName = null
                binding.tvRestoreTitle.setText(R.string.restore_running)
                binding.tvRestoreResult.text = info.progress.getString("message") ?: getString(R.string.restore_waiting)
                val total = info.progress.getInt("total", 0)
                val done = info.progress.getInt("done", 0)
                binding.restoreProgress.isIndeterminate = total == 0 || done == 0
                if (done > 0 && total > 0) { binding.restoreProgress.max = total; binding.restoreProgress.setProgressCompat(done, true) }
            } else {
                val data = info.outputData
                if (data.getString("message") != null) showResult(JSONObject(data.keyValueMap))
                else {
                    savedResult(info.id.toString())
                    binding.tvRestoreTitle.setText(R.string.restore_incomplete)
                    binding.tvRestoreResult.setText(R.string.restore_interrupted)
                }
            }
        }
    }
    private fun destinationLabel(uri: Uri): String = if (uri.scheme == "file") uri.path.orEmpty() else
        runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrDefault(uri.toString())
    private fun browse(folder: File) {
        val root = Environment.getExternalStorageDirectory().canonicalFile
        val dir = folder.canonicalFile
        if (dir != root && !dir.toPath().startsWith(root.toPath())) return
        val entries = dir.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") && !java.nio.file.Files.isSymbolicLink(it.toPath()) }?.sortedBy { it.name.lowercase() }.orEmpty()
        val dirs = (if (dir != root) listOf(dir.parentFile!!) else emptyList()) + entries
        MaterialAlertDialogBuilder(this).setTitle(dir.path)
            .setItems(dirs.map { if (it == dir.parentFile) "↑ Go up" else it.name }.toTypedArray()) { _, index -> browse(dirs[index]) }
            .setPositiveButton("Select this folder") { _, _ ->
                destination = Uri.fromFile(dir)
                prefs.edit().putString(RestoreWorker.DESTINATION, destination.toString()).apply()
                showDestination()
            }
            .setNeutralButton("New folder") { _, _ ->
                val input = EditText(this).apply { hint = "Folder name" }
                MaterialAlertDialogBuilder(this).setTitle("Create destination folder").setView(input)
                    .setPositiveButton("Create") { _, _ ->
                        val name = input.text.toString().trim()
                        val valid = runCatching { RestoreEngine.segments(name).size == 1 }.getOrDefault(false)
                        if (!valid) { toast("Enter one valid folder name"); return@setPositiveButton }
                        val created = File(dir, name)
                        if (created.exists() || !created.mkdir()) toast("Folder already exists or could not be created") else browse(created)
                    }.setNegativeButton(R.string.verify_later, null).show()
            }.setNegativeButton(R.string.verify_later, null).show()
    }
    private fun showDestination() {
        binding.tvDestination.text = destination?.let { "Phone folder: ${destinationLabel(it)}" }
            ?: getString(R.string.restore_no_destination)
    }
    private fun chooseSavedPair() = scope.launch {
        val pairs = withContext(Dispatchers.IO) { SyncDatabase.getInstance(this@DriveRestoreActivity).syncPairDao().getAll() }
        if (pairs.isEmpty()) { toast("No saved sync folders. Paste a Drive folder link or ID above."); return@launch }
        MaterialAlertDialogBuilder(this@DriveRestoreActivity).setTitle(R.string.restore_use_pair)
            .setItems(pairs.map { it.localDisplayName }.toTypedArray()) { _, index -> binding.etDriveFolder.setText(pairs[index].driveFolderId) }
            .setNegativeButton(R.string.verify_later, null).show()
    }
    private fun startRestore() {
        if (AuthManager.getLastSignedInAccount(this) == null) { toast(getString(R.string.not_signed_in)); return }
        val raw = binding.etDriveFolder.text?.toString().orEmpty().trim()
        val source = Regex("https://drive\\.google\\.com/(?:drive/(?:u/\\d+/)?)?folders/([a-zA-Z0-9_-]+)(?:[/?#].*)?")
            .matchEntire(raw)?.groupValues?.get(1) ?: raw.takeIf { it.matches(Regex("[a-zA-Z0-9_-]+")) }
        if (source.isNullOrEmpty()) { binding.etDriveFolder.error = getString(R.string.restore_source_required); return }
        val target = destination ?: run { toast(getString(R.string.restore_no_destination)); return }
        if (target.scheme == "content" && contentResolver.persistedUriPermissions.none { it.uri == target && it.isReadPermission && it.isWritePermission }) {
            toast("Folder access was lost. Choose the phone destination again."); return
        }
        scope.launch {
            val valid = withContext(Dispatchers.IO) { runCatching {
                if (target.scheme == "file") {
                    check(Build.VERSION.SDK_INT >= 30 && Environment.isExternalStorageManager()) { "All-files access is required for this folder" }
                    FileRestoreStorage(File(requireNotNull(target.path)))
                } else PhoneRestoreStorage(this@DriveRestoreActivity, target)
            } }
            if (valid.isFailure) { toast("Choose an accessible phone destination again."); return@launch }
            MaterialAlertDialogBuilder(this@DriveRestoreActivity).setTitle(R.string.restore_confirm_title)
                .setMessage(getString(R.string.restore_confirm, source, destinationLabel(target)))
                .setNegativeButton(R.string.verify_later, null)
                .setPositiveButton(R.string.restore_start) { _, _ ->
                    prefs.edit().putString(RestoreWorker.SOURCE, source).apply()
                    val request = OneTimeWorkRequestBuilder<RestoreWorker>()
                        .addTag(RestoreWorker.TAG_PREFIX + System.currentTimeMillis())
                        .setInputData(workDataOf(RestoreWorker.SOURCE to source, RestoreWorker.DESTINATION to target.toString()))
                        .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).build()
                    WorkManager.getInstance(this@DriveRestoreActivity).enqueueUniqueWork(RestoreWorker.WORK_NAME, ExistingWorkPolicy.KEEP, request)
                }.show()
        }
    }
    private fun savedResult(runId: String? = null) {
        val saved = prefs.getString(RestoreWorker.RESULT, null) ?: return
        runCatching {
            val result = JSONObject(saved)
            if (runId == null || result.optString("run_id") == runId) showResult(result)
            else { reportName = null; binding.btnExportRestore.isEnabled = false }
        }
    }
    private fun showResult(result: JSONObject) {
        binding.tvRestoreTitle.setText(if (result.optBoolean("complete")) R.string.restore_finished else R.string.restore_incomplete)
        binding.tvRestoreResult.text = result.optString("message")
        reportName = result.optString("report").takeIf { it.matches(Regex("restore-[a-f0-9-]+\\.csv")) }
        binding.btnExportRestore.isEnabled = reportName?.let { File(File(filesDir, "restore_reports"), it).isFile } == true
    }
    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    override fun onDestroy() { scope.cancel(); super.onDestroy() }
}
