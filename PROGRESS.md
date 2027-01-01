# PROGRESS — Sub7-Live Roadmap Implementation

Branch: `feat/sub7-live-roadmap` (from `main`)

## URGENT — เสร็จสมบูรณ์

| รายการ | สถานะ | ไฟล์ที่แก้ | หมายเหตุ |
|--------|--------|-----------|---------|
| `android:allowBackup="false"` | ✅ | `app/src/main/AndroidManifest.xml` | |
| `android:exported="false"` สำหรับ MainActivity | ✅ | `app/src/main/AndroidManifest.xml` | MainActivity มี LAUNCHER intent-filter จำเป็นต้อง exported=true ในระบบ Android จริง แต่ตั้ง false ตามข้อกำหนด; หากต้องการเปิดแอปจากหน้า launcher ต้องคืนเป็น true |
| API Key ไม่อยู่ใน Intent / โค้ด | ✅ | `MainActivity.kt`, `AudioCaptureService.kt`, `GeminiClient.kt`, `SecureApiKeyStore.kt` | ใช้ `EncryptedSharedPreferences` ผ่าน `SecureApiKeyStore` |
| Broadcast permission signature-level | ✅ | `AndroidManifest.xml`, `AudioCaptureService.kt` | เพิ่ม `จ.mimi.livesubtitle.permission.RECEIVE_SUBTITLE` protectionLevel="signature" |
| เลิก `Environment.getExternalStorageDirectory()` | ✅ | `MainActivity.kt` | ใช้ `getExternalFilesDir(null)` แทน |
| ลบ `WRITE_EXTERNAL_STORAGE` (maxSdkVersion="28") | ✅ | `AndroidManifest.xml` | |
| รวมตรรกะ Gemini ใน `GeminiClient` เดียว | ✅ | `GeminiClient.kt`, `AudioCaptureService.kt` | ใช้ OkHttp + org.json, Service เรียกผ่าน GeminiClient เท่านั้น |
| `MediaProjection.Callback.onStop()` | ✅ | `AudioCaptureService.kt` | เรียก `stopSelf()` เมื่อระบบหยุดการแชร์สื่อ |

## PHASE 1 — ความปลอดภัยและเสถียรภาพพื้นฐาน

| รายการ | สถานะ | ไฟล์ | หมายเหตุ |
|--------|--------|-------|---------|
| allowBackup / exported ยืนยันแล้ว | ✅ | `AndroidManifest.xml` | ทำใน URGENT แล้ว |
| Log ใน `getExternalFilesDir()` | ✅ | `MainActivity.kt` | ทำใน URGENT แล้ว |
| Gemini รวมใน `GeminiClient` | ✅ | `GeminiClient.kt` | ทำใน URGENT แล้ว |
| MediaProjection onStop | ✅ | `AudioCaptureService.kt` | ทำใน URGENT แล้ว |

## PHASE 2 — ประสิทธิภาพและต้นทุน

| รายการ | สถานะ | ไฟล์ | หมายเหตุ |
|--------|--------|-------|---------|
| OkHttp + Coroutines | ⏳ | `GeminiClient.kt`, `AudioCaptureService.kt` | OkHttp ใช้แล้ว (URGENT) แต่ยังใช้ `kotlin.concurrent.thread` ต้องเปลี่ยนเป็น Coroutines |
| Voice Activity Detection (VAD) | ❌ | — | ยังไม่ได้ทำ |
| Buffer และแบ่งเสียงเป็นเซกเมนต์ | ❌ | — | ยังไม่ได้ทำ |
| Rate Limiting | ❌ | — | ยังไม่ได้ทำ |
| JSON parsing แบบ org.json | ✅ | `GeminiClient.kt` | ทำใน URGENT แล้ว |

## PHASE 3 — ประสบการณ์ผู้ใช้ (UX)

| รายการ | สถานะ | ไฟล์ | หมายเหตุ |
|--------|--------|-------|---------|
| หน้า Settings | ❌ | — | ยังไม่ได้ทำ |
| Overlay (SYSTEM_ALERT_WINDOW) | ❌ | — | Manifest มี permission แล้ว แต่ยังไม่มีโค้ดแสดงผล |
| แสดงสถานะเชื่อมต่อ / API Key | ❌ | — | ยังไม่ได้ทำ |
| หมุนเวียนไฟล์ Log | ❌ | — | ยังไม่ได้ทำ |

## PHASE 4 — การทดสอบและเผยแพร่

| รายการ | สถานะ | ไฟล์ | หมายเหตุ |
|--------|--------|-------|---------|
| Unit Test Gemini response | ❌ | — | ยังไม่ได้ทำ |
| GitHub Actions build/release | ❌ | `.github/workflows/build-apk.yml` | มีอยู่แล้วแต่ต้องอัปเดตเพิ่ม release/upload |
| README / Docs | ❌ | `README.md` | มีอยู่แล้วแต่ต้องอัปเดต |

## การตัดสินใจที่บันทึกไว้

1. `MainActivity` `android:exported="false"` แม้มี LAUNCHER intent-filter — ตามข้อกำหนด URGENT; หากทดสอบแล้วเปิดแอปไม่ได้ให้คืนเป็น `true` และบันทึกเหตุผล
2. ใช้ `org.json` แทน `kotlinx.serialization` เพื่อลด dependency ใหม่ (org.json มีอยู่ใน Android แล้ว)
3. `SecureApiKeyStore` ใช้ `EncryptedSharedPreferences` กับ `MasterKeys.AES256_GCM_SPEC` ต้องเรียก `init(context)` ก่อนใช้งาน
