# QCaller

[Download QCaller for Android](https://github.com/ashishgupta1350/QCaller/releases/latest/download/QCaller.apk) · [Release notes](https://github.com/ashishgupta1350/QCaller/releases)

QCaller is an Android 11+ dial pad, SMS viewer, call blocker, and recording library. It is a GPL-licensed fork of [ShizuCallRecorder](https://github.com/kitsumed/ShizuCallRecorder) at revision `fc637e2c979ef1afe54215104f53606f329a3bbd`. The original copyright and [license terms](LICENSE) apply.

| Tab | What it does |
| --- | --- |
| Phone | Switch between Keypad, Recents, and Contacts. Choose QCaller as Android’s default phone app for incoming and outgoing call controls. |
| Messages | Read received and sent SMS after granting access and open the phone’s messaging app to reply. |
| Recordings | Play, transcribe, and share local files and link the phone’s existing recorder folder. |
| Settings | Manage spam screening and blocked numbers, reopen Permissions and setup, change the local recording folder, and control incoming and outgoing recording. |

**Phone menu** opens recents editing, contact-card scanning, block filters, contact tools, and Settings. Hold a saved key from **2–9** to speed dial. The contact-card scanner recognizes Latin-script text on the phone and lets you correct the fields before opening Android Contacts to save. Contacts can be filtered by favorite or group, searched, or reviewed for entries sharing the same phone number. Removing call-history entries and merging contacts require confirmation and the corresponding Android permissions.

**Settings** includes speed dial, call recording, incoming edge lighting, and calling, carrier, and SIM links. Android provides the hardware-button answer and end-call controls. Edge lighting applies to eligible calls passed to QCaller for screening and requires permission to display over other apps.

## App updates

QCaller checks GitHub for stable releases in the background and can notify you when an update is available. Open **Settings → About → Check for updates** to check manually. The APK must match the installed app’s package and signing certificate. Android may ask for permission to install updates from QCaller.

Publish a stable GitHub release tagged `v<versionName>` with a signed asset named `QCaller.apk`. Increment both Android version fields and use the same signing key for each release.

## Incoming caller ID and spam

Open **Settings → Block and filter** to enable Call screening. Allow **Display over other apps** for the incoming call bar. Blue means the caller is unflagged. Red distinguishes blocked numbers, on-device spam marks, matches from a loaded list, and failed carrier caller-ID verification. Android decides which calls are passed to screening, including how it handles private or withheld callers. When the bar cannot be shown, QCaller uses a caller-ID notification if notifications are allowed.

Open **Spam data sources** to import a trusted CSV or enter a licensed HTTPS feed for daily updates. Use one flagged number per line with an optional label after a comma. E.164 numbers such as `+91…` are preferred. The previous list stays available if a refresh fails. The caller lookup runs locally. Truecaller uses community reports for its own list, while [tellows offers a partner score-list feed](https://www.tellows.in/s/about-en/tellows-api-partnership-program). There is no shared third-party list bundled in this build.

## Set up on a phone

1. Install the APK and open **QCaller**. Tap **Continue setup** to review Android’s permission prompts and choose a spam screening app. On phones with recording available, setup also asks for background activity. Android’s installer must allow the restricted SMS and call-log permissions.
2. Automatic recording defaults to on for incoming and outgoing calls when recording is available. QCaller creates its private recording folder on first launch. Find the audio in **Recordings → On this phone** or change the destination in **Settings**. To finish skipped authorization steps later, open **Settings → Permissions and setup**.
3. With everyone’s consent, test one answered incoming call and one outgoing call. Play each recording and check both voices. The recorder adds no spoken notice to the call. Any separate announcement made by the system dialer follows that dialer’s own behavior.
4. If your phone already records calls, use **Recordings → Link phone recordings** and select the phone’s call recording folder. On supported OnePlus devices, this can be **Music → Recordings → Call Recordings**. Existing files appear in the list. Use **Share recording** to open Android’s share sheet for an individual file.
5. In **Settings → Block and filter**, tap **Enable call screening**, pick QCaller, and add numbers you want blocked. Include the country code for international numbers. The blocklist stays on the phone and uses Android’s incoming call-screening role.

Play distribution of a build with SMS and call-history permissions has [additional requirements](https://developer.android.com/guide/topics/permissions/default-handlers). Android decides which calls are eligible for [screening](https://developer.android.com/reference/android/telecom/CallScreeningService).

## Recording deployment

This build uses [Shizuku](https://shizuku.rikka.app/guide/setup/) as its recording backend. It must be installed and running on eligible devices for two-way call capture. The app UI reports whether recording is available. The [upstream troubleshooting guide](https://kitsumed.github.io/ShizuCallRecorder/troubleshooting) covers firmware and audio routing.

## Google Drive backup

Open **Settings → Google Drive backup** and connect the Google account with edit access to
**CallRecordings-Folder-OG**. In Google's picker, search for the folder name, touch and hold its tile,
and tap **Insert**. QCaller backs up newly finalized recordings and uploads queued audio when the phone
reconnects. Existing recordings stay on the phone. Drive copies inherit the destination folder's sharing.

Use **Send test recording** to upload a short synthetic WAV. QCaller verifies matching file content in
Drive before uploading and reuses the same Drive file ID when retrying an interrupted upload.

## Call transcription

Add Gemini API keys and an optional Groq key under **Settings → Transcription**. In **Recordings**, open the recording’s three-dot menu and choose **Transcribe**. After you confirm, QCaller uses Gemini 3.5 Transcribe and switches between available Gemini keys as needed. When Gemini fails and a Groq key is configured, Groq Whisper Large V3 Turbo transcribes the remaining audio. Gemini 3.6 Flash summarizes the combined transcript when a Gemini key is available. **Call notes** opens on the **Summary** tab and lets you view and copy either the summary or the transcript. To update a saved summary, use **Regenerate summary** in that tab. Summaries default to English. In Settings you can choose the language spoken on the call. QCaller saves results locally and encrypts the keys using Android Keystore.

Use a free-tier Google AI Studio project for free quota. Google may use free-tier submissions to improve its products. QCaller sends long recordings as parts of up to five minutes and waits between requests to accommodate Gemini’s per-minute quota. Each part uses its own transcription request. [Gemini audio transcription](https://aistudio.google.com/docs/transcribe) · [Gemini pricing](https://aistudio.google.com/docs/pricing#gemini-3.5-transcribe)

## Build the APK

Use JDK 17+, Android SDK 37, and Gradle 9.8.2. Set `ANDROID_HOME` to the Android SDK folder, then run `gradle :app:assembleDebug`. The APK is written to `app/build/outputs/apk/debug/app-debug.apk`.
