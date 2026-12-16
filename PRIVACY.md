# Privacy Policy for Sync Drive

**Effective Date:** October 18, 2026  
**Last Updated:** December 16, 2026

Sync Drive ("we", "our", or "the app") is an open-source Android application designed to mirror local device folders to your Google Drive account.

We value your privacy. This policy outlines how your information is handled when using Sync Drive.

---

## 1. Information We Access and How It Is Used

### Google Account & Drive Access
- **Google Sign-In & Authentication:** The app uses Google Sign-In to authenticate your account and obtain an OAuth2 access token. We access your email address and profile identity solely to display your active account in the application.
- **Google Drive Data (`https://www.googleapis.com/auth/drive`):** The app accesses the Drive folders you specify to upload files, list metadata, compare content checksums, and download original files into a phone destination you select using Drive → Phone. Restore does not modify or delete Drive files.
- **Local Device Storage:** The app requests storage permissions exclusively to scan, read, and upload the folders and files you select, and create verified restored files in the phone destination you choose. Existing different files are kept as conflicts.

---

## 2. Data Storage and Transfer

- **Direct Communication:** All file transfers and Drive API requests occur directly between your Android device and Google's official servers (`https://www.googleapis.com`).
- **No Third-Party Servers:** We do **not** operate any intermediary servers, databases, or analytics services. Your files, access tokens, and metadata are **never** transmitted to us or any third party.
- **Scheduled sync diagnostics:** The app stores recent sync attempt times, results, counts, cancellation markers and the last successful sync locally so scheduled activity and failures can be shown in the app. These diagnostics are not uploaded to the developer.
- **Local Storage:** The app stores sync configurations and upload history in a private SQLite database. Restore destination grants, tracked partial-download identifiers, and recent verification/restore CSV reports are stored locally. Partial downloads remain in the chosen phone destination so interrupted restores can resume; clearing app data removes their tracking, not those destination files.
- **Announcements:** The app requests a public announcement file from GitHub. Google tokens, backup filenames and file contents are not sent with that request; GitHub receives ordinary network request information such as the IP address.

---

## 3. Google API Limited Use Disclosure

Sync Drive's use and transfer to any other app of information received from Google APIs will adhere to the [Google API Services User Data Policy](https://developers.google.com/terms/api-services-user-data-policy), including the **Limited Use** requirements.

Specifically:
- We do not use Google user data to serve advertisements.
- We do not allow humans to read your data unless required by law or with your explicit consent for technical support.
- We do not sell or transfer your data to third parties.

---

## 4. Permissions Used

- **`INTERNET` & `ACCESS_NETWORK_STATE`:** Required to communicate directly with Google Drive APIs.
- **`READ_EXTERNAL_STORAGE` / `MANAGE_EXTERNAL_STORAGE`:** Required to read the files you choose to backup.
- **`FOREGROUND_SERVICE` & `POST_NOTIFICATIONS`:** Used to run sync operations reliably in the background and display real-time upload progress.
- **`RECEIVE_BOOT_COMPLETED`:** Allows scheduled periodic sync tasks to persist across device reboots if configured by the user.

---

## 5. Data Retention and Deletion

- You can revoke the app's access to your Google account at any time via [Google Account Security Settings](https://myaccount.google.com/permissions).
- Uninstalling the application or clearing app data deletes all locally stored sync pairs, history, and cached credentials immediately.

---

## 6. Open Source & Transparency

Sync Drive is free, open-source software. You can inspect the source code and verify our privacy and security practices at:  
[https://github.com/adityakumar027/Sync-Drive](https://github.com/adityakumar027/Sync-Drive)

---

## 7. Contact Us

If you have questions about this Privacy Policy, please contact the developer via GitHub Issues at:  
[https://github.com/adityakumar027/Sync-Drive/issues](https://github.com/adityakumar027/Sync-Drive/issues)
