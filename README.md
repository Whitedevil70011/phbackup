<div align="center">
  <img src="assets/logo.png" width="130" height="130" alt="Sync Drive Logo" style="border-radius: 26px;" />
  <h1>🔄 Sync Drive</h1>
  <p><b>Mirror Android device folders to Google Drive with resilient, background multi-thread sync</b></p>

[![Android](https://img.shields.io/badge/Platform-Android-green.svg)](https://developer.android.com)
[![API](https://img.shields.io/badge/Min%20API-26%20(Oreo)-blue.svg)](https://developer.android.com/about/versions/oreo)
[![Kotlin](https://img.shields.io/badge/Language-Kotlin-purple.svg)](https://kotlinlang.org)
[![License](https://img.shields.io/badge/License-MIT-yellow.svg)](LICENSE)
[![GitHub Release](https://img.shields.io/github/v/release/adityakumar027/Sync-Drive?color=blue&logo=github)](https://github.com/adityakumar027/Sync-Drive/releases/latest)

</div>

A robust, private Android application that **mirrors your device folders to Google Drive** with folder structures preserved. Features **resumable chunked uploads**, **4 simultaneous upload workers**, **filename/size matching**, **smart file filtering**, **Light/Dark modes**, and **customizable background scheduling**.

Built to solve the #1 problem with lightweight sync apps: **large files (>20 MB) silently failing** due to single-POST timeouts, OS process kills, or Google Drive API rate limits.

---

## ✨ Key Features

### ⏱️ Reliable Sync Controls (v1.6.0)
- **Cancel the current sync:** the in-app button and notification action stop the shared manual/scheduled upload job and disconnect its active requests. Cancelling a run keeps future periodic runs enabled. Switching the periodic schedule **off** also cancels its automatic upload, while a separately started manual upload is left running.
- **One upload queue:** manual sync, Retry Failed and periodic triggers share a unique queue, preventing overlapping upload runs. Existing periodic settings are migrated automatically when the app opens; a saved enabled schedule is reconciled with WorkManager.
- **Real status:** see the last attempt, result/retry reason, last successful sync and next eligible periodic run. The app explains waiting for internet/unmetered connections and links to Android’s app background settings. Android battery policies can still delay periodic work; the displayed interval is not an exact alarm.
- **Upload compatibility (v1.6.1):** restore v1.4 filename/size matching, upload creation and retry behaviour. Keep scheduling and cancellation support. Remove the v1.6 modification-time upload trigger, reserved-ID creation and in-place update path.
- **Automatic duplicate-folder handling:** same-named Drive folders under the configured destination are handled without a picker. A remembered folder ID is reused; otherwise prior sync records take priority, with a deterministic ID fallback. Filename/size matching checks all equivalent folders, including nested duplicates, before queuing uploads into the selected destination. Existing files and folders are not moved, merged or deleted. Failed/incomplete duplicate-folder searches stop before uploads instead of assuming missing files. This retains the original name/size comparison, not content verification.
- **Clear verification exclusions:** the CSV now records excluded-file sizes and specific reasons, and distinguishes disappearing/unreadable entries from empty files without changing upload exclusion rules.

### ☁️ → 📱 Drive to Phone (v1.6.0)
- Open the separate **Drive → Phone** section, paste a Drive folder link/ID (or choose a saved sync source), and select a phone destination. The selected Drive folder’s **contents** are restored directly into that destination with subfolders preserved, including empty folders.
- **Avoid repeat downloads:** files already at the intended relative path are compared by exact size and MD5 and skipped when they match. Different files with the same name are kept and reported as conflicts. Identical duplicate Drive entries are restored once; different duplicate entries or ambiguous folders are reported for review. Identical content at another path does not replace the intended folder structure.
- **Verified and resumable:** downloads use tracked temporary files, retry interrupted transfers with byte ranges, and check size and MD5 before final save. Start again with the same source, account and destination to resume partials and skip completed matching files. Low space, lost access and incomplete listings cannot produce an all-files-restored claim. Review or export the restore CSV for skipped, conflicting, unsupported or failed items.
- Choose phone/SD-card storage with Android’s folder picker. On Android 11+ with all-files access already granted, the built-in browser can also select internal-storage root or create a destination folder. Google Docs/Sheets/Slides and shortcuts are reported as unsupported; this restores original uploaded files, not phone settings or private app data. Drive files are never modified by restore.

### 🛡️ Verify Backup (v1.4.0)
- Open **Status → Verify Backup → Start verification** after uploads finish. The app independently checks your configured folders against Drive by **relative path, exact byte size and MD5 content checksum**. It does not trust upload history, download the backup, or modify phone/Drive files.
- See matched files and problems, then **export the detailed CSV report** for missing, different, unreadable, changed or ambiguous files, exclusions, Drive-only files, and direct-child file counts/byte totals for each folder. Duplicate Drive names and incomplete listings cannot produce a successful full check.
- Keep the phone charged and connected; checking a large backup reads every included local file and can take hours. Avoid changing files or running uploads during verification. Interrupted checks are marked incomplete; start a new check to finish verification.
- **Coverage is limited to selected sync folders and the existing upload rules.** Hidden/excluded files, empty files, private app data and unselected folders are not verified. Excluded directories are reported without counting their contents. A matching result is not a full phone backup; test restoring important files and back up app data before a factory reset.
- **Announcements:** v1.4.0 and later check the public [`announcements.json`](announcements.json) on opening and show each enabled notice once per ID, within its version-code range. Maintainers can change the ID, title, message and optional GitHub release URL for future notices. Offline or invalid notices do not block the app. Older installed versions must first be updated manually; no remote APK installation occurs.

### 🚀 Resilient Upload Engine
- **Resumable chunked uploads**: Uploads in 8 MB chunks; resumable sessions recover transient transfer interruptions while the worker is alive. A restarted job checks Drive again and may restart an incomplete file.
- **Direct upload optimization**: Files under 5 MB use direct multipart upload for maximum speed.
- **No file size limit**: Handles multi-GB video archives, large ZIP files, and camera dumps.
- **Exponential backoff**: Uses bounded request/file retries and WorkManager backoff for rate limits, network errors and 5xx server errors. Permanent access errors require attention.
- **Automatic OAuth token refresh**: Smoothly refreshes expired access tokens on HTTP 401 Unauthorized mid-transfer.

### ⚡ 4-Thread Simultaneous Engine
- **4 concurrent upload workers**: Multiple files upload simultaneously over high-speed networks.
- **Real-time slot dashboard**: Live visual indicators for Slot 0..3 with active file name, byte transfers, and progress bars.
- **Background execution safety**: Optimized for Android 12, 13, and 14 (`targetSdk 34`), with visible status and bounded retries when Android blocks foreground execution.
- **Completion notifications**: Live status updates and background finish summaries in your notification tray.

### 🧠 Smart Deduplication & Data Consistency
- **Original upload behaviour**: matching names and sizes are skipped; files needing upload use the v1.4 create path. Changed files can coexist with an older Drive copy. This release does not automatically deduplicate or merge existing content.
- **Batch folder verification**: Fetches folder contents from Drive in bulk and caches them in memory for $O(1)$ lookups.
- **Fast re-sync**: Synced files are recorded in SQLite, allowing subsequent re-scans of tens of thousands of files to complete in seconds.

### 🔍 High-Performance File Filtering (Original Fast Rules)
- **Zero Chunk & Cache Leaks**: Strictly skips all hidden directories (`.*`) such as `.thumbnails/`, `.trashed/`, `.cache/`, and `.facebook/` at the directory traversal level, ensuring the scanner finishes in seconds and never leaks thousands of thumbnail/chunk files.
- **Hidden & Temp Files Filtered**: Files starting with a dot (`.*`), thumbnail database files (`thumbdata*`), and temporary extensions (`.tmp`, `.part`, `.nomedia`, `.crdownload`, etc.) are cleanly and instantly skipped.

### ⏰ Interactive Periodic Background Sync
- **Live ON/OFF Switch**: Instantly toggle background synchronization on or off.
- **Customizable Intervals**: Choose from **Every 1 hour**, **3 hours**, **6 hours**, **12 hours**, or **24 hours (Daily)**.
- **Network Constraints**: Run on **Any Network (WiFi + Mobile Data)** or restrict to **WiFi Only**.

### 🎨 Modern Material 3 UI & Dark Mode
- **Light & Dark Theme Switcher**: Tap the theme button in the top toolbar to choose between ☀️ **Light Mode**, 🌙 **Dark Mode**, or 🌓 **System Default**.
- **Built-in Folder Browser**: Easily pick any folder on internal storage without getting blocked by Android Scoped Storage restrictions.
- **Smart Link Parser**: Paste raw Google Drive URLs or folder IDs; the app extracts the ID automatically.

---

## 📥 Download & Quick Start

Sync Drive is ready to use out-of-the-box on any Android device (Android 8.0+ / API 26+).

### 1. Download & Install
Download the latest APK directly onto your Android device:

👉 **[Download SyncDrive v1.6.0 APK](https://github.com/adityakumar027/Sync-Drive/releases/download/v1.6.1/SyncDrive-v1.6.1.apk)**

*(Or download `SyncDrive.apk` from the [Latest GitHub Release](https://github.com/adityakumar027/Sync-Drive/releases/latest)).*

---

### 2. Sign In with Google
1. Open **Sync Drive** on your device.
2. Tap **"Sign In with Google"** and choose your Google account.
3. *First-time sign-in:* Since this app communicates directly with your Google Drive using your personal credentials, you will see a *"Google hasn't verified this app"* screen. Tap **Advanced** → **Go to Sync Drive (unsafe)** → **Allow**.

---

### 3. Grant Storage Access
Tap **"Grant Storage Access"** when prompted to allow the app to discover and mirror your selected folders.

---

### 4. Configure Sync Folders
1. Tap **"+ Add Sync Folder"**.
2. Pick any local directory on your phone (e.g., `DCIM/Camera`, `Documents`, `Music`, `Download`).
3. Enter your destination **Google Drive Folder ID** or paste the full Drive folder URL:
   ```
   https://drive.google.com/drive/folders/1A2B3C4D5E6F7G8H...
                                          ^^^^^^^^^^^^^^^^
   ```
4. Tap **"Sync Now"** for an immediate backup, or switch on **"Periodic Background Sync"** to let the app backup automatically!

---

## 🏗️ Architecture Deep-Dive

Sync Drive is architected around Android Jetpack components and Google's official Drive API v3 client library:

```
┌─────────────────────────────────────────────────────────────────┐
│                           UI LAYER                              │
│   MainActivity (Dashboard & Tabs)  •  ThemeManager              │
│   SyncPairDetailActivity          •  SyncHistoryActivity        │
└────────────────────────────────┬────────────────────────────────┘
                                 │ Observes LiveData & Triggers Work
┌────────────────────────────────▼────────────────────────────────┐
│                   WORKMANAGER ORCHESTRATION                     │
│   Manual / scheduled uploads share "manual_sync" queue         │
│                SyncWorker (CoroutineWorker)                     │
└───────────┬────────────────────┬────────────────────┬───────────┘
            │                    │                    │
┌───────────▼──────────┐ ┌───────▼──────────┐ ┌───────▼───────────┐
│    LOCAL STORAGE     │ │  LOCAL DATABASE  │ │   GOOGLE DRIVE    │
│     FileScanner      │ │   Room SQLite    │ │   Drive API v3    │
│  • Smart Media Filter│ │   • sync_pairs   │ │ DriveFolder-      │
│  • Directory Walker  │ │   • synced_files │ │   Resolver        │
│                      │ │   • sync_logs    │ │ DriveUpload-      │
│                      │ │                  │ │   Manager         │
└──────────────────────┘ └──────────────────┘ └───────────────────┘
```

### Module Breakdown

| Class / File | Responsibility |
|---|---|
| [`DriveUploadManager.kt`](app/src/main/java/com/example/drivesyncfix/DriveUploadManager.kt) | **Core upload engine.** Handles `MediaHttpUploader` chunked uploads, in-place updates via `files().update()`, exponential backoff handlers, and HTTP 401 token refreshes. |
| [`SyncWorker.kt`](app/src/main/java/com/example/drivesyncfix/SyncWorker.kt) | **Sync orchestrator.** Jetpack `CoroutineWorker` running on `Dispatchers.IO`. Dispatches 4 parallel upload coroutines via Kotlin channels with background safety. |
| [`DriveFolderResolver.kt`](app/src/main/java/com/example/drivesyncfix/DriveFolderResolver.kt) | **Drive folder tree mirroring.** Lazily creates nested Drive folders to match local directories, and batch-fetches remote folder contents to cache Drive file IDs. |
| [`FileScanner.kt`](app/src/main/java/com/example/drivesyncfix/FileScanner.kt) | **Smart local file discovery.** Traverses directories, includes valid user photos/audios/docs (even if hidden), and ignores gallery thumbnail caches, system junk, and temporary chunks. |
| [`SyncDatabase.kt`](app/src/main/java/com/example/drivesyncfix/SyncDatabase.kt) | **Room SQLite persistence.** Manages folder pairs (`sync_pairs`), file synchronization records (`synced_files`), and audit logs (`sync_logs`). |
| [`AuthManager.kt`](app/src/main/java/com/example/drivesyncfix/AuthManager.kt) | **Authentication.** Google Sign-In (`play-services-auth`) and background OAuth2 access token generation via `GoogleAuthUtil`. |
| [`ThemeManager.kt`](app/src/main/java/com/example/drivesyncfix/ThemeManager.kt) | **Theme management.** Manages Light, Dark, and System Default theme modes with persistent `SharedPreferences`. |
| [`MainActivity.kt`](app/src/main/java/com/example/drivesyncfix/MainActivity.kt) | **Main UI.** Real-time slot progress display, folder management, theme selection, and periodic sync card. |

---

### Sync Lifecycle (Every Sync Execution)

1. **Phase 1: Local Scan**: `FileScanner` traverses your selected local folders. User photos, audios, videos, and documents are queued, while thumbnail caches and temporary files are filtered out.
2. **Phase 2: Remote Batch Verification**: `DriveFolderResolver` queries Google Drive in batch pages (up to 1,000 files/page). Each local file is compared against the Drive listing and the local `synced_files` database:
   - **Exact Match** (Same size & timestamp): **Skipped** (0 bytes transferred).
   - **File Exists with Changes**: Queued for upload using the original v1.4 create behaviour.
   - **New File**: Queued for **new upload**.
3. **Phase 3: 4-Worker Parallel Upload**: Tasks are fed into an asynchronous channel. 4 coroutines upload concurrently, streaming byte progress to Slots 0–3.
4. **Phase 4: SQLite Commit**: Once Google Drive confirms the upload with an HTTP 200 and issues a committed file ID, the record is immediately committed to SQLite.

---

## 🛠️ Step-by-Step Guide: Building from Source Code

Anyone can build this app from source code using standard free tools. Follow these steps:

### 1. Prerequisites
- **JDK 17**: Required to compile modern Kotlin and Android Gradle Plugin 8.x.
  - *macOS (Homebrew)*: `brew install openjdk@17`
  - *Ubuntu/Debian*: `sudo apt install openjdk-17-jdk`
  - *Windows*: Download from [Adoptium Temurin 17](https://adoptium.net/temurin/releases/?version=17)
- **Android SDK** (API 34) or **Android Studio Hedgehog+**.
- **Git** installed on your system.

---

### 2. Clone the Repository
```bash
git clone https://github.com/adityakumar027/Sync-Drive.git
cd Sync-Drive
```

---

### 3. Set Up Your Free Google Cloud OAuth Credentials
Because this app does not bundle private API keys, you create your own free Google Cloud client:

1. Visit the [Google Cloud Console](https://console.cloud.google.com/).
2. Create a new project (e.g., `"My Sync Drive"`).
3. In the sidebar, go to **APIs & Services** → **Library**, search for **Google Drive API**, and click **Enable**.
4. Go to **APIs & Services** → **OAuth consent screen**:
   - User Type: **External**.
   - App name: `Sync Drive`.
   - Enter your email address.
   - Under **Test Users**, add your personal Google account email.
5. Go to **APIs & Services** → **Credentials** → **Create Credentials** → **OAuth client ID**:
   - Application Type: **Android**.
   - Package name: `com.example.drivesyncfix`
   - **SHA-1 certificate fingerprint**: Get this from your computer's debug keystore by running:
     ```bash
     keytool -list -v -keystore ~/.android/debug.keystore -alias androiddebugkey -storepass android -keypass android
     ```
     *(On Windows: `%USERPROFILE%\.android\debug.keystore`)*.
   - Copy the `SHA1` fingerprint and paste it into the Google Cloud Console. Click **Save**.

---

### 4. Build the APK

Run the Gradle wrapper:

* **macOS / Linux**:
  ```bash
  ./gradlew assembleDebug
  ```
* **Windows (Command Prompt / PowerShell)**:
  ```cmd
  gradlew.bat assembleDebug
  ```

Once compilation completes, your APK is generated at:
```
app/build/outputs/apk/debug/app-debug.apk
```

---

### 5. Install on Your Device

- **Via ADB (Command Line)**:
  ```bash
  adb install -r app/build/outputs/apk/debug/app-debug.apk
  ```
- **Manual**: Transfer `app-debug.apk` to your phone via USB cable, Google Drive, or messaging app, and tap to install!

---

## 🔒 Privacy & Security

- **Direct-to-Drive**: Data transfers directly from your device to your personal Google Drive account. No intermediate proxy servers or third-party databases.
- **Zero Analytics**: No telemetry, crash reporters, or advertising trackers.
- **Minimal Permissions**: The `MANAGE_EXTERNAL_STORAGE` permission reads folders you designate for backup and writes to a destination you select for Drive-to-phone restore.

---

## 📋 Tech Stack

| Component | Technology |
|---|---|
| **Language** | Kotlin 1.9+ |
| **Minimum SDK** | Android 8.0 (API 26) |
| **Target SDK** | Android 14 (API 34) |
| **UI Framework** | Material Design 3 + ViewBinding |
| **Cloud Storage** | Google Drive API v3 (Official Java Client) |
| **Authentication** | Google Sign-In (`play-services-auth`) |
| **Background Scheduling** | Android Jetpack `WorkManager` (Foreground & Periodic) |
| **Local Database** | Jetpack `Room` (SQLite) |
| **Concurrency** | Kotlin Coroutines (`Dispatchers.IO`) + Channels |

---

## 📄 License

This project is licensed under the MIT License — see the [LICENSE](LICENSE) file for details.
