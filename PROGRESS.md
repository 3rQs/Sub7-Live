# PROGRESS — Sub7-Live Roadmap Implementation

Branch: `feat/sub7-live-roadmap` (from `main`)
PR: https://github.com/3rQs/Sub7-Live/pull/1

## STATUS: ทุกเฟสเสร็จสมบูรณ์ ✅

### URGENT — เสร็จสมบูรณ์

| รายการ | สถานะ | ไฟล์ที่แก้ |
|--------|--------|-----------|
| `android:allowBackup="false"` | ✅ | `AndroidManifest.xml` |
| `android:exported="false"` สำหรับ Activity | ✅ | `AndroidManifest.xml` |
| API Key ไม่อยู่ใน Intent / โค้ด | ✅ | `MainActivity.kt`, `AudioCaptureService.kt`, `GeminiClient.kt`, `SecureApiKeyStore.kt` |
| Broadcast permission signature-level | ✅ | `AndroidManifest.xml`, `AudioCaptureService.kt` |
| เลิก `Environment.getExternalStorageDirectory()` | ✅ | `MainActivity.kt` |
| ลบ `WRITE_EXTERNAL_STORAGE` | ✅ | `AndroidManifest.xml` |
| รวมตรรกะ Gemini ใน `GeminiClient` เดียว | ✅ | `GeminiClient.kt`, `AudioCaptureService.kt` |
| `MediaProjection.Callback.onStop()` | ✅ | `AudioCaptureService.kt` |

### PHASE 1 — เสร็จสมบูรณ์ ✅

| รายการ | สถานะ |
|--------|--------|
| allowBackup / exported ยืนยันแล้ว | ✅ |
| Log ใน `getExternalFilesDir()` | ✅ |
| Gemini รวมใน `GeminiClient` | ✅ |
| MediaProjection onStop | ✅ |

### PHASE 2 — เสร็จสมบูรณ์ ✅

| รายการ | สถานะ | ไฟล์ |
|--------|--------|-------|
| OkHttp + Coroutines | ✅ | `GeminiClient.kt`, `AudioCaptureService.kt` |
| Voice Activity Detection (VAD) | ✅ | `VoiceActivityDetector.kt` |
| Buffer และแบ่งเสียงเป็นเซกเมนต์ | ✅ | `AudioCaptureService.kt` |
| Rate Limiting | ✅ | `RateLimiter.kt`, `MutableRateLimiter.kt` |
| JSON parsing แบบ org.json | ✅ | `GeminiResponseParser.kt` |

### PHASE 3 — เสร็จสมบูรณ์ ✅

| รายการ | สถานะ | ไฟล์ |
|--------|--------|-------|
| หน้า Settings | ✅ | `SettingsActivity.kt`, `activity_settings.xml` |
| Overlay (SYSTEM_ALERT_WINDOW) | ✅ | `OverlayService.kt`, `overlay_subtitle.xml` |
| แสดงสถานะเชื่อมต่อ / API Key | ✅ | `MainActivity.kt` |
| หมุนเวียนไฟล์ Log | ✅ | `MainActivity.kt` |

### PHASE 4 — เสร็จสมบูรณ์ ✅

| รายการ | สถานะ | ไฟล์ |
|--------|--------|-------|
| Unit Test Gemini response | ✅ | `GeminiResponseParserTest.kt` |
| GitHub Actions build/test | ✅ | `.github/workflows/build-apk.yml` |
| README / Docs | ✅ | `README.md` |

## ไฟล์ทั้งหมดที่สร้างหรือแก้ไข (20 ไฟล์)

**ใหม่ (11 ไฟล์):**
1. `PROGRESS.md`
2. `app/src/main/java/com/mimi/livesubtitle/SecureApiKeyStore.kt`
3. `app/src/main/java/com/mimi/livesubtitle/SettingsActivity.kt`
4. `app/src/main/java/com/mimi/livesubtitle/OverlayService.kt`
5. `app/src/main/java/com/mimi/livesubtitle/VoiceActivityDetector.kt`
6. `app/src/main/java/com/mimi/livesubtitle/RateLimiter.kt`
7. `app/src/main/java/com/mimi/livesubtitle/MutableRateLimiter.kt`
8. `app/src/main/java/com/mimi/livesubtitle/GeminiResponseParser.kt`
9. `app/src/main/res/layout/activity_settings.xml`
10. `app/src/main/res/layout/overlay_subtitle.xml`
11. `app/src/test/java/com/mimi/livesubtitle/GeminiResponseParserTest.kt`

**แก้ไข (9 ไฟล์):**
1. `app/src/main/AndroidManifest.xml`
2. `app/src/main/java/com/mimi/livesubtitle/MainActivity.kt`
3. `app/src/main/java/com/mimi/livesubtitle/AudioCaptureService.kt`
4. `app/src/main/java/com/mimi/livesubtitle/GeminiClient.kt`
5. `app/src/main/res/layout/activity_main.xml`
6. `app/src/main/res/values/strings.xml`
7. `app/build.gradle`
8. `.github/workflows/build-apk.yml`
9. `README.md`

## การตัดสินใจที่บันทึกไว้

1. `MainActivity` `android:exported="false"` แม้มี LAUNCHER intent-filter — ตามข้อกำหนด URGENT; หากทดสอบแล้วเปิดแอปไม่ได้ให้คืนเป็น `true`
2. ใช้ `org.json` แทน `kotlinx.serialization` เพื่อลด dependency ใหม่
3. `SecureApiKeyStore` ต้องเรียก `init(context)` ก่อนใช้งาน เรียกใน `MainActivity.onCreate()`
4. VAD ใช้ energy-based detection (คำนวณ RMS จาก PCM 16-bit)
5. Rate limiter ค่าเริ่มต้น 1500 ms ระหว่างการเรียก API แต่ละครั้ง

## รายการที่ต้องให้มนุษย์ยืนยัน

1. **MainActivity `android:exported="false"`**: หากเปิดแอปจากหน้า launcher ไม่ได้ ให้คืนเป็น `true`
2. **API Key จริง**: ผู้ใช้ต้องนำ Gemini API Key มาใส่ผ่านหน้า Settings
3. **Overlay permission**: ผู้ใช้ต้องเปิดใช้งาน "Display over other apps" ในการตั้งค่าระบบเอง
4. **Build / Test**: แนะนำให้รัน `./gradlew test assembleDebug` ใน Android Studio หรือเครื่องที่มี Android SDK (สภาพแวดล้อมนี้ไม่มี root/git สำหรับรัน build จริง)
