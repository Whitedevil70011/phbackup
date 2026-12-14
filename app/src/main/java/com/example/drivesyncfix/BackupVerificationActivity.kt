package com.example.drivesyncfix

import android.content.Context
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.work.*
import com.example.drivesyncfix.databinding.ActivityBackupVerificationBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.*
import org.json.JSONObject
import java.io.File

class BackupVerificationActivity : AppCompatActivity() {
    private lateinit var binding: ActivityBackupVerificationBinding
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var reportName: String? = null
    private var exportSource: File? = null
    private val exportReport = registerForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
        val source = exportSource
        if (uri != null && source != null) scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val output = contentResolver.openOutputStream(uri) ?: error("Could not open destination")
                    output.use { out -> source.inputStream().use { it.copyTo(out) } }
                }
                Toast.makeText(this@BackupVerificationActivity, R.string.verify_exported, Toast.LENGTH_LONG).show()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Toast.makeText(this@BackupVerificationActivity, "Export failed: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityBackupVerificationBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.toolbar.setNavigationOnClickListener { finish() }
        binding.btnStartVerification.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.verify_backup).setMessage(R.string.verify_confirm)
                .setNegativeButton(R.string.verify_later, null)
                .setPositiveButton(R.string.verify_start) { _, _ -> startVerification() }.show()
        }
        binding.btnCancelVerification.setOnClickListener {
            WorkManager.getInstance(this).cancelUniqueWork(BackupVerificationWorker.WORK_NAME)
        }
        binding.btnExportVerification.setOnClickListener {
            val report = reportName?.let { File(File(filesDir, "verification"), it) }
            if (report?.isFile == true) {
                exportSource = report
                exportReport.launch(report.name)
            } else Toast.makeText(this, R.string.verify_report_missing, Toast.LENGTH_LONG).show()
        }
        showSavedResult()
        WorkManager.getInstance(this).getWorkInfosForUniqueWorkLiveData(BackupVerificationWorker.WORK_NAME)
            .observe(this) { work ->
                val info = work.firstOrNull { !it.state.isFinished } ?: work.maxByOrNull { item ->
                    item.tags.firstOrNull { it.startsWith(BackupVerificationWorker.START_TAG) }
                        ?.removePrefix(BackupVerificationWorker.START_TAG)?.toLongOrNull() ?: 0L
                }
                    ?: return@observe
                val active = !info.state.isFinished
                binding.btnStartVerification.isEnabled = !active
                binding.btnCancelVerification.visibility = if (active) View.VISIBLE else View.GONE
                binding.verificationProgress.visibility = if (active) View.VISIBLE else View.GONE
                if (active) {
                    reportName = null
                    binding.btnExportVerification.isEnabled = false
                    binding.tvVerificationTitle.setText(R.string.verify_running)
                    val data = info.progress
                    binding.tvVerificationResult.text = data.getString(BackupVerificationWorker.MESSAGE)
                        ?: getString(R.string.verify_waiting)
                    val total = data.getInt(BackupVerificationWorker.TOTAL, 0)
                    val checked = data.getInt(BackupVerificationWorker.CHECKED, 0)
                    binding.verificationProgress.isIndeterminate = total == 0 || checked == 0
                    if (total > 0 && checked > 0) {
                        binding.verificationProgress.max = total
                        binding.verificationProgress.setProgressCompat(checked, true)
                    }
                } else {
                    val message = info.outputData.getString(BackupVerificationWorker.MESSAGE)
                    if (message != null) showResult(JSONObject(info.outputData.keyValueMap))
                    else if (info.state == WorkInfo.State.CANCELLED) {
                        showSavedResult(info.id.toString())
                        binding.tvVerificationTitle.setText(R.string.verify_incomplete)
                        binding.tvVerificationResult.setText(R.string.verify_cancelled)
                    } else if (!showSavedResult(info.id.toString())) {
                        binding.tvVerificationTitle.setText(R.string.verify_incomplete)
                        binding.tvVerificationResult.setText(R.string.verify_interrupted)
                    }
                }
            }
    }

    private fun showSavedResult(runId: String? = null): Boolean {
        val saved = getSharedPreferences(BackupVerificationWorker.PREFS, Context.MODE_PRIVATE)
            .getString(BackupVerificationWorker.LAST_RESULT, null) ?: return false
        return runCatching {
            val result = JSONObject(saved)
            if (runId != null && result.optString(BackupVerificationWorker.RUN_ID) != runId) {
                reportName = null
                binding.btnExportVerification.isEnabled = false
                false
            } else { showResult(result); true }
        }.getOrDefault(false)
    }

    private fun showResult(result: JSONObject) {
        binding.tvVerificationTitle.setText(when {
            !result.optBoolean(BackupVerificationWorker.COMPLETE) -> R.string.verify_incomplete
            result.optBoolean(BackupVerificationWorker.MATCHED) -> R.string.verify_matches
            else -> R.string.verify_attention
        })
        binding.tvVerificationResult.text = result.optString(BackupVerificationWorker.MESSAGE)
        reportName = result.optString(BackupVerificationWorker.REPORT).takeIf { it.matches(Regex("backup-[a-f0-9-]+\\.csv")) }
        binding.btnExportVerification.isEnabled = reportName?.let { File(File(filesDir, "verification"), it).isFile } == true
    }

    private fun startVerification() {
        if (AuthManager.getLastSignedInAccount(this) == null) {
            Toast.makeText(this, R.string.not_signed_in, Toast.LENGTH_LONG).show()
            return
        }
        val request = OneTimeWorkRequestBuilder<BackupVerificationWorker>()
            .addTag(BackupVerificationWorker.START_TAG + System.currentTimeMillis())
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).build()
        WorkManager.getInstance(this).enqueueUniqueWork(BackupVerificationWorker.WORK_NAME, ExistingWorkPolicy.KEEP, request)
    }

    override fun onDestroy() { scope.cancel(); super.onDestroy() }
}
