# Nghe Đọc (Offline Vietnamese Android TTS Reader)

Ứng dụng đọc văn bản và sách offline trên Android hỗ trợ hai bộ tổng hợp giọng nói:
- **Piper VITS (Sherpa-ONNX `1.13.8`)**: Chạy hoàn toàn ngoại tuyến với `espeak-ng`, hỗ trợ các gói giọng tiếng Việt:
  - **CakeByVPBank v4** (`cake_v4`, mặc định — 5 giọng Bắc/Nam, `22.05 kHz`)
  - **VAIS1000** (`vais1000`, `22.05 kHz`), **25Hours** (`25hours`, `16 kHz`), **VIVOS** (`vivos`, 10 giọng, `16 kHz`)
- **Android System TTS**: Dùng engine hệ thống của thiết bị.

## Tính năng chính
- **Nhập nội dung đa nguồn:** Dán văn bản trực tiếp, trích xuất bài viết từ URL (giới hạn dung lượng an toàn), đọc tệp `TXT`, `EPUB`, `PDF`, cùng Android `Share` và `PROCESS_TEXT` ("Đọc ngay").
- **Trình phát nền Media3 (`TtsPlaybackService`):** Điều khiển từ thông báo/màn hình khóa, xử lý AudioFocus & ngắt tai nghe, `AudioTrack` silence keep-alive và giữ `PARTIAL_WAKE_LOCK` ổn định khi tắt màn hình.
- **Chuẩn hóa tiếng Việt & nhịp đọc tự nhiên:** `VietnameseTextNormalizer` (số La Mã theo ngữ cảnh, ngày tháng, giờ, tiền tệ, đơn vị, số đếm, viết tắt) cho Piper VITS, prefetch câu tiếp theo song song, tách mệnh đề & hội thoại dài, tùy chỉnh nhịp nghỉ 3 mức (`PauseDurations`: dấu câu, giữa câu, xuống đoạn).
- **Quản lý hàng đợi & Từ điển phát âm:** Hỗ trợ quy tắc thay thế từ/Regex, thử nghiệm trực tiếp, nhập/xuất JSON.
- **Nhật ký chẩn đoán trong ứng dụng:** Theo dõi nạp model, tổng hợp, wake-lock và lỗi ngay trong mục Cài đặt (lọc, sao chép, xuất `.txt`).

## Yêu cầu build & kiểm thử
- **JDK:** 17 (`JAVA_HOME`)
- **Android SDK:** `compileSdk = 35`, `minSdk = 26`, `targetSdk = 35` (`arm64-v8a`, không cần NDK/CMake)
- **Thư viện native:** `app/libs/sherpa-onnx-static-link-onnxruntime-1.13.8.aar` (được `.gitignore`; tải bằng `scripts/fetch-sherpa-aar.ps1` — phải dùng bản `1.13.8` vì từ `2.0.x` đã bỏ `espeak-ng`).

```powershell
# Tải sherpa-onnx AAR (chỉ cần chạy lần đầu)
.\scripts\fetch-sherpa-aar.ps1

# Chạy unit tests và đóng gói APK debug
.\gradlew.bat testDebugUnitTest assembleDebug --console=plain
```

## Tải gói giọng Piper VITS
Ứng dụng không đóng gói sẵn trọng số mô hình trong repo/APK. Khi sử dụng lần đầu, vào **Cài đặt → Tải gói giọng Piper** để tải gói giọng về bộ nhớ nội bộ ứng dụng.
