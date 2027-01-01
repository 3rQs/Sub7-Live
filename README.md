# Sub7-Live

Android live subtitle app using **MediaProjection + AudioPlaybackCapture** (Android 10 / API 29+) with **Google Gemini** real-time speech-to-text and translation.

## Features

- Capture system audio from other apps/videos via `AudioPlaybackCaptureConfiguration`
- Send PCM audio to Google Gemini for speech recognition and Thai translation
- Display real-time subtitles on screen
- **Overlay mode**: Show subtitles floating above other apps (SYSTEM_ALERT_WINDOW)
- **Settings screen**: Configure API key, target language, model, font size
- **Secure API key storage**: API key stored in `EncryptedSharedPreferences` (Android Keystore-backed)
- **Voice Activity Detection (VAD)**: Only sends speech segments to Gemini, reducing API cost
- **Audio segmentation**: Buffers audio into sentence-level segments before sending
- **Rate limiting**: Prevents exceeding Gemini API quota
- **Log rotation**: Log files rotate at 5 MB to prevent filling storage
- **Broadcast permission**: Signature-level permission protects subtitle data from other apps

## Security Improvements

| Item | Implementation |
|------|---------------|
| API Key | Stored in `EncryptedSharedPreferences` (not in source code or Intent) |
| Backup | `android:allowBackup="false"` |
| Exported components | `MainActivity` and `AudioCaptureService` set `exported="false"` |
| Broadcast receiver | Custom `signature`-level permission `จ.mimi.livesubtitle.permission.RECEIVE_SUBTITLE` |
| Storage | Uses `getExternalFilesDir()` (Scoped Storage compatible), no `WRITE_EXTERNAL_STORAGE` |

## Project Structure

```
app/
  src/main/
    AndroidManifest.xml
    java/com/mimi/livesubtitle/
      MainActivity.kt           # Main UI, settings button, API status, log rotation
      SettingsActivity.kt       # Settings: API key, language, model, font size
      AudioCaptureService.kt    # Foreground service: audio capture, VAD, segmentation, rate limit
      OverlayService.kt         # Floating overlay window for subtitles
      GeminiClient.kt           # Centralized Gemini API client (OkHttp + Coroutines)
      GeminiResponseParser.kt   # Testable JSON response parser
      SecureApiKeyStore.kt      # EncryptedSharedPreferences for API key
      VoiceActivityDetector.kt  # Energy-based VAD
      RateLimiter.kt            # API call rate limiter
      MutableRateLimiter.kt     # Mutable rate limiter
    res/
      layout/activity_main.xml
      layout/activity_settings.xml
      layout/overlay_subtitle.xml
      values/strings.xml
      values/colors.xml
      values/themes.xml
  src/test/
    java/com/mimi/livesubtitle/
      GeminiResponseParserTest.kt  # Unit tests for response parser
```

## How to Build APK

### Option 1: Android Studio (Recommended)

1. Clone this repository
   ```bash
   git clone https://github.com/3rQs/Sub7-Live.git
   cd Sub7-Live
   git checkout feat/sub7-live-roadmap
   ```
2. Open in **Android Studio**
3. Wait for Gradle sync to finish
4. Open the app, go to **ตั้งค่า** (Settings) and enter your Google Gemini API key
5. Connect an Android device (API 29 / Android 10 or higher)
6. Click **Run** or **Build > Build Bundle(s) / APK(s) > Build APK(s)**

### Option 2: Command Line

```bash
cd Sub7-Live
chmod +x gradlew
./gradlew assembleDebug
```

The APK will be at `app/build/outputs/apk/debug/app-debug.apk`.

### Run Unit Tests

```bash
./gradlew test
```

## Permissions Required

| Permission | Purpose |
|------------|---------|
| `INTERNET` | Call Gemini API |
| `RECORD_AUDIO` | Capture system audio |
| `FOREGROUND_SERVICE` | Run capture service |
| `FOREGROUND_SERVICE_MEDIA_PROJECTION` | Media projection foreground service |
| `POST_NOTIFICATIONS` | Show foreground service notification |
| `SYSTEM_ALERT_WINDOW` | Display overlay subtitles above other apps |

No `WRITE_EXTERNAL_STORAGE` required — logs are stored in app-private external files dir.

## Usage

1. Install and open the app
2. Tap **ตั้งค่า** (Settings) and enter your Gemini API key, then tap **บันทึก**
3. Tap **เริ่มจับเสียงระบบ** (Start System Capture)
4. Grant MediaProjection when prompted by the system
5. (Optional) Enable overlay from system settings to show subtitles above other apps
6. Play any video or audio in another app
7. Subtitles appear in real time and are saved to app-private storage

## CI/CD

GitHub Actions builds the debug APK and runs unit tests on every push to `main` and `feat/sub7-live-roadmap`, and on pull requests.

## License

MIT License
