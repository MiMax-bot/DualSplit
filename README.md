# DualSplit (Android 10+ / API 29+)

Ứng dụng Android mã nguồn mở chạy **1 APK duy nhất**:
- Mở lên tự động **xoay ngang màn hình** (`sensorLandscape`).
- Chia đôi màn hình thành **2 cột độc lập có thể kéo đổi tỉ lệ** (25% – 75%, chạm đúp thanh chia để về `50% | 50%`).
- **Cả cột trái và cột phải đều là bộ chọn & chạy ứng dụng giống nhau:**
  - Danh sách & ô tìm kiếm mọi ứng dụng đã cài trên máy (có ghim app yêu thích & app gần đây dùng chung).
  - **Chế độ khuyến nghị (có Shizuku — không cần root):** Mỗi cột tự tạo một **`DirectShizukuVirtualDisplay` độc lập** (`DualSplitLeft` / `DualSplitRight`) qua `ShizukuBinderWrapper` + `Shizuku.newProcess` (không spawn tiến trình `UserService` con nên chạy mượt trên Tecno/HiOS/MIUI), hỗ trợ truyền cảm ứng, phím Back/Home, chỉnh DPI riêng từng cột (`70%–120%`), phóng rộng từng cột toàn màn hình, và ẩn thanh công cụ.
  - **Chế độ dự phòng (không dùng Shizuku):** Mở app bằng **Split-Screen gốc của Android** (qua dịch vụ Trợ năng tùy chọn), **Freeform** (cửa sổ nổi theo đúng nửa trái/phải), hoặc toàn màn hình.

## Cách cài & dùng
1. Cài đè file `app-debug.apk` (giữ nguyên package `com.geminisplit.app` nên không mất quyền Shizuku).
2. Bật **Shizuku** (`moe.shizuku.privileged.api`) → quay lại **DualSplit** → bấm **Cấp quyền**.
3. Chạm bất kỳ ứng dụng nào ở cột trái và một ứng dụng bất kỳ khác ở cột phải để chạy song song.

## Tự build lại APK
```powershell
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
gradle assembleDebug
```
File APK đầu ra nằm tại `app/build/outputs/apk/debug/app-debug.apk`.
