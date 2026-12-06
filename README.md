# Nghe Đọc

App Android đọc truyện, sách và bài viết tiếng Việt offline. Máy chạy được hai kiểu giọng: Piper VITS qua Sherpa-ONNX (`1.13.8` có `espeak-ng`) và Android System TTS có sẵn trên điện thoại.

Mặc định app gợi ý tải gói giọng CakeByVPBank v4 (`cake_v4`, 5 giọng Bắc/Nam, `22.05 kHz`). Ngoài ra còn 3 gói nhẹ hơn là VAIS1000 (`vais1000`, `22.05 kHz`), 25Hours (`25hours`, `16 kHz`) và VIVOS (`vivos`, 10 giọng, `16 kHz`).

## Cài nhanh

Tải file APK trong mục [Releases](https://github.com/chim2le44/nghe-doc-tts/releases) (bản `arm64-v8a`, Android 8.0 trở lên). App không nhúng sẵn file giọng nói để giữ APK gọn; cài xong bạn vào Cài đặt, chọn mục tải gói giọng Piper rồi tải giọng muốn nghe về máy.

## App làm được gì

- Đọc văn bản dán trực tiếp, lấy bài viết từ link web (giới hạn tối đa 5 MB), mở file `TXT`, `EPUB`, `PDF`, hoặc bôi đen chữ ở app khác rồi chọn Share / "Đọc ngay" (`PROCESS_TEXT`).
- Chạy nền qua Media3 (`TtsPlaybackService`), điều khiển được từ thông báo và màn hình khóa, tự dừng khi rút tai nghe hoặc có cuộc gọi, giữ `AudioTrack` keep-alive và `PARTIAL_WAKE_LOCK` để không bị khựng khi tắt màn hình.
- Chuẩn hóa tiếng Việt trước khi đưa vào Piper (`VietnameseTextNormalizer`): đọc số La Mã theo ngữ cảnh như Chương IV hay Thế kỷ XIX, ngày tháng, giờ, tiền tệ, đơn vị, khoảng số và vài từ viết tắt thông dụng.
- Tải trước câu tiếp theo trong lúc đang đọc, tự tách câu dài và hội thoại nhiều câu trong ngoặc kép, chỉnh được độ nghỉ dấu phẩy, giữa câu và xuống đoạn (`PauseDurations`).
- Có hàng đợi đọc, từ điển thay thế từ hoặc Regex (nhập/xuất JSON) và mục nhật ký chẩn đoán trong Cài đặt để xem log nạp model, tổng hợp hay lỗi và xuất ra file `.txt`.

## Tự build từ mã nguồn

Cần JDK 17 (`JAVA_HOME`) và Android SDK (`compileSdk = 35`, `minSdk = 26`, `targetSdk = 35`, build `arm64-v8a`, không cần NDK hay CMake).

File `app/libs/sherpa-onnx-static-link-onnxruntime-1.13.8.aar` không đưa lên git. Chạy script tải trước khi build (giữ đúng bản `1.13.8`, vì từ `2.0.x` Sherpa-ONNX đã bỏ `espeak-ng`):

```powershell
.\scripts\fetch-sherpa-aar.ps1
.\gradlew.bat testDebugUnitTest assembleDebug --console=plain
```

Nếu muốn build bản release có ký, tạo file `keystore.properties` (đã nằm trong `.gitignore`) với `storeFile`, `storePassword`, `keyAlias`, `keyPassword`, rồi chạy `.\gradlew.bat assembleRelease --console=plain`.
