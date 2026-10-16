# FCO Auto Upgrader (FC Online Mobile)

Ứng dụng Android hỗ trợ tự động nâng cấp thẻ cầu thủ (đập thẻ) an toàn và tối ưu cho tựa game **FC Online Mobile (VN)**.

---

## 🌟 Tính Năng Nổi Bật

1. **Nhận Diện Cấp Thẻ & OVR Thông Minh (Smart OCR & Vision)**:
   - Tự động nhận diện cấp thẻ hiện tại (+1 đến +10) qua Template Matching và MLKit OCR với độ chính xác cao (>95%).
   - Tự động đọc base OVR của thẻ cầu thủ để tính toán dải OVR phôi tối ưu.

2. **Quản Lý Kho Phôi An Toàn (Fodder Safety Scanner)**:
   - Tự động sắp xếp kho theo OVR ▲ (tăng dần).
   - Chọn phôi trong dải OVR cho phép và giá BP $\le$ trần cấu hình.
   - Bảo vệ tuyệt đối thẻ quý, thẻ đang trong đội hình và thẻ ngoài dải an toàn.
   - Đảm bảo lấp đầy 5 vạch xanh (100% tỷ lệ) trước khi thực hiện nâng cấp.

3. **Tự Động Mua Phôi Trên Thị Trường Chuyển Nhượng (Auto Bulk Buy)**:
   - Khi kho phôi hết hoặc không đủ, tự động chuyển sang tab "Mua số lượng lớn".
   - Tự động nhập dải OVR, ngân sách tối đa và số lượng phôi cần mua.
   - Tự động thử lại hoặc nâng trần OVR khi thị trường khan hiếm phôi giá rẻ.
   - Tự động đóng popup kết quả chiêu mộ và quay lại kho để lắp phôi.

4. **Tự Động Phục Hồi Khi Nâng Cấp Thất Bại (Failure Recovery Loop)**:
   - Khi nâng cấp xịt (thẻ tụt cấp), bot tự động thoát màn hình kết quả, nhận diện lại cấp thẻ mới, tính lại dải phôi, mua bổ sung và tiếp tục nâng cấp cho đến khi đạt cấp mục tiêu (`targetLevel`).

5. **Giao Diện Điều Khiển Nổi (Floating Control Overlay)**:
   - Widget nổi trực quan trên màn hình game, cho phép Bắt đầu, Tạm dừng, Xem trạng thái thời gian thực và cấu hình trực tiếp.

---

## 📚 Tài Liệu Kỹ Thuật & Bài Học Kinh Nghiệm

Chi tiết về kiến trúc, cơ chế xử lý OCR, tọa độ UI và các bài học kinh nghiệm thực chiến khi triển khai trên thiết bị thật:
👉 Xem chi tiết tại: [**docs/LESSONS_LEARNED.md**](docs/LESSONS_LEARNED.md)

---

## 🛠️ Yêu Cầu Kỹ Thuật

* Android 8.0+ (API level 26+).
* Đã cấp quyền **Accessibility Service** (Dịch vụ hỗ trợ tiếp cận) và quyền **MediaProjection** (Ghi màn hình).
* Độ phân giải màn hình tối ưu: Full HD+ đến Quad HD+ (đã tinh chỉnh và kiểm thử trực tiếp trên Samsung Galaxy S25+ 1440x3120).

---

## 🚀 Hướng Dẫn Cài Đặt & Chạy

```bash
# Build APK Debug
./gradlew assembleDebug

# Cài đặt trực tiếp lên thiết bị Android qua ADB
adb install -r app/build/outputs/apk/debug/app-debug.apk

# Khởi chạy auto qua lệnh broadcast (hoặc bấm nút Bắt đầu trên Overlay)
adb shell am broadcast -a com.fco.autoupgrader.ACTION_CMD --es cmd start
```
