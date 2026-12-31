# Sub7-Live

Android live subtitle app using **MediaProjection + AudioPlaybackCapture** (Android 10 / API 29+) with **Google Gemini** real-time speech-to-text and translation.

## Features

- Capture system audio from other apps/videos via `AudioPlaybackCaptureConfiguration`
- Send PCM audio to Google Gemini for speech recognition and Thai translation
- Display real-time subtitles on screen
- Save subtitle log to `/sdcard/Mimi/subtitle_yyyyMMdd_HHmmss.txt`

## Project Structure

```
app/
  src/main/
    AndroidManifest.xml
    java/com/mimi/livesubtitle/
      MainActivity.kt
      AudioCaptureService.kt
      GeminiClient.kt
    res/
      layout/activity_main.xml
      values/strings.xml
      values/colors.xml
      values/themes.xml
```

## How to Build APK

### Option 1: Android Studio (Recommended)

1. Clone this repository
   ```bash
   git clone https://github.com/3rQs/Sub7-Live.git
   cd Sub7-Live
   ```
2. Open in **Android Studio**
3. Wait for Gradle sync to finish
4. Replace `[GEMINI_API_KEY]` in `AudioCaptureService.kt` with your real Google Gemini API key
5. Connect an Android device (API 29 / Android 10 or higher)
6. Click **Run** or **Build > Build Bundle(s) / APK(s) > Build APK(s)**

### Option 2: Command Line

```bash
cd Sub7-Live
chmod +x gradlew
./gradlew assembleDebug
```

The APK will be at `app/build/outputs/apk/debug/app-debug.apk`.

## Permissions Required

- `RECORD_AUDIO` — capture system audio
- `FOREGROUND_SERVICE_MEDIA_PROJECTION` — run capture service
- `MediaProjection` — system will prompt to start screen/audio capture
- Storage access — save subtitle files to `/sdcard/Mimi/`

## Usage

1. Install and open the app
2. Tap **เริ่มจับเสียงระบบ** (Start System Capture)
3. Grant MediaProjection when prompted
4. Play any video or audio in another app
5. Subtitles appear in real time and are saved to `/sdcard/Mimi/`
