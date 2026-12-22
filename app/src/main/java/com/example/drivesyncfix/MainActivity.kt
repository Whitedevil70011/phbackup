package com.example.drivesyncfix

import android.app.AlertDialog
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.Settings
import android.util.Log
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Observer
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.work.*
import com.example.drivesyncfix.databinding.ActivityMainBinding
import java.io.File
import java.util.concurrent.TimeUnit
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import androidx.activity.result.IntentSenderRequest
import androidx.credentials.CredentialManager
import androidx.credentials.GetCredentialRequest
import androidx.documentfile.provider.DocumentFile
import androidx.recyclerview.widget.RecyclerView
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.GoogleApiAvailability
import kotlinx.coroutines.*

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var pairAdapter: SyncPairAdapter
    private val logAdapter = SyncLogAdapter()
    private var allHistoryLogs = listOf<SyncLog>()
    private val db by lazy { SyncDatabase.getInstance(this) }
    private var isSyncing = false
    private var scheduleMutation = false
    private var refreshingScheduleSwitch = false
    private val scheduler by lazy { SyncScheduler(this) }
    private val runStore by lazy { SyncRunStore(this) }
    private val syncPrefsListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        runOnUiThread { refreshScheduleDetails() }
    }
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }
    private fun requestSyncNotifications() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            notificationPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }
    }
    private val announcementScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var pendingDriveTestAuthorization = false
    private var pendingDeviceFolderAuthorization = false
    private var pendingManualUploadAuthorization = false
    private val driveAuthorizationLauncher = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        binding.pbAuth.visibility = View.GONE
        binding.btnSignIn.isEnabled = true
        val rerunTest = pendingDriveTestAuthorization
        val rerunDeviceFolder = pendingDeviceFolderAuthorization
        val rerunManualUpload = pendingManualUploadAuthorization
        pendingDriveTestAuthorization = false
        pendingDeviceFolderAuthorization = false
        pendingManualUploadAuthorization = false
        if (result.resultCode != RESULT_OK) {
            showAuthError("Google Drive authorization was denied or cancelled.")
            if (rerunTest) showGoogleDriveTestResults("SUCCESS", "NOT GRANTED", "FAILED", "N/A", 0)
            return@registerForActivityResult
        }
        try {
            val authorization = Identity.getAuthorizationClient(this).getAuthorizationResultFromIntent(result.data)
            AuthManager.handleAuthorizationResult(this, authorization)
            binding.tvAuthError.visibility = View.GONE
            if (rerunTest) testGoogleDriveConnection()
            else if (rerunDeviceFolder) ensureDeviceDriveFolder()
            else if (rerunManualUpload) chooseManualUploadSourceFolder()
            else updateSignInState()
        } catch (e: Exception) {
            showAuthError("Drive authorization failed: ${e.message}")
            if (rerunTest) showGoogleDriveTestResults("SUCCESS", "NOT GRANTED", "FAILED", "N/A", 0)
        }
    }
    private var announcementChecked = false
    private val sourceFolderStore by lazy { SourceFolderStore(this) }
    private val sourceFolders = mutableListOf<SourceFolder>()
    private val sourceFolderStatuses = mutableMapOf<String, String>()
    private lateinit var sourceFolderAdapter: SourceFolderAdapter
    private val deviceIdentityManager by lazy { DeviceIdentityManager(this) }
    private val deviceDriveFolderManager by lazy { DeviceDriveFolderManager(this) }

    private val manualFilePickerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode != RESULT_OK) {
            binding.tvManualUploadStatus.text = "File selection cancelled."
            return@registerForActivityResult
        }
        val uri = result.data?.data
        if (uri == null) {
            binding.tvManualUploadStatus.text = "Android did not return a file."
            return@registerForActivityResult
        }
        try {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        } catch (_: Exception) {
            // The picker grant may be temporary and does not need to be persistable.
        }
        uploadManualContentUri(uri)
    }

    private val sourceFolderPickerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        Log.d("SourceFolderPicker", "Activity result code=${result.resultCode}")
        if (result.resultCode != RESULT_OK) {
            Toast.makeText(this, "Folder selection cancelled.", Toast.LENGTH_LONG).show()
            Log.d("SourceFolderPicker", "Selection cancelled")
            return@registerForActivityResult
        }
        val uri = result.data?.data
        if (uri == null) {
            Toast.makeText(this, "Android did not return a valid folder URI.", Toast.LENGTH_LONG).show()
            Log.e("SourceFolderPicker", "Activity result contained no URI")
            return@registerForActivityResult
        }
        Log.d("SourceFolderPicker", "Valid URI received; scheme=${uri.scheme}")
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            Log.d("SourceFolderPicker", "Persistable read permission obtained")
        } catch (e: Exception) {
            Log.e("SourceFolderPicker", "Persistable permission failed", e)
            Toast.makeText(
                this,
                "Permission error: ${e.message ?: "Android could not grant folder access."}",
                Toast.LENGTH_LONG
            ).show()
            return@registerForActivityResult
        }

        val document = DocumentFile.fromTreeUri(this, uri)
        val documentAvailable = document != null && document.exists()
        Log.d(
            "SourceFolderPicker",
            "Document provider available=$documentAvailable canRead=${document?.canRead() == true}"
        )

        val localFile = treeUriToFile(uri)
        val name = localFile?.name?.takeIf { it.isNotBlank() }
            ?: document?.name?.takeIf { it.isNotBlank() }
            ?: uri.lastPathSegment
            ?: "Selected folder"
        val candidate = SourceFolder(
            id = uri.toString(),
            name = name,
            path = runCatching { localFile?.canonicalPath }.getOrNull(),
            uri = uri.toString()
        )
        Log.d("SourceFolderPicker", "Adding selected folder")
        addSourceFolder(candidate)
    }

    private val folderPickerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val treeUri = result.data?.data ?: return@registerForActivityResult
        runCatching {
            contentResolver.takePersistableUriPermission(
                treeUri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        }
        val localFile = treeUriToFile(treeUri)
        if (localFile == null || !localFile.exists()) {
            AlertDialog.Builder(this)
                .setTitle("Folder Access Restricted")
                .setMessage("Android's system file picker restricted access to that folder.\n\nWould you like to select the folder using the built-in Device Folder Browser instead?")
                .setPositiveButton("Open Folder Browser") { _, _ ->
                    showFolderBrowser(Environment.getExternalStorageDirectory())
                }
                .setNegativeButton("Cancel", null)
                .show()
            return@registerForActivityResult
        }
        promptForDriveDestination(localFile)
    }

    private fun startGoogleSignIn() {
        val webClientId = getString(R.string.default_web_client_id)
        if (webClientId.isBlank()) {
            showAuthError("Google sign-in is not configured. Add your Web OAuth client ID to default_web_client_id.")
            return
        }
        binding.pbAuth.visibility = View.VISIBLE
        binding.btnSignIn.isEnabled = false
        binding.tvAuthError.visibility = View.GONE
        CoroutineScope(Dispatchers.Main).launch {
            try {
                val googleIdOption = GetGoogleIdOption.Builder()
                    .setFilterByAuthorizedAccounts(false)
                    .setServerClientId(webClientId)
                    .setAutoSelectEnabled(false)
                    .build()
                val request = GetCredentialRequest(listOf(googleIdOption))
                val result = CredentialManager.create(this@MainActivity).getCredential(this@MainActivity, request)
                val credential = GoogleIdTokenCredential.createFrom(result.credential.data)
                AuthManager.setSignedInAccount(this@MainActivity, credential.id)
                updateSignInState()
                requestDriveAuthorization()
            } catch (e: Exception) {
                binding.pbAuth.visibility = View.GONE
                binding.btnSignIn.isEnabled = true
                Log.e("PhotoBackupAuth", "Credential Manager sign-in failed", e)
                val cause = e.cause?.let { " Cause: ${it::class.java.simpleName}: ${it.message}" }.orEmpty()
                showAuthError(
                    "Google sign-in failed (${e::class.java.simpleName}): ${e.message ?: "No detail message"}$cause"
                )
            }
        }
    }

    private fun requestDriveAuthorization() {
        binding.pbAuth.visibility = View.VISIBLE
        binding.btnSignIn.isEnabled = false
        Identity.getAuthorizationClient(this).authorize(AuthManager.authorizationRequest(this))
            .addOnSuccessListener { result ->
                if (result.hasResolution()) {
                    val pendingIntent = result.pendingIntent
                    if (pendingIntent == null) { showAuthError("Google Drive authorization could not be started."); return@addOnSuccessListener }
                    driveAuthorizationLauncher.launch(IntentSenderRequest.Builder(pendingIntent.intentSender).build())
                } else {
                    binding.pbAuth.visibility = View.GONE
                    binding.btnSignIn.isEnabled = true
                    AuthManager.handleAuthorizationResult(this, result)
                    binding.tvAuthError.visibility = View.GONE
                    updateSignInState()
                }
            }
            .addOnFailureListener { error ->
                binding.pbAuth.visibility = View.GONE
                binding.btnSignIn.isEnabled = true
                val playServices = GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(this)
                if (playServices != com.google.android.gms.common.ConnectionResult.SUCCESS) {
                    showAuthError("Google Play Services is missing or needs an update.")
                } else {
                    showAuthError("Google Drive authorization failed: ${error.message}")
                }
            }
    }

    private fun showAuthError(message: String) {
        binding.tvAuthError.text = message
        binding.tvAuthError.visibility = View.VISIBLE
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        pairAdapter = SyncPairAdapter(
            emptyList(),
            onRemove = { pair -> removePair(pair) },
            onClick = { pair -> openPairDetail(pair) }
        )
        binding.lvSyncPairs.adapter = pairAdapter
        sourceFolders.clear()
        sourceFolders.addAll(sourceFolderStore.load())
        sourceFolderAdapter = SourceFolderAdapter(sourceFolders, sourceFolderStatuses) { folder ->
            removeSourceFolder(folder)
        }
        binding.rvSourceFolders.layoutManager = LinearLayoutManager(this)
        binding.rvSourceFolders.adapter = sourceFolderAdapter

        binding.btnSignIn.setOnClickListener { startGoogleSignIn() }
        binding.btnTestGoogleDrive.setOnClickListener { testGoogleDriveConnection() }
        binding.btnCreateVerifyDeviceFolder.setOnClickListener { ensureDeviceDriveFolder() }
        refreshDeviceFolderStatus()
        binding.btnManualUploadTest.setOnClickListener { chooseManualUploadSourceFolder() }
        binding.swAutomaticBackup.isChecked = (application as SyncDriveApp).automaticBackupManager.enabled()
        binding.swAutomaticBackup.setOnCheckedChangeListener { _, checked ->
            val account = AuthManager.getLastSignedInAccount(this)?.email
            val folderManager = deviceDriveFolderManager
            if (checked && (account.isNullOrBlank() || folderManager.getCached(account) == null ||
                    !folderManager.isVerified(account))) {
                binding.swAutomaticBackup.isChecked = false
                binding.tvAutomaticBackupStatus.text = "Cannot enable: sign in and verify the device folder first."
                return@setOnCheckedChangeListener
            }
            (application as SyncDriveApp).automaticBackupManager.setEnabled(checked)
            refreshAutomaticBackupStatus()
        }
        refreshAutomaticBackupStatus()

        binding.btnGrantStorage.setOnClickListener { requestAllFilesAccess() }

        binding.btnAddSyncFolder.setOnClickListener { openFolderPicker() }
        binding.btnAddSourceFolder.setOnClickListener {
            sourceFolderPickerLauncher.launch(
                Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                    addFlags(Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            )
        }
        refreshSourceFolders()

        binding.btnSyncNow.setOnClickListener {
            if (isSyncing) {
                cancelSync()
            } else {
                triggerSyncNow()
            }
        }

        binding.btnVerifyBackup.setOnClickListener {
            startActivity(Intent(this, BackupVerificationActivity::class.java))
        }

        binding.btnScheduleDaily.setOnClickListener { scheduleDailySync() }
        binding.btnThemeToggle.setOnClickListener { showThemeSelectionDialog() }
        setupPeriodicSyncUi()
        runStore.prefs.registerOnSharedPreferenceChangeListener(syncPrefsListener)
        scheduler.prefs.registerOnSharedPreferenceChangeListener(syncPrefsListener)
        binding.btnBackgroundSettings.setOnClickListener {
            showBackgroundSettingsDialog()
        }

        binding.btnViewHistory.setOnClickListener {
            switchTab(2)
            binding.bottomNav.selectedItemId = R.id.nav_history
        }

        binding.btnRetryFailed.setOnClickListener {
            startRetryFailedSync()
        }

        binding.btnHeaderSync.setOnClickListener {
            triggerSyncNow()
        }

        binding.bottomNav.setOnItemSelectedListener { item ->
            when (item.itemId) {
                R.id.nav_status -> { switchTab(0); true }
                R.id.nav_folders -> { switchTab(1); true }
                R.id.nav_history -> { switchTab(2); true }
                R.id.nav_restore -> { startActivity(Intent(this, DriveRestoreActivity::class.java)); false }
                else -> false
            }
        }

        setupHistoryTab()
        switchTab(0)
        binding.layoutTabStatus.scrollTo(0, 0)
        binding.btnTestGoogleDrive.visibility = View.VISIBLE

        updateSignInState()
        refreshPairsList()
        observeSyncWork()
    }

    private fun refreshDeviceFolderStatus() {
        val uuid = deviceIdentityManager.getOrCreateUuid()
        val account = AuthManager.getLastSignedInAccount(this)?.email
        val cached = account?.let { deviceDriveFolderManager.getCached(it) }
        binding.tvDeviceIdentity.text =
            "Device: ${deviceIdentityManager.deviceLabel()}\nUUID: ${deviceIdentityManager.shortUuid(uuid)}"
        binding.tvDeviceDriveFolderStatus.text = if (cached == null) {
            "Folder status: Not verified"
        } else if (deviceDriveFolderManager.isVerified(account)) {
            "Folder name: ${cached.name}\nFolder ID: ${cached.id}\nFolder status: Verified"
        } else {
            "Folder name: ${cached.name}\nFolder ID: ${cached.id}\nFolder status: Stored; verification required"
        }
    }

    private fun refreshAutomaticBackupStatus() {
        val automaticManager = (application as SyncDriveApp).automaticBackupManager
        val enabled = automaticManager.enabled()
        CoroutineScope(Dispatchers.Main).launch {
            val status = withContext(Dispatchers.IO) {
                val dao = db.automaticUploadQueueDao()
                val selected = sourceFolderStore.load()
                val activeThreshold = System.currentTimeMillis() - AutomaticUploadWorker.STALE_CLAIM_MS
                val activePending = dao.getPending().asSequence()
                    .filter { entry ->
                        SourceIdentity.belongsToAnySelectedFolder(entry.sourceUri, entry.sourcePath, selected)
                    }
                    .map { SourceIdentity.canonicalSourceForEntry(it) }
                    .filter { it.isNotBlank() }
                    .distinct()
                    .count()
                val uploadingEntry = dao.getActivelyUploading(activeThreshold)
                val retryCount = dao.retryCount()
                val lastError = dao.lastErrorEntry()
                val readiness = BackgroundBackupScheduler.readinessStatus(applicationContext, db)
                AutomaticStatusSnapshot(
                    pending = activePending,
                    uploadingName = uploadingEntry?.fileName,
                    uploadingCount = dao.activeUploadingCount(activeThreshold),
                    completed = dao.completedCount(),
                    failed = dao.failedCount(),
                    retrying = retryCount,
                    paused = dao.pausedRemovedCount(),
                    suppressed = dao.suppressedDuplicateCount(),
                    lastError = lastError?.let { "${it.fileName}: ${it.errorDetails}" },
                    readiness = readiness
                )
            }
            val prefs = getSharedPreferences(AutomaticBackupManager.STATUS_PREFS, Context.MODE_PRIVATE)
            val initError = prefs.getString(AutomaticBackupManager.KEY_LAST_INIT_ERROR, null)
            val r = status.readiness
            val lastScanText = if (r.lastScanAt > 0L) {
                val formatted = java.text.SimpleDateFormat("HH:mm:ss dd MMM", java.util.Locale.getDefault())
                    .format(java.util.Date(r.lastScanAt))
                "$formatted${r.lastScanSummary?.let { " — $it" }.orEmpty()}"
            } else {
                "Never"
            }
            val lastJobText = if (r.lastJobTriggerAt > 0L) {
                val formatted = java.text.SimpleDateFormat("HH:mm:ss dd MMM", java.util.Locale.getDefault())
                    .format(java.util.Date(r.lastJobTriggerAt))
                "$formatted${r.lastJobTriggerUris?.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()}"
            } else {
                "None yet"
            }
            val batteryText = if (r.ignoringBatteryOptimizations) {
                "Exempt (Unrestricted)"
            } else {
                "Restricted — tap App background settings below"
            }
            val isVivo = Build.MANUFACTURER.contains("vivo", ignoreCase = true) ||
                Build.BRAND.contains("vivo", ignoreCase = true)
            binding.tvAutomaticBackupStatus.text = buildString {
                append(if (enabled) "Automatic backup: enabled" else "Automatic backup: disabled")
                append(" | New Files Only: ${if (r.newFilesOnly) "ON" else "OFF"} (${r.baselinedFolderCount} baselined)")
                append("\nActive pending: ${status.pending}  Uploading: ${status.uploadingCount}  Completed: ${status.completed}")
                append("\nFailed: ${status.failed}  Retrying: ${status.retrying}")
                append("\nPaused (source removed): ${status.paused}  Duplicates suppressed: ${status.suppressed}")
                status.uploadingName?.let { append("\nCurrent upload: $it") }
                r.lastSuccessName?.let { append("\nLast success: $it") }
                status.lastError?.let { append("\nLast error: $it") }
                append("\n\nBackground Backup Readiness:")
                append("\n• Battery optimization: $batteryText")
                append("\n• JobScheduler trigger: ${r.jobSchedulerState} (${r.jobSchedulerUriCount} URI(s)")
                if (r.jobSchedulerFallback) append(", MediaStore fallback")
                append(")")
                append("\n• Last JobScheduler trigger: $lastJobText")
                append("\n• WorkManager content-URI trigger: ${r.contentTriggerState} (${r.monitoredUriCount} URI(s)")
                if (r.safTriggerFallback) append(", MediaStore fallback")
                append(")")
                append("\n• Periodic fallback: ${r.periodicState}")
                append("\n• SAF folder permissions: ${r.validSafPermissions}/${r.totalSafFolders} valid")
                append("\n• SAF coverage note: third-party providers may not emit background notifications; reconciliation covers them on resume/periodic fallback.")
                append("\n• Last background scan: $lastScanText")
                r.lastDetectionError?.let { append("\n• Last detection error: $it") }
                initError?.let { append("\n• Startup/reconcile notice: $it") }
                if (isVivo) {
                    append("\n• vivo V2149 warning: com.vivo.abe can force-stop apps that are not exempted. Enable Battery = Unrestricted, Autostart / Background startup, and Background data in App background settings.")
                } else {
                    append("\n• For reliable background detection, allow unrestricted battery and background network access in App background settings.")
                }
                append("\n• Explicit Android Force Stop halts all scheduled work until you reopen PhotoBackup.")
            }
        }
    }

    private fun showBackgroundSettingsDialog() {
        val powerManager = getSystemService(android.os.PowerManager::class.java)
        val isExempt = powerManager?.isIgnoringBatteryOptimizations(packageName) == true
        val options = if (isExempt) {
            arrayOf("Open App Info (Autostart / Background Power)", "Open Battery Optimization Settings")
        } else {
            arrayOf("Request Battery Optimization Exemption (Recommended)", "Open App Info (Autostart / Background Power)")
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Background Backup Settings")
            .setItems(options) { _, which ->
                val openExemption = (!isExempt && which == 0)
                val openBatteryList = (isExempt && which == 1)
                val intent = when {
                    openExemption -> Intent(
                        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:$packageName")
                    )
                    openBatteryList -> Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                    else -> Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:$packageName")
                    )
                }
                runCatching { startActivity(intent) }.onFailure {
                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private data class AutomaticStatusSnapshot(
        val pending: Int,
        val uploadingName: String?,
        val uploadingCount: Int,
        val completed: Int,
        val failed: Int,
        val retrying: Int,
        val paused: Int,
        val suppressed: Int,
        val lastError: String?,
        val readiness: BackgroundBackupScheduler.ReadinessStatus
    )

    private fun chooseManualUploadSourceFolder() {
        if (sourceFolders.isEmpty()) {
            binding.tvManualUploadStatus.text = "No source folders selected. Add one in Synced Folders first."
            return
        }
        val names = sourceFolders.map { it.name }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle("Choose source folder")
            .setItems(names) { _, which ->
                val folder = sourceFolders[which]
                val treeUri = folder.uri?.let(Uri::parse)
                if (treeUri != null) {
                    manualFilePickerLauncher.launch(
                        Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                            addCategory(Intent.CATEGORY_OPENABLE)
                            type = "*/*"
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                putExtra(DocumentsContract.EXTRA_INITIAL_URI, treeUri)
                            }
                        }
                    )
                } else {
                    folder.path?.let { browseLocalSourceFiles(File(it)) }
                        ?: run { binding.tvManualUploadStatus.text = "Selected source folder has no accessible URI or path." }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun browseLocalSourceFiles(root: File) {
        val files = root.walkTopDown()
            .onEnter { it.canRead() }
            .filter { it.isFile && it.canRead() }
            .sortedBy { it.relativeTo(root).path }
            .toList()
        if (files.isEmpty()) {
            binding.tvManualUploadStatus.text = "No readable files found in ${root.name}."
            return
        }
        val labels = files.map { it.relativeTo(root).path }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle("Choose one file")
            .setItems(labels) { _, which -> uploadManualLocalFile(files[which]) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun uploadManualContentUri(uri: Uri) {
        val account = AuthManager.getLastSignedInAccount(this)?.email
        if (account.isNullOrBlank()) {
            binding.tvManualUploadStatus.text = "Sign in first, then verify the device folder."
            return
        }
        val cached = deviceDriveFolderManager.getCached(account)
        if (cached == null || !deviceDriveFolderManager.isVerified(account)) {
            binding.tvManualUploadStatus.text = "No verified saved device folder. Complete and verify Phase 4 first."
            return
        }
        val document = DocumentFile.fromSingleUri(this, uri)
        val name = document?.name
            ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
            ?: "selected-file"
        val size = document?.length()?.takeIf { it >= 0 }
            ?: contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getLong(cursor.getColumnIndexOrThrow(android.provider.OpenableColumns.SIZE)) else -1
            } ?: -1
        val mime = document?.type ?: contentResolver.getType(uri) ?: "application/octet-stream"

        binding.tvManualUploadStatus.text = "$name\nStarting upload..."
        val modifiedMs = document?.lastModified()?.takeIf { it > 0 } ?: 0L
        CoroutineScope(Dispatchers.Main).launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val deviceUuid = deviceIdentityManager.getOrCreateUuid()
                    val canonical = SourceIdentity.canonicalSource(uri.toString(), null)
                    val openStream: () -> java.io.InputStream = {
                        contentResolver.openInputStream(uri)
                            ?: throw java.io.IOException("Could not open selected file")
                    }
                    val digests = SourceIdentity.computeDigests(openStream)
                    val resolvedSize = if (digests.bytesRead > 0) digests.bytesRead else size
                    val backupIdHash = SourceIdentity.backupIdentityHash(deviceUuid, canonical)
                    val revisionHash = SourceIdentity.contentRevisionHash(
                        deviceUuid, canonical, resolvedSize, digests.sha256, modifiedMs
                    )
                    val idempotency = UploadIdempotency(
                        deviceUuid = deviceUuid,
                        logicalSourceKey = canonical,
                        backupIdentityHash = backupIdHash,
                        contentRevisionHash = revisionHash,
                        contentSha256 = digests.sha256,
                        contentMd5 = digests.md5
                    )
                    val uploadManager = DriveUploadManager(applicationContext) {
                        AuthManager.getFreshAccessToken(applicationContext)
                    }
                    val fileId = uploadManager.uploadStream(
                        name = name,
                        size = resolvedSize,
                        mimeType = mime,
                        driveFolderId = cached.id,
                        openStream = openStream,
                        skipExisting = false,
                        idempotency = idempotency
                    ) { bytes, total ->
                        val safeTotal = if (total > 0) total else resolvedSize
                        runOnUiThread {
                            binding.tvManualUploadStatus.text =
                                "$name\nUploading ${formatBytes(bytes)} / ${formatBytes(safeTotal)}"
                        }
                    }
                    val loadedFolders = sourceFolderStore.load()
                    val folderName = loadedFolders.firstOrNull { f ->
                        SourceIdentity.belongsToSourceFolder(uri.toString(), null, f)
                    }?.name ?: "Manual"
                    (application as SyncDriveApp).automaticBackupManager.recordManualUploadCompleted(
                        sourceFolderName = folderName,
                        sourceUri = uri.toString(),
                        sourcePath = null,
                        fileName = name,
                        mimeType = mime,
                        size = resolvedSize,
                        lastModifiedMs = modifiedMs,
                        targetFolderId = cached.id,
                        driveFileId = fileId,
                        deviceUuid = deviceUuid,
                        contentSha256 = digests.sha256
                    )
                    fileId
                }
            }
            result.fold(
                onSuccess = { fileId ->
                    binding.tvManualUploadStatus.text =
                        "$name\nUpload successful.\nDrive file ID: $fileId"
                    refreshAutomaticBackupStatus()
                },
                onFailure = { error ->
                    if (error is AuthManager.AuthorizationRequiredException) {
                        pendingManualUploadAuthorization = true
                        requestDriveAuthorization()
                    } else {
                        binding.tvManualUploadStatus.text = "$name\nUpload failed: ${error.message ?: error::class.java.simpleName}"
                    }
                }
            )
        }
    }

    private fun uploadManualLocalFile(file: File) {
        val account = AuthManager.getLastSignedInAccount(this)?.email
        if (account.isNullOrBlank()) {
            binding.tvManualUploadStatus.text = "Sign in first, then verify the device folder."
            return
        }
        val cached = deviceDriveFolderManager.getCached(account)
        if (cached == null || !deviceDriveFolderManager.isVerified(account)) {
            binding.tvManualUploadStatus.text = "No verified saved device folder. Complete and verify Phase 4 first."
            return
        }
        if (!file.exists() || !file.canRead()) {
            binding.tvManualUploadStatus.text = "File is no longer readable: ${file.name}"
            return
        }
        binding.tvManualUploadStatus.text = "${file.name}\nStarting upload..."
        CoroutineScope(Dispatchers.Main).launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val deviceUuid = deviceIdentityManager.getOrCreateUuid()
                    val canonicalPath = SourceIdentity.normalizePath(file.path)
                    val canonical = SourceIdentity.canonicalSourceFromPath(canonicalPath)
                    val digests = SourceIdentity.computeDigests { file.inputStream() }
                    val backupIdHash = SourceIdentity.backupIdentityHash(deviceUuid, canonical)
                    val revisionHash = SourceIdentity.contentRevisionHash(
                        deviceUuid, canonical, digests.bytesRead, digests.sha256, file.lastModified()
                    )
                    val idempotency = UploadIdempotency(
                        deviceUuid = deviceUuid,
                        logicalSourceKey = canonical,
                        backupIdentityHash = backupIdHash,
                        contentRevisionHash = revisionHash,
                        contentSha256 = digests.sha256,
                        contentMd5 = digests.md5
                    )
                    val uploadManager = DriveUploadManager(applicationContext) {
                        AuthManager.getFreshAccessToken(applicationContext)
                    }
                    val fileId = uploadManager.uploadFile(file, cached.id, idempotency) { bytes, total ->
                        runOnUiThread {
                            binding.tvManualUploadStatus.text =
                                "${file.name}\nUploading ${formatBytes(bytes)} / ${formatBytes(total)}"
                        }
                    }
                    val mime = android.webkit.MimeTypeMap.getSingleton()
                        .getMimeTypeFromExtension(file.extension.lowercase()) ?: "application/octet-stream"
                    val folderName = SourceIdentity.findMatchingSourceFolder(file, sourceFolderStore.load())?.name
                        ?: file.parentFile?.name ?: "Manual"
                    (application as SyncDriveApp).automaticBackupManager.recordManualUploadCompleted(
                        sourceFolderName = folderName,
                        sourceUri = null,
                        sourcePath = canonicalPath,
                        fileName = file.name,
                        mimeType = mime,
                        size = digests.bytesRead,
                        lastModifiedMs = file.lastModified(),
                        targetFolderId = cached.id,
                        driveFileId = fileId,
                        deviceUuid = deviceUuid,
                        contentSha256 = digests.sha256
                    )
                    fileId
                }
            }
            result.fold(
                onSuccess = { fileId ->
                    binding.tvManualUploadStatus.text =
                        "${file.name}\nUpload successful.\nDrive file ID: $fileId"
                    refreshAutomaticBackupStatus()
                },
                onFailure = { error ->
                    if (error is AuthManager.AuthorizationRequiredException) {
                        pendingManualUploadAuthorization = true
                        requestDriveAuthorization()
                    } else {
                        binding.tvManualUploadStatus.text =
                            "${file.name}\nUpload failed: ${error.message ?: error::class.java.simpleName}"
                    }
                }
            )
        }
    }

    private fun formatBytes(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024) return String.format(java.util.Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024) return String.format(java.util.Locale.US, "%.1f MB", mb)
        return String.format(java.util.Locale.US, "%.1f GB", mb / 1024.0)
    }

    private fun ensureDeviceDriveFolder() {
        val account = AuthManager.getLastSignedInAccount(this)?.email
        if (account.isNullOrBlank()) {
            binding.tvDeviceDriveFolderStatus.text = "Authorization failed: Sign in first."
            return
        }
        binding.tvDeviceDriveFolderStatus.text = "Creating device folder..."
        binding.btnCreateVerifyDeviceFolder.isEnabled = false
        CoroutineScope(Dispatchers.Main).launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val uuid = deviceIdentityManager.getOrCreateUuid()
                    val folderName = deviceIdentityManager.folderName(uuid)
                    deviceDriveFolderManager.ensureFolder(account, uuid, folderName)
                }.fold(
                    onSuccess = { "success" to it },
                    onFailure = { error ->
                        val message = when (error) {
                            is DeviceDriveFolderManager.DuplicateFoldersException ->
                                "Multiple matching device folders found; using canonical folder: ${error.folders.first().name}"
                            is DeviceDriveFolderManager.FolderVerificationException ->
                                "Folder verification failed: ${error.message ?: "Drive folder metadata did not match"}"
                            is AuthManager.AuthorizationRequiredException ->
                                "Authorization required"
                            is java.net.SocketTimeoutException -> "Network error: Drive request timed out"
                            is java.io.IOException -> "Network error: ${error.message ?: "Drive request failed"}"
                            else -> "Folder creation failed: ${error.message ?: error::class.java.simpleName}"
                        }
                        message to null
                    }
                )
            }
            binding.btnCreateVerifyDeviceFolder.isEnabled = true
            if (result.first == "Authorization required") {
                pendingDeviceFolderAuthorization = true
                requestDriveAuthorization()
            } else if (result.second != null) {
                val folder = result.second!!
                binding.tvDeviceDriveFolderStatus.text =
                    "Folder name: ${folder.name}\nFolder ID: ${folder.id}\nFolder status: Verified"
                refreshDeviceFolderStatus()
            } else {
                binding.tvDeviceDriveFolderStatus.text = result.first
            }
        }
    }

    override fun onResume() {
        super.onResume()
        updateSignInState()
        refreshDeviceFolderStatus()
        refreshAutomaticBackupStatus()
        val automaticManager = (application as SyncDriveApp).automaticBackupManager
        if (automaticManager.enabled()) {
            automaticManager.reconcileNow()
        }
        refreshPairsList()
        if (binding.layoutTabFolders.visibility == View.VISIBLE) {
            reloadSourceFoldersForUi()
        }
        updateRetryFailedButton()
        checkAnnouncement()
        refreshScheduleDetails()
        if (binding.layoutTabHistory.visibility == View.VISIBLE) {
            loadHistoryTabLogs()
        }
    }

    private fun checkAnnouncement() {
        if (announcementChecked) return
        announcementChecked = true
        announcementScope.launch {
            val notice = withContext(Dispatchers.IO) {
                runCatching { RemoteAnnouncements.fetch(applicationContext) }.getOrNull()
            } ?: return@launch
            val preferences = getSharedPreferences("announcements", Context.MODE_PRIVATE)
            if (notice.id in preferences.getStringSet("dismissed_ids", emptySet()).orEmpty()) return@launch
            if (isFinishing || isDestroyed || !lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) {
                announcementChecked = false
                return@launch
            }
            val dialog = MaterialAlertDialogBuilder(this@MainActivity)
                .setTitle(notice.title).setMessage(notice.message)
                .setNegativeButton(R.string.announcement_later, null)
            notice.updateUrl?.let { url ->
                dialog.setPositiveButton(R.string.announcement_release) { _, _ ->
                    runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                        .onFailure { Toast.makeText(this@MainActivity, "Could not open release page", Toast.LENGTH_LONG).show() }
                }
            }
            dialog.setOnDismissListener {
                val dismissed = preferences.getStringSet("dismissed_ids", emptySet()).orEmpty().toMutableSet()
                dismissed.add(notice.id)
                preferences.edit().putStringSet("dismissed_ids", dismissed).apply()
            }.show()
        }
    }

    override fun onDestroy() {
        runStore.prefs.unregisterOnSharedPreferenceChangeListener(syncPrefsListener)
        scheduler.prefs.unregisterOnSharedPreferenceChangeListener(syncPrefsListener)
        announcementScope.cancel()
        super.onDestroy()
    }

    private fun switchTab(tabIndex: Int) {
        binding.layoutTabStatus.visibility = if (tabIndex == 0) View.VISIBLE else View.GONE
        binding.layoutTabFolders.visibility = if (tabIndex == 1) View.VISIBLE else View.GONE
        binding.layoutTabHistory.visibility = if (tabIndex == 2) View.VISIBLE else View.GONE

        when (tabIndex) {
            0 -> {
                binding.layoutTabStatus.scrollTo(0, 0)
                binding.btnTestGoogleDrive.visibility = View.VISIBLE
                val acc = AuthManager.getLastSignedInAccount(this)
                binding.tvHeaderSubtitle.text = acc?.email ?: "Google Drive Cloud Sync"
            }
            1 -> {
                binding.tvHeaderSubtitle.text = "Synced Folder Pairs"
                reloadSourceFoldersForUi()
                refreshPairsList()
            }
            2 -> {
                binding.tvHeaderSubtitle.text = "Transfer & Activity History"
                loadHistoryTabLogs()
            }
        }
    }

    private fun setupHistoryTab() {
        binding.rvSyncLogsMain.layoutManager = LinearLayoutManager(this)
        binding.rvSyncLogsMain.adapter = logAdapter

        binding.chipAllMain.setOnClickListener { filterHistoryLogs(null) }
        binding.chipUploadedMain.setOnClickListener { filterHistoryLogs("uploaded") }
        binding.chipSkippedMain.setOnClickListener { filterHistoryLogs("skipped") }
        binding.chipFailedMain.setOnClickListener { filterHistoryLogs("failed") }

        binding.btnRetryFailedTabHistory.setOnClickListener { startRetryFailedSync() }

        binding.btnClearHistoryMain.setOnClickListener {
            Thread {
                db.syncLogDao().clearAll()
                runOnUiThread {
                    allHistoryLogs = emptyList()
                    filterHistoryLogs(null)
                }
            }.start()
        }
    }

    private fun loadHistoryTabLogs() {
        Thread {
            allHistoryLogs = db.syncLogDao().getRecent(500)
            runOnUiThread { filterHistoryLogs(null) }
        }.start()
    }

    private fun filterHistoryLogs(action: String?) {
        val filtered = if (action == null) allHistoryLogs else allHistoryLogs.filter { it.action == action }
        logAdapter.submitList(filtered)

        val failedCount = allHistoryLogs.count { it.action == "failed" }
        binding.btnRetryFailedTabHistory.visibility = if (failedCount > 0) View.VISIBLE else View.GONE
        binding.btnRetryFailedTabHistory.text = "Retry Failed Files ($failedCount)"

        binding.tvEmptyHistoryMain.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
        binding.rvSyncLogsMain.visibility = if (filtered.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun showGoogleDriveTestResults(
        signIn: String,
        authorization: String,
        apiConnection: String,
        httpCode: String,
        fileCount: Int
    ) {
        binding.tvGoogleDriveTestResults.visibility = View.VISIBLE
        binding.tvGoogleDriveTestResults.text =
            "Google Sign-In: $signIn\n" +
            "Google Drive Authorization: $authorization\n" +
            "Google Drive API Connection: $apiConnection\n" +
            "HTTP response code: $httpCode\n" +
            "Number of accessible files: $fileCount"
    }

    private fun testGoogleDriveConnection() {
        val signedIn = AuthManager.getLastSignedInAccount(this) != null
        if (!signedIn) {
            showGoogleDriveTestResults("FAILED", "NOT GRANTED", "FAILED", "N/A", 0)
            return
        }

        binding.tvGoogleDriveTestResults.visibility = View.VISIBLE
        binding.tvGoogleDriveTestResults.text = "Checking Google Drive authorization..."
        Identity.getAuthorizationClient(this).authorize(AuthManager.authorizationRequest(this))
            .addOnSuccessListener { result ->
                if (result.hasResolution()) {
                    val pendingIntent = result.pendingIntent
                    if (pendingIntent == null) {
                        showGoogleDriveTestResults("SUCCESS", "NOT GRANTED", "FAILED", "N/A", 0)
                        return@addOnSuccessListener
                    }
                    pendingDriveTestAuthorization = true
                    driveAuthorizationLauncher.launch(IntentSenderRequest.Builder(pendingIntent.intentSender).build())
                    return@addOnSuccessListener
                }

                try {
                    AuthManager.handleAuthorizationResult(this, result)
                    val token = result.accessToken
                    if (token.isNullOrBlank()) {
                        showGoogleDriveTestResults("SUCCESS", "NOT GRANTED", "FAILED", "N/A", 0)
                    } else {
                        requestGoogleDriveFiles(token)
                    }
                } catch (_: Exception) {
                    showGoogleDriveTestResults("SUCCESS", "NOT GRANTED", "FAILED", "N/A", 0)
                }
            }
            .addOnFailureListener {
                showGoogleDriveTestResults("SUCCESS", "NOT GRANTED", "FAILED", "N/A", 0)
            }
    }

    private fun requestGoogleDriveFiles(accessToken: String) {
        CoroutineScope(Dispatchers.Main).launch {
            val response = withContext(Dispatchers.IO) {
                var connection: java.net.HttpURLConnection? = null
                try {
                    val url = java.net.URL(
                        "https://www.googleapis.com/drive/v3/files?pageSize=1&fields=files(id%2Cname%2CmimeType)&q=trashed%3Dfalse"
                    )
                    connection = url.openConnection() as java.net.HttpURLConnection
                    connection.requestMethod = "GET"
                    connection.setRequestProperty("Authorization", "Bearer $accessToken")
                    connection.connectTimeout = 15000
                    connection.readTimeout = 15000
                    val code = connection.responseCode
                    val stream = if (code in 200..299) connection.inputStream else connection.errorStream
                    val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
                    val count = if (code in 200..299) {
                        org.json.JSONObject(body).optJSONArray("files")?.length() ?: 0
                    } else 0
                    code.toString() to count
                } catch (_: Exception) {
                    "-1" to 0
                } finally {
                    connection?.disconnect()
                }
            }
            showGoogleDriveTestResults(
                "SUCCESS",
                "GRANTED",
                if (response.first == "200") "SUCCESS" else "FAILED",
                response.first,
                response.second
            )
        }
    }

    private fun updateSignInState() {
        val account = AuthManager.getLastSignedInAccount(this)
        binding.tvStatus.text = if (account != null) {
            "Connected: ${account.email}"
        } else {
            getString(R.string.not_signed_in)
        }
        if (binding.layoutTabStatus.visibility == View.VISIBLE) {
            binding.tvHeaderSubtitle.text = account?.email ?: "Google Drive Cloud Sync"
        }
        binding.btnSyncNow.isEnabled = isSyncing || account != null
        binding.btnScheduleDaily.isEnabled = account != null
        binding.switchScheduleSync.isEnabled = !scheduleMutation && (account != null || scheduler.enabled)
        binding.btnHeaderSync.isEnabled = !isSyncing && account != null

        // Show/hide storage permission card
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            binding.cardStoragePermission.visibility =
                if (Environment.isExternalStorageManager()) View.GONE else View.VISIBLE
        } else {
            binding.cardStoragePermission.visibility = View.GONE
        }

        // Show/hide sign-in button based on state
        binding.btnSignIn.visibility = if (account != null) View.GONE else View.VISIBLE
    }

    // ═══════ Sync status observation ═══════

    private fun observeSyncWork() {
        WorkManager.getInstance(this)
            .getWorkInfosForUniqueWorkLiveData(SyncWorker.WORK_NAME_MANUAL_SYNC)
            .observe(this, Observer { workInfos ->
                val workInfo = workInfos?.firstOrNull { !it.state.isFinished } ?: workInfos?.maxByOrNull { item ->
                    item.tags.firstOrNull { it.startsWith(SyncScheduler.REQUEST_TAG) }?.removePrefix(SyncScheduler.REQUEST_TAG)?.toLongOrNull()
                        ?: if (item.id.toString() == runStore.prefs.getString("id", null)) runStore.prefs.getLong("started", 0) else 0L
                } ?: return@Observer
                handleWorkInfo(workInfo)
                refreshScheduleDetails()
            })

        WorkManager.getInstance(this).getWorkInfosForUniqueWorkLiveData(SyncScheduler.PERIODIC)
            .observe(this) { refreshScheduleDetails() }
    }

    private fun networkWait(unmetered: Boolean): String? {
        val connectivity = getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val capabilities = connectivity.getNetworkCapabilities(connectivity.activeNetwork)
        return when {
            capabilities == null || !capabilities.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED) -> "Waiting for an internet connection"
            unmetered && connectivity.isActiveNetworkMetered -> "Waiting for an unmetered connection; this network is marked metered"
            else -> null
        }
    }

    private fun handleWorkInfo(workInfo: WorkInfo) {
        isSyncing = !workInfo.state.isFinished
        binding.btnSyncNow.isEnabled = isSyncing || AuthManager.getLastSignedInAccount(this) != null
        binding.btnHeaderSync.isEnabled = !isSyncing && AuthManager.getLastSignedInAccount(this) != null
        when (workInfo.state) {
            WorkInfo.State.RUNNING -> {
                isSyncing = true
                binding.btnSyncNow.text = "Cancel Sync"
                binding.cardSyncStatus.visibility = View.VISIBLE

                val progress = workInfo.progress
                val status = progress.getString(SyncWorker.KEY_STATUS) ?: return
                val currentFile = progress.getString(SyncWorker.KEY_CURRENT_FILE) ?: ""
                val done = progress.getInt(SyncWorker.KEY_FILES_DONE, 0)
                val total = progress.getInt(SyncWorker.KEY_FILES_TOTAL, 0)
                val uploaded = progress.getInt(SyncWorker.KEY_FILES_UPLOADED, 0)
                val skipped = progress.getInt(SyncWorker.KEY_FILES_SKIPPED, 0)
                val failed = progress.getInt(SyncWorker.KEY_FILES_FAILED, 0)
                val activeCount = progress.getInt(SyncWorker.KEY_ACTIVE_COUNT, 0)

                when (status) {
                    SyncWorker.STATUS_SCANNING -> {
                        binding.tvSyncStatusLabel.text = "Checking with Drive…"
                        binding.progressSpinner.visibility = View.VISIBLE
                        if (total > 0) {
                            binding.progressBarSync.visibility = View.VISIBLE
                            binding.progressBarSync.max = total
                            binding.progressBarSync.progress = done
                            binding.tvSyncProgress.visibility = View.VISIBLE
                            binding.tvSyncProgress.text = "$done of $total files verified"
                        } else {
                            binding.progressBarSync.visibility = View.GONE
                            binding.tvSyncProgress.visibility = View.GONE
                        }
                        if (currentFile.isNotEmpty()) {
                            binding.tvCurrentFile.visibility = View.VISIBLE
                            binding.tvCurrentFile.text = currentFile
                        } else {
                            binding.tvCurrentFile.visibility = View.GONE
                        }
                        binding.layoutActiveTransfers.visibility = View.GONE
                        binding.layoutSyncSummary.visibility = View.GONE
                    }
                    SyncWorker.STATUS_SYNCING -> {
                        binding.tvSyncStatusLabel.text = getString(R.string.syncing)
                        binding.progressSpinner.visibility = View.VISIBLE

                        if (total > 0) {
                            binding.progressBarSync.visibility = View.VISIBLE
                            binding.progressBarSync.max = total
                            binding.progressBarSync.progress = done
                            val percent = (done * 100) / total
                            binding.tvSyncProgress.visibility = View.VISIBLE
                            binding.tvSyncProgress.text = "$done of $total files ($percent%)"
                        } else {
                            binding.progressBarSync.visibility = View.GONE
                            binding.tvSyncProgress.visibility = View.GONE
                        }

                        if (currentFile.isNotEmpty()) {
                            binding.tvCurrentFile.visibility = View.VISIBLE
                            binding.tvCurrentFile.text = currentFile
                        } else {
                            binding.tvCurrentFile.visibility = View.GONE
                        }

                        if (activeCount > 0) {
                            binding.layoutActiveTransfers.visibility = View.VISIBLE
                            binding.tvActiveTransfersTitle.text = "Active Uploads ($activeCount simultaneous)"
                            updateSlot(binding.slot0, binding.tvSlot0Name, binding.tvSlot0Progress, binding.pbSlot0, progress.getString(SyncWorker.KEY_SLOT_0))
                            updateSlot(binding.slot1, binding.tvSlot1Name, binding.tvSlot1Progress, binding.pbSlot1, progress.getString(SyncWorker.KEY_SLOT_1))
                            updateSlot(binding.slot2, binding.tvSlot2Name, binding.tvSlot2Progress, binding.pbSlot2, progress.getString(SyncWorker.KEY_SLOT_2))
                            updateSlot(binding.slot3, binding.tvSlot3Name, binding.tvSlot3Progress, binding.pbSlot3, progress.getString(SyncWorker.KEY_SLOT_3))
                        } else {
                            binding.layoutActiveTransfers.visibility = View.GONE
                        }

                        binding.layoutSyncSummary.visibility = View.VISIBLE
                        binding.tvUploaded.text = "↑ $uploaded uploaded"
                        binding.tvSkipped.text = "⊘ $skipped skipped"
                        binding.tvFailed.text = "✕ $failed failed"
                    }
                }
            }
            WorkInfo.State.ENQUEUED, WorkInfo.State.BLOCKED -> {
                isSyncing = true
                binding.btnSyncNow.text = "Cancel Sync"
                binding.cardSyncStatus.visibility = View.VISIBLE
                binding.progressSpinner.visibility = View.GONE
                binding.progressBarSync.visibility = View.GONE
                binding.layoutActiveTransfers.visibility = View.GONE
                binding.tvSyncStatusLabel.text = if (workInfo.runAttemptCount > 0) "Waiting to retry sync" else "Sync queued"
                binding.tvSyncProgress.visibility = View.VISIBLE
                binding.tvSyncProgress.text = networkWait(workInfo.constraints.requiredNetworkType == NetworkType.UNMETERED) ?: if (runStore.prefs.getString("id", null) == workInfo.id.toString())
                    runStore.prefs.getString("message", "Waiting for network or Android") else "Waiting for network or Android to start the upload"
            }
            WorkInfo.State.SUCCEEDED -> {
                isSyncing = false
                binding.btnSyncNow.text = getString(R.string.sync_now)
                binding.cardSyncStatus.visibility = View.VISIBLE
                binding.progressSpinner.visibility = View.GONE
                binding.progressBarSync.visibility = View.GONE
                binding.tvCurrentFile.visibility = View.GONE
                binding.layoutActiveTransfers.visibility = View.GONE

                val output = workInfo.outputData
                val uploaded = output.getInt(SyncWorker.KEY_FILES_UPLOADED, 0)
                val skipped = output.getInt(SyncWorker.KEY_FILES_SKIPPED, 0)
                val failed = output.getInt(SyncWorker.KEY_FILES_FAILED, 0)
                val total = output.getInt(SyncWorker.KEY_FILES_TOTAL, 0)

                binding.tvSyncStatusLabel.text = "✓ " + getString(R.string.sync_complete)
                binding.tvSyncProgress.visibility = View.VISIBLE
                binding.tvSyncProgress.text = "$total files processed"

                binding.layoutSyncSummary.visibility = View.VISIBLE
                binding.tvUploaded.text = "↑ $uploaded uploaded"
                binding.tvSkipped.text = "⊘ $skipped skipped"
                binding.tvFailed.text = "✕ $failed failed"

                updateRetryFailedButton()
            }
            WorkInfo.State.FAILED -> {
                isSyncing = false
                binding.btnSyncNow.text = getString(R.string.sync_now)
                binding.cardSyncStatus.visibility = View.VISIBLE
                binding.progressSpinner.visibility = View.GONE
                binding.progressBarSync.visibility = View.GONE
                binding.tvCurrentFile.visibility = View.GONE
                binding.layoutActiveTransfers.visibility = View.GONE

                val error = workInfo.outputData.getString("error") ?: "Unknown error"
                binding.tvSyncStatusLabel.text = "✕ Sync Failed"
                binding.tvSyncProgress.visibility = View.VISIBLE
                binding.tvSyncProgress.text = error
                binding.tvCurrentFile.visibility = View.GONE

                val uploaded = workInfo.outputData.getInt(SyncWorker.KEY_FILES_UPLOADED, 0)
                val skipped = workInfo.outputData.getInt(SyncWorker.KEY_FILES_SKIPPED, 0)
                val failed = workInfo.outputData.getInt(SyncWorker.KEY_FILES_FAILED, 0)
                if (uploaded > 0 || skipped > 0 || failed > 0) {
                    binding.layoutSyncSummary.visibility = View.VISIBLE
                    binding.tvUploaded.text = "↑ $uploaded uploaded"
                    binding.tvSkipped.text = "⊘ $skipped skipped"
                    binding.tvFailed.text = "✕ $failed failed"
                }

                updateRetryFailedButton()
            }
            WorkInfo.State.CANCELLED -> {
                isSyncing = false
                binding.btnSyncNow.text = getString(R.string.sync_now)
                binding.tvSyncStatusLabel.text = "Sync cancelled"
                binding.tvSyncProgress.visibility = View.VISIBLE
                binding.tvSyncProgress.text = if (scheduler.enabled) "Future scheduled runs remain enabled" else "No more files will be queued by this run"
                binding.progressSpinner.visibility = View.GONE
                binding.progressBarSync.visibility = View.GONE
                binding.layoutActiveTransfers.visibility = View.GONE
                updateRetryFailedButton()
            }
            else -> {}
        }
    }

    private fun updateRetryFailedButton() {
        if (isSyncing) return
        Thread {
            val failedCount = db.syncLogDao().countFailedFiles()
            runOnUiThread {
                if (failedCount > 0 && !isSyncing) {
                    binding.btnRetryFailed.visibility = View.VISIBLE
                    binding.btnRetryFailed.text = "Retry Failed Files ($failedCount)"
                } else {
                    binding.btnRetryFailed.visibility = View.GONE
                }
            }
        }.start()
    }

    private fun startRetryFailedSync() {
        if (isSyncing) return
        val account = AuthManager.getLastSignedInAccount(this)
        if (account == null) {
            Toast.makeText(this, "Please sign in first", Toast.LENGTH_SHORT).show()
            return
        }

        requestSyncNotifications()
        announcementScope.launch {
            try {
                val added = scheduler.enqueue("manual", retryFailed = true)
                Toast.makeText(this@MainActivity, if (added) "Retry queued" else "A sync is already queued or running", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) { if (e is CancellationException) throw e; Toast.makeText(this@MainActivity, SyncPolicy.message(e), Toast.LENGTH_LONG).show() }
        }
    }

    private fun updateSlot(
        slotLayout: View,
        tvName: TextView,
        tvProgress: TextView,
        pb: ProgressBar,
        dataStr: String?
    ) {
        if (dataStr.isNullOrEmpty()) {
            slotLayout.visibility = View.GONE
            return
        }
        val parts = dataStr.split("|")
        if (parts.size >= 3) {
            val name = parts[0]
            val bytes = parts[1].toLongOrNull() ?: 0L
            val total = parts[2].toLongOrNull() ?: 0L
            val percent = if (total > 0) ((bytes * 100) / total).toInt() else 0

            slotLayout.visibility = View.VISIBLE
            tvName.text = name
            tvProgress.text = "${formatFileSize(bytes)} / ${formatFileSize(total)} ($percent%)"
            pb.progress = percent
        } else {
            slotLayout.visibility = View.GONE
        }
    }

    private fun formatFileSize(bytes: Long): String {
        return when {
            bytes < 1024 -> "$bytes B"
            bytes < 1024 * 1024 -> "${bytes / 1024} KB"
            bytes < 1024L * 1024 * 1024 -> "${"%.1f".format(bytes / (1024.0 * 1024))} MB"
            else -> "${"%.2f".format(bytes / (1024.0 * 1024 * 1024))} GB"
        }
    }

    // ═══════ Pair detail ═══════

    private fun openPairDetail(pair: SyncPair) {
        val intent = Intent(this, SyncPairDetailActivity::class.java).apply {
            putExtra(SyncPairDetailActivity.EXTRA_PAIR_ID, pair.id)
            putExtra(SyncPairDetailActivity.EXTRA_LOCAL_PATH, pair.localPath)
            putExtra(SyncPairDetailActivity.EXTRA_DRIVE_FOLDER_ID, pair.driveFolderId)
            putExtra(SyncPairDetailActivity.EXTRA_DISPLAY_NAME, pair.localDisplayName)
        }
        startActivity(intent)
    }

    // ═══════ Permissions ═══════

    private fun requestAllFilesAccess() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (!Environment.isExternalStorageManager()) {
                val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
                intent.data = Uri.parse("package:$packageName")
                startActivity(intent)
            } else {
                Toast.makeText(this, "Storage access already granted", Toast.LENGTH_SHORT).show()
            }
        }
    }

    // ═══════ Folder picking ═══════

    private fun openFolderPicker() {
        val options = arrayOf(
            "📂 Browse Device Folders…",
            "📸 Camera (DCIM)",
            "📥 Downloads",
            "🖼️ Pictures",
            "📄 Documents",
            "💾 Internal Storage (Root)",
            "🔍 System File Picker…",
            "✏️ Enter path manually…"
        )
        AlertDialog.Builder(this)
            .setTitle("Select folder to sync")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> showFolderBrowser(Environment.getExternalStorageDirectory())
                    1 -> promptForDriveDestination(File(Environment.getExternalStorageDirectory(), "DCIM"))
                    2 -> promptForDriveDestination(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS))
                    3 -> promptForDriveDestination(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES))
                    4 -> promptForDriveDestination(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS))
                    5 -> promptForDriveDestination(Environment.getExternalStorageDirectory())
                    6 -> {
                        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                        folderPickerLauncher.launch(intent)
                    }
                    7 -> promptForManualPath()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun refreshSourceFolders() {
        sourceFolderAdapter.update(sourceFolders, sourceFolderStatuses)
        binding.tvSourceFoldersSummary.text =
            if (sourceFolders.isEmpty()) "No source folders selected."
            else "${sourceFolders.size} source folder(s) selected."
        binding.tvSourceFoldersSummary.visibility = View.VISIBLE
        Log.d(
            "SourceFoldersUI",
            "Refresh summary='${binding.tvSourceFoldersSummary.text}' adapterCount=${sourceFolderAdapter.itemCount} emptyStateVisible=${sourceFolders.isEmpty()}"
        )
        sourceFolders.forEach { scanSourceFolder(it) }
    }

    private fun reloadSourceFoldersForUi() {
        val loaded = sourceFolderStore.load()
        sourceFolders.clear()
        sourceFolders.addAll(loaded)
        refreshSourceFolders()
        Log.d("SourceFoldersUI", "Reloaded folders count=${loaded.size}")
    }

    private fun addSourceFolder(candidate: SourceFolder) {
        if (sourceFolderStore.normalizedPath(candidate) != null) {
            val path = candidate.path ?: return
            if (FolderRelationship.isBlockedSharedRelativePath(path)) {
                Toast.makeText(this, "Cannot sync folder inside Android/data or Android/obb. These are restricted by Scoped Storage.", Toast.LENGTH_LONG).show()
                return
            }
        }

        val childrenInsideSelected = sourceFolders.filter { selected ->
            sourceFolderStore.isDuplicateOrChild(selected, candidate).first
        }
        if (childrenInsideSelected.isNotEmpty()) {
            val message = sourceFolderStore.isDuplicateOrChild(childrenInsideSelected.first(), candidate).second
                ?: "This folder is already included in a selected folder."
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
            return
        }

        val children = sourceFolders.filter { selected ->
            sourceFolderStore.candidateContainsSelected(candidate, selected)
        }
        if (children.isNotEmpty()) {
            val names = children.joinToString(", ") { it.name }
            MaterialAlertDialogBuilder(this)
                .setTitle("Replace with parent folder?")
                .setMessage("${candidate.name} contains an already selected folder: $names. Selecting ${candidate.name} will make the existing selection redundant.")
                .setPositiveButton("Replace") { _, _ ->
                    sourceFolders.removeAll(children)
                    sourceFolders.add(candidate)
                    persistSourceFolders(candidate)
                }
                .setNegativeButton("Cancel", null)
                .show()
            return
        }

        if (sourceFolderStore.normalizedPath(candidate) == null && sourceFolders.isNotEmpty()) {
            MaterialAlertDialogBuilder(this)
                .setTitle("Confirm folder selection")
                .setMessage("The app cannot reliably verify overlap for this folder provider. Add it anyway?")
                .setPositiveButton("Add") { _, _ ->
                    sourceFolders.add(candidate)
                    persistSourceFolders(candidate)
                }
                .setNegativeButton("Cancel", null)
                .show()
        } else {
            sourceFolders.add(candidate)
            persistSourceFolders(candidate)
        }
    }

    private fun persistSourceFolders(candidate: SourceFolder) {
        if (!sourceFolderStore.save(sourceFolders)) {
            sourceFolders.removeAll { it.id == candidate.id }
            sourceFolderAdapter.update(sourceFolders, sourceFolderStatuses)
            binding.tvSourceFoldersSummary.text =
                if (sourceFolders.isEmpty()) "No source folders selected."
                else "${sourceFolders.size} source folder(s) selected."
            Toast.makeText(this, "Folder could not be saved. Please try again.", Toast.LENGTH_LONG).show()
            Log.e("SourceFolderStore", "Save verification failed")
            return
        }
        val persisted = sourceFolderStore.load()
        sourceFolders.clear()
        sourceFolders.addAll(persisted)
        refreshSourceFolders()
        val automaticManager = (application as SyncDriveApp).automaticBackupManager
        if (automaticManager.enabled()) {
            automaticManager.onSourceFolderAdded(candidate)
        }
        Toast.makeText(this, "Folder added successfully.", Toast.LENGTH_LONG).show()
        Log.d("SourceFolderStore", "Folder added and reload verified count=${persisted.size}")
    }

    private fun removeSourceFolder(folder: SourceFolder) {
        sourceFolders.removeAll { it.id == folder.id }
        sourceFolderStatuses.remove(folder.id)
        sourceFolderStore.save(sourceFolders)
        (application as SyncDriveApp).automaticBackupManager.pauseRemovedSourceFolder(folder)
        folder.uri?.let { uriString ->
            runCatching {
                contentResolver.releasePersistableUriPermission(
                    Uri.parse(uriString),
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
        }
        refreshSourceFolders()
        refreshAutomaticBackupStatus()
    }

    private fun scanSourceFolder(folder: SourceFolder) {
        sourceFolderStatuses[folder.id] = "Access: Checking…"
        sourceFolderAdapter.update(sourceFolders, sourceFolderStatuses)
        CoroutineScope(Dispatchers.Main).launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    if (folder.uri != null) {
                        val document = DocumentFile.fromTreeUri(this@MainActivity, Uri.parse(folder.uri))
                            ?: return@withContext "Access: Failed\nNo readable folder provider."
                        var files = 0
                        var nestedFolders = 0
                        fun walk(directory: DocumentFile) {
                            for (child in directory.listFiles()) {
                                if (child.isDirectory) {
                                    nestedFolders++
                                    walk(child)
                                } else if (child.isFile) {
                                    files++
                                }
                            }
                        }
                        if (!document.isDirectory) return@withContext "Access: Failed\nSelected item is not a folder."
                        walk(document)
                        "Access: Granted\nFiles found: $files\nNested folders: $nestedFolders"
                    } else {
                        val root = folder.path?.let(::File)
                        if (root == null || !root.exists() || !root.isDirectory) {
                            return@withContext "Access: Failed\nFolder is not available."
                        }
                        var files = 0
                        var nestedFolders = 0
                        fun walk(directory: File) {
                            val entries = directory.listFiles() ?: return
                            for (entry in entries) {
                                if (entry.isDirectory) {
                                    nestedFolders++
                                    walk(entry)
                                } else if (entry.isFile) {
                                    files++
                                }
                            }
                        }
                        walk(root)
                        "Access: Granted\nFiles found: $files\nNested folders: $nestedFolders"
                    }
                } catch (e: Exception) {
                    "Access: Failed\n${e.message ?: "Folder could not be read."}"
                }
            }
            sourceFolderStatuses[folder.id] = result
            sourceFolderAdapter.update(sourceFolders, sourceFolderStatuses)
        }
    }

    private fun showFolderBrowser(currentDir: File) {
        val rootDir = Environment.getExternalStorageDirectory()
        val dir = if (currentDir.exists() && currentDir.isDirectory) currentDir else rootDir

        val subDirs = (dir.listFiles { f -> f.isDirectory && !f.name.startsWith(".") } ?: emptyArray())
            .sortedBy { it.name.lowercase() }
            .toMutableList()

        val items = mutableListOf<String>()
        val itemFiles = mutableListOf<File?>()

        val canGoUp = dir.path != rootDir.path && dir.parentFile != null && dir.path.startsWith("/storage")
        if (canGoUp) {
            items.add("⬆️  .. (Go up)")
            itemFiles.add(dir.parentFile)
        }

        for (sub in subDirs) {
            val count = sub.listFiles()?.size ?: 0
            items.add("📁  ${sub.name}  ($count items)")
            itemFiles.add(sub)
        }

        val title = if (dir.path == rootDir.path) "📂 Internal Storage" else "📂 ${dir.name}"
        val message = "Current location:\n${dir.path}"

        val builder = AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)

        if (items.isEmpty()) {
            builder.setMessage("$message\n\n(No subfolders found)")
        } else {
            builder.setItems(items.toTypedArray()) { _, which ->
                val selected = itemFiles[which]
                if (selected != null) {
                    showFolderBrowser(selected)
                }
            }
        }

        builder.setPositiveButton("✔ Select This Folder") { _, _ ->
            promptForDriveDestination(dir)
        }
        builder.setNegativeButton("Cancel", null)
        builder.show()
    }

    private fun promptForManualPath() {
        val input = EditText(this).apply {
            hint = "/storage/emulated/0/MyFolder"
            setText(Environment.getExternalStorageDirectory().path + "/")
            setSelection(text.length)
        }
        AlertDialog.Builder(this)
            .setTitle("Enter folder path")
            .setMessage("Type or paste the full device path of the folder you want to sync.")
            .setView(input)
            .setPositiveButton("Next") { _, _ ->
                val path = input.text.toString().trim()
                val folder = File(path)
                if (!folder.exists() || !folder.isDirectory) {
                    Toast.makeText(this, "Folder not found: $path", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                promptForDriveDestination(folder)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun treeUriToFile(treeUri: Uri): File? {
        try {
            val authority = treeUri.authority ?: ""

            if (treeUri.scheme == "file") {
                treeUri.path?.let { path ->
                    val f = File(path)
                    if (f.exists()) return f
                }
            }

            var docId: String? = null
            if (DocumentsContract.isTreeUri(treeUri)) {
                docId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
            }
            if (docId == null) {
                docId = runCatching { DocumentsContract.getDocumentId(treeUri) }.getOrNull()
            }

            if (docId == null) {
                val path = treeUri.path ?: ""
                if (path.contains("/tree/")) {
                    docId = Uri.decode(path.substringAfter("/tree/").substringBefore("/document/"))
                } else if (path.contains("/document/")) {
                    docId = Uri.decode(path.substringAfter("/document/"))
                }
            }

            if (authority == "com.android.externalstorage.documents" || authority.contains("externalstorage")) {
                if (docId != null) {
                    val parts = docId.split(":")
                    val volume = parts[0]
                    val relativePath = if (parts.size > 1) parts[1] else ""

                    if (volume.equals("primary", ignoreCase = true)) {
                        val base = Environment.getExternalStorageDirectory()
                        return if (relativePath.isEmpty()) base else File(base, relativePath)
                    } else {
                        val candidates = listOf(
                            File("/storage/$volume/$relativePath"),
                            File("/mnt/media_rw/$volume/$relativePath")
                        )
                        for (candidate in candidates) {
                            if (candidate.exists()) return candidate
                        }
                        File("/storage").listFiles()?.firstOrNull { it.name.equals(volume, ignoreCase = true) }?.let {
                            return if (relativePath.isEmpty()) it else File(it, relativePath)
                        }
                        return File("/storage/$volume/$relativePath")
                    }
                }
            }

            if (authority == "com.android.providers.downloads.documents" || authority.contains("downloads")) {
                if (docId != null) {
                    if (docId.startsWith("raw:")) {
                        val rawPath = docId.substringAfter("raw:")
                        return File(rawPath)
                    }
                    if (docId.startsWith("/storage/")) {
                        return File(docId)
                    }
                    if (docId.contains(":") && docId.startsWith("primary", ignoreCase = true)) {
                        val relativePath = docId.substringAfter(":")
                        return File(Environment.getExternalStorageDirectory(), relativePath)
                    }
                    val downloadId = docId.substringAfterLast(":")
                    if (downloadId.toLongOrNull() != null) {
                        val contentUri = ContentUris.withAppendedId(
                            Uri.parse("content://downloads/public_downloads"),
                            downloadId.toLong()
                        )
                        getDataColumn(contentUri)?.let { return File(it) }
                        val downloadDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                        return downloadDir
                    }
                }
                val downloadDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                if (downloadDir.exists()) return downloadDir
            }

            if (authority == "com.android.providers.media.documents" || authority.contains("media")) {
                if (docId != null) {
                    val parts = docId.split(":")
                    val type = parts.getOrNull(0)
                    val id = parts.getOrNull(1)?.toLongOrNull()
                    if (id != null) {
                        val contentUri = when (type) {
                            "image" -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                            "video" -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                            "audio" -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
                            else -> MediaStore.Files.getContentUri("external")
                        }
                        val itemUri = ContentUris.withAppendedId(contentUri, id)
                        getDataColumn(itemUri)?.let { path ->
                            val f = File(path)
                            return if (f.isDirectory) f else f.parentFile
                        }
                    }
                }
            }

            getDataColumn(treeUri)?.let { path ->
                val f = File(path)
                return if (f.isDirectory) f else f.parentFile
            }

            val decoded = Uri.decode(treeUri.toString())
            if (decoded.contains("/storage/")) {
                val sub = decoded.substring(decoded.indexOf("/storage/"))
                val cleaned = sub.substringBefore("?").substringBefore("#").trim()
                val f = File(cleaned)
                if (f.exists()) return f
            }

            if (docId != null && docId.contains("primary:")) {
                val rel = docId.substringAfter("primary:")
                return File(Environment.getExternalStorageDirectory(), rel)
            }
        } catch (e: Exception) {
            Log.e("MainActivity", "Failed to resolve tree URI", e)
        }
        return null
    }

    private fun getDataColumn(uri: Uri): String? {
        return try {
            contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(MediaStore.MediaColumns.DATA)
                    if (idx != -1) cursor.getString(idx) else null
                } else null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun extractDriveFolderId(rawInput: String): String {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) return ""
        val folderRegex = Regex(".*/folders/([a-zA-Z0-9_-]+).*")
        val folderMatch = folderRegex.find(trimmed)
        if (folderMatch != null) {
            return folderMatch.groupValues[1]
        }
        val idRegex = Regex(".*[?&]id=([a-zA-Z0-9_-]+).*")
        val idMatch = idRegex.find(trimmed)
        if (idMatch != null) {
            return idMatch.groupValues[1]
        }
        if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            val lastSegment = trimmed.substringBefore("?").substringBefore("#").substringAfterLast("/")
            if (lastSegment.isNotEmpty() && lastSegment != "folders") {
                return lastSegment
            }
        }
        return trimmed.substringBefore("?").substringBefore("#")
    }

    private fun promptForDriveDestination(localFolder: File) {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, (12 * resources.displayMetrics.density).toInt(), pad, 0)
        }

        val explanation = TextView(this).apply {
            text = "Copy your Google Drive folder's link or ID and paste it below:\n\n" +
                   "📌 Example URL:\n" +
                   "https://drive.google.com/drive/folders/1A2B3C-xyz123...\n\n" +
                   "💡 Tip: You can paste the entire link. The folder ID will be extracted automatically!"
            textSize = 13.5f
            setPadding(0, 0, 0, (12 * resources.displayMetrics.density).toInt())
        }

        val input = EditText(this).apply {
            hint = "Paste Drive folder link or ID here"
            isSingleLine = true
        }

        container.addView(explanation)
        container.addView(input)

        AlertDialog.Builder(this)
            .setTitle("Sync \"${localFolder.name}\" to Drive")
            .setView(container)
            .setPositiveButton("Add") { _, _ ->
                val raw = input.text.toString()
                val driveFolderId = extractDriveFolderId(raw)
                if (driveFolderId.isEmpty()) {
                    Toast.makeText(this, "Drive folder ID or link is required", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                addPair(localFolder, driveFolderId)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun addPair(localFolder: File, driveFolderId: String) {
        Thread {
            db.syncPairDao().insert(
                SyncPair(
                    localPath = localFolder.path,
                    localDisplayName = localFolder.path,
                    driveFolderId = driveFolderId,
                    driveFolderName = driveFolderId
                )
            )
            runOnUiThread {
                refreshPairsList()
                Toast.makeText(this, "Added sync folder", Toast.LENGTH_SHORT).show()
            }
        }.start()
    }

    private fun removePair(pair: SyncPair) {
        Thread {
            db.syncPairDao().delete(pair.id)
            runOnUiThread { refreshPairsList() }
        }.start()
    }

    private fun refreshPairsList() {
        Thread {
            val pairs = db.syncPairDao().getAll()
            runOnUiThread { pairAdapter.update(pairs) }
        }.start()
    }

    // ═══════ Sync triggers ═══════

    private fun triggerSyncNow() {
        if (AuthManager.getLastSignedInAccount(this) == null) {
            Toast.makeText(this, "Sign in first", Toast.LENGTH_SHORT).show(); return
        }
        requestSyncNotifications()
        announcementScope.launch {
            try {
                val pairs = withContext(Dispatchers.IO) { db.syncPairDao().getAll() }
                if (pairs.isEmpty()) { Toast.makeText(this@MainActivity, "Add a sync folder first", Toast.LENGTH_SHORT).show(); return@launch }
                val added = scheduler.enqueue()
                if (!added) Toast.makeText(this@MainActivity, "A sync is already queued or running", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) { if (e is CancellationException) throw e; Toast.makeText(this@MainActivity, SyncPolicy.message(e), Toast.LENGTH_LONG).show() }
        }
    }
    private fun cancelSync() {
        binding.btnSyncNow.isEnabled = false
        announcementScope.launch {
            try { scheduler.cancelActive(); Toast.makeText(this@MainActivity, "Current sync cancelled; future schedule preserved", Toast.LENGTH_SHORT).show() }
            catch (e: Exception) { if (e is CancellationException) throw e; Toast.makeText(this@MainActivity, SyncPolicy.message(e), Toast.LENGTH_LONG).show() }
            finally { binding.btnSyncNow.isEnabled = isSyncing || AuthManager.getLastSignedInAccount(this@MainActivity) != null; refreshScheduleDetails() }
        }
    }

    companion object {
        const val WORK_NAME_PERIODIC_SYNC = SyncScheduler.PERIODIC
        private const val PREFS_PERIODIC = "syncdrive_periodic_prefs"
        private const val KEY_PERIODIC_ENABLED = "periodic_enabled"
        private const val KEY_PERIODIC_INTERVAL = "periodic_interval_hours"
        private const val KEY_PERIODIC_WIFI_ONLY = "periodic_wifi_only"
    }

    private fun getPeriodicIntervalHours(): Int {
        val prefs = getSharedPreferences(PREFS_PERIODIC, Context.MODE_PRIVATE)
        return prefs.getInt(KEY_PERIODIC_INTERVAL, 24)
    }

    private fun getPeriodicWifiOnly(): Boolean {
        val prefs = getSharedPreferences(PREFS_PERIODIC, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_PERIODIC_WIFI_ONLY, false)
    }

    private fun setupPeriodicSyncUi() {
        val prefs = getSharedPreferences(PREFS_PERIODIC, Context.MODE_PRIVATE)
        val isEnabled = prefs.getBoolean(KEY_PERIODIC_ENABLED, false)
        val intervalHours = getPeriodicIntervalHours()
        val wifiOnly = getPeriodicWifiOnly()

        // Set initial state without triggering listener
        binding.switchScheduleSync.setOnCheckedChangeListener(null)
        binding.switchScheduleSync.isChecked = isEnabled
        updateScheduleUi(isEnabled, intervalHours, wifiOnly)

        binding.switchScheduleSync.setOnCheckedChangeListener { _, checked ->
            if (refreshingScheduleSwitch) return@setOnCheckedChangeListener
            if (checked) {
                val account = AuthManager.getLastSignedInAccount(this)
                if (account == null) {
                    binding.switchScheduleSync.isChecked = false
                    Toast.makeText(this, "Please connect Google account first", Toast.LENGTH_SHORT).show()
                    return@setOnCheckedChangeListener
                }
                enablePeriodicSync(getPeriodicIntervalHours(), getPeriodicWifiOnly())
            } else {
                disablePeriodicSync()
            }
        }

        binding.btnScheduleInterval.setOnClickListener {
            showIntervalPicker()
        }

        binding.btnScheduleNetwork.setOnClickListener {
            showNetworkPicker()
        }
    }

    private fun changeSchedule(action: suspend () -> Unit) {
        if (scheduleMutation) return
        scheduleMutation = true
        binding.switchScheduleSync.isEnabled = false
        binding.btnScheduleInterval.isEnabled = false
        binding.btnScheduleNetwork.isEnabled = false
        announcementScope.launch {
            try { action() }
            catch (e: Exception) {
                if (e is CancellationException) throw e
                Toast.makeText(this@MainActivity, "Schedule could not be updated: ${SyncPolicy.message(e)}", Toast.LENGTH_LONG).show()
            } finally {
                scheduleMutation = false
                binding.switchScheduleSync.isEnabled = AuthManager.getLastSignedInAccount(this@MainActivity) != null || scheduler.enabled
                binding.btnScheduleInterval.isEnabled = true; binding.btnScheduleNetwork.isEnabled = true
                refreshScheduleDetails()
            }
        }
    }
    private fun enablePeriodicSync(intervalHours: Int, wifiOnly: Boolean) {
        requestSyncNotifications()
        changeSchedule { scheduler.configure(intervalHours, wifiOnly) }
    }
    private fun disablePeriodicSync() { changeSchedule { scheduler.disable() } }

    private fun refreshScheduleDetails() {
        if (!::binding.isInitialized || isDestroyed) return
        announcementScope.launch {
            val work = withContext(Dispatchers.IO) {
                runCatching { WorkManager.getInstance(this@MainActivity).getWorkInfosForUniqueWork(SyncScheduler.PERIODIC).get().firstOrNull { !it.state.isFinished } }.getOrNull()
            }
            if (isDestroyed) return@launch
            val desired = scheduler.enabled
            updateScheduleUi(desired, scheduler.hours, scheduler.unmetered)
            if (!scheduleMutation && binding.switchScheduleSync.isChecked != desired) {
                refreshingScheduleSwitch = true
                try { binding.switchScheduleSync.isChecked = desired } finally { refreshingScheduleSwitch = false }
            }
            val error = scheduler.prefs.getString("schedule_error", null)
            binding.tvScheduleStatus.text = when {
                !desired -> "Schedule off"
                error != null -> "Schedule needs attention"
                work == null -> "Restoring schedule…"
                work.state == WorkInfo.State.RUNNING -> "Schedule trigger running"
                else -> "Scheduled • every ${scheduler.hours}h (${if (scheduler.unmetered) "unmetered" else "any network"})"
            }
            fun time(value: Long) = if (value <= 0 || value == Long.MAX_VALUE) "Not recorded" else java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT).format(java.util.Date(value))
            val status = runStore.prefs
            val attempt = status.getLong("started", 0)
            val next = work?.nextScheduleTimeMillis ?: 0
            val battery = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
            val restricted = Build.VERSION.SDK_INT >= 28 && (getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager).isBackgroundRestricted
            binding.tvScheduleDetails.text = buildString {
                append("Last attempt: ${time(attempt)}")
                if (attempt > 0) append("\n${status.getString("state", "")}: ${status.getString("message", "")}")
                append("\nLast successful sync: ${time(status.getLong("last_success", 0))}")
                if (desired) networkWait(scheduler.unmetered)?.let { append("\n$it") }
                if (desired) append("\nNext eligible run: ${time(next)}. Android may delay it.")
                if (restricted) append("\nBackground activity is restricted. Open App background settings.")
                else if (!battery.isIgnoringBatteryOptimizations(packageName)) append("\nBattery optimization is enabled; background runs may be delayed.")
                if (error != null) append("\n$error")
            }
        }
    }

    private fun updateScheduleUi(enabled: Boolean, intervalHours: Int, wifiOnly: Boolean) {
        val netDesc = if (wifiOnly) "Unmetered" else "Any network"
        val intervalDesc = when (intervalHours) {
            1 -> "Every 1h"
            3 -> "Every 3h"
            6 -> "Every 6h"
            12 -> "Every 12h"
            else -> "Every 24h"
        }

        if (enabled) {
            binding.tvScheduleStatus.text = "🟢 Active • $intervalDesc ($netDesc)"
            binding.layoutScheduleOptions.visibility = View.VISIBLE
        } else {
            binding.tvScheduleStatus.text = "⚪ Off • Tap switch to enable"
            binding.layoutScheduleOptions.visibility = View.GONE
        }
        binding.btnScheduleInterval.text = intervalDesc
        binding.btnScheduleNetwork.text = if (wifiOnly) "Unmetered" else "Any Network"
    }

    private fun showIntervalPicker() {
        val options = arrayOf("Every 1 hour", "Every 3 hours", "Every 6 hours", "Every 12 hours", "Every 24 hours (Daily)")
        val hours = arrayOf(1, 3, 6, 12, 24)
        val currentHours = getPeriodicIntervalHours()
        val currentIndex = hours.indexOf(currentHours).let { if (it >= 0) it else 4 }

        AlertDialog.Builder(this)
            .setTitle("Sync Frequency")
            .setSingleChoiceItems(options, currentIndex) { dialog, which ->
                val selectedHour = hours[which]
                val prefs = getSharedPreferences(PREFS_PERIODIC, Context.MODE_PRIVATE)
                prefs.edit().putInt(KEY_PERIODIC_INTERVAL, selectedHour).apply()
                if (binding.switchScheduleSync.isChecked) {
                    enablePeriodicSync(selectedHour, getPeriodicWifiOnly())
                } else {
                    updateScheduleUi(false, selectedHour, getPeriodicWifiOnly())
                }
                dialog.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showNetworkPicker() {
        val options = arrayOf("Any network (Wi-Fi or mobile data)", "Unmetered network (usually Wi-Fi)")
        val currentWifiOnly = getPeriodicWifiOnly()
        val currentIndex = if (currentWifiOnly) 1 else 0

        AlertDialog.Builder(this)
            .setTitle("Network Requirement")
            .setSingleChoiceItems(options, currentIndex) { dialog, which ->
                val selectedWifiOnly = which == 1
                val prefs = getSharedPreferences(PREFS_PERIODIC, Context.MODE_PRIVATE)
                prefs.edit().putBoolean(KEY_PERIODIC_WIFI_ONLY, selectedWifiOnly).apply()
                if (binding.switchScheduleSync.isChecked) {
                    enablePeriodicSync(getPeriodicIntervalHours(), selectedWifiOnly)
                } else {
                    updateScheduleUi(false, getPeriodicIntervalHours(), selectedWifiOnly)
                }
                dialog.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showThemeSelectionDialog() {
        val options = arrayOf("☀️ Light Mode", "🌙 Dark Mode", "🌓 System Default")
        val modes = arrayOf(
            ThemeManager.THEME_LIGHT,
            ThemeManager.THEME_DARK,
            ThemeManager.THEME_SYSTEM
        )
        val currentMode = ThemeManager.getThemeMode(this)
        val selectedIndex = when (currentMode) {
            ThemeManager.THEME_LIGHT -> 0
            ThemeManager.THEME_DARK -> 1
            else -> 2
        }

        AlertDialog.Builder(this)
            .setTitle("App Theme")
            .setSingleChoiceItems(options, selectedIndex) { dialog, which ->
                val chosenMode = modes[which]
                ThemeManager.setThemeMode(this, chosenMode)
                dialog.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun scheduleDailySync() {
        binding.switchScheduleSync.isChecked = true
    }
}
