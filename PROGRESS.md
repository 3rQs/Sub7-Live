
## การแก้ไขเพิ่มเติม (CI Workflow Fix)

| รายการ | สถานะ | ไฟล์ |
|--------|--------|-------|
| เปลี่ยน `gradle/actions/build@v3` → `gradle/actions/setup-build@v3` + `./gradlew test` + `./gradlew assembleDebug` | ✅ | `.github/workflows/build-apk.yml` |
| Commit `110e5cb6b7d4b8e1b35337e7d29930b270a22086` | ✅ | — |

**สาเหตุ:** `gradle/actions/build@v3` ไม่มีอยู่จริงใน repository `gradle/actions` ทำให้ GitHub Actions ล้มเหลวด้วย error `Can't find 'action.yml', 'action.yaml' or 'Dockerfile' for action 'gradle/actions/build@v3'`

**วิธีแก้:** ใช้ `gradle/actions/setup-build@v3` เพื่อตั้งค่า Gradle Wrapper และ caching แล้วค่อยรัน `./gradlew test` และ `./gradlew assembleDebug` เป็นขั้นตอนแยกต่างหาก

**ผล:** Workflow ถูก trigger อัตโนมัติเมื่อ push ไปยัง `feat/sub7-live-roadmap` และเมื่อมี PR เข้า `main` แล้ว
