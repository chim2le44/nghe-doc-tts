# Nghe Đọc (Offline Vietnamese Android TTS Reader)

Ứng dụng đọc văn bản và sách offline trên Android hỗ trợ hai bộ tổng hợp giọng nói:
- **Android System TTS** (dùng engine hệ thống)
- **VieNeu-TTS-v3-Nano** (chạy hoàn toàn ngoại tuyến qua ONNX Runtime + native `sea-g2p`)

## Tính năng chính
- **Nhập nội dung đa nguồn:** Dán văn bản trực tiếp, trích xuất bài viết từ URL, đọc tệp `TXT`, `EPUB`, `PDF`, cùng Android `Share` và `PROCESS_TEXT` ("Đọc ngay").
- **Trình phát nền Media3 (`TtsPlaybackService`):** Điều khiển từ thông báo/màn hình khóa, xử lý AudioFocus & ngắt tai nghe, giữ `PARTIAL_WAKE_LOCK` ổn định khi tắt màn hình.
- **Pipeline tổng hợp song song & nhịp tự nhiên:** Prefetch câu tiếp theo song song trong lúc `AudioTrack` đang phát, pipeline nhiều chunk, chuẩn hóa khoảng nghỉ giữa câu và đoạn văn theo tốc độ đọc.
- **Quản lý hàng đợi & Từ điển phát âm:** Hỗ trợ quy tắc thay thế từ/Regex, thử nghiệm trực tiếp, nhập/xuất JSON.
- **Nhật ký chẩn đoán trong ứng dụng:** Theo dõi thời gian nạp model, thời gian tổng hợp, prefetch hit/miss, bộ nhớ và lỗi ngay trong mục Cài đặt (lọc, sao chép, xuất `.txt`).

## Yêu cầu build & kiểm thử
- **JDK:** 17 (`JAVA_HOME`)
- **Android SDK:** `compileSdk = 35`, `minSdk = 26`, `targetSdk = 35`
- **NDK / CMake:** NDK `28.2.13676358`, CMake `3.31.5` (`arm64-v8a`)

```powershell
# Chạy unit tests và đóng gói APK debug
.\gradlew.bat testDebugUnitTest assembleDebug
```

### (Tùy chọn) Build lại thư viện native `sea-g2p`
Thư viện `libsea_g2p_rs.so` (`arm64-v8a`) và header `sea_g2p.h` đã được đóng gói sẵn trong repo. Nếu cần build lại từ mã nguồn Rust:
```powershell
# Yêu cầu đã cài Rust target aarch64-linux-android và set ANDROID_HOME
.\scripts\build-sea-g2p-android.ps1
```

## Tải mô hình VieNeu-TTS-v3-Nano
Ứng dụng không đóng gói sẵn trọng số mô hình trong repo/APK. Khi sử dụng lần đầu, vào **Cài đặt → Tải mô hình** để tải các tệp ONNX và cấu hình cần thiết về bộ nhớ nội bộ ứng dụng.
