# TỔNG HỢP BÀI HỌC KINH NGHIỆM & KIẾN TRÚC FCO AUTO UPGRADER

Tài liệu này đúc kết toàn bộ các bài học kinh nghiệm thực chiến trong quá trình phát triển, tối ưu hóa thị giác máy tính (OCR / Template Matching), định vị giao diện và điều khiển tự động hóa cho ứng dụng **FCO Auto Upgrader** (Auto đập thẻ FC Online Mobile) trên Android thực tế (Samsung Galaxy S25+).

---

## 1. Kiến Trúc Luồng Đập Thẻ Khép Kín (Closed-Loop Automation)

Hệ thống hoạt động theo mô hình vòng lặp tự phục hồi khép kín (Autonomous Self-Healing Loop):

```mermaid
flowchart TD
    Start([Bắt đầu Auto]) --> DetectMain[Nhận diện thẻ chính: Level & OVR]
    DetectMain --> CheckTarget{Đã đạt target level?}
    CheckTarget -- Đã đạt --> StopDone([Dừng & Thông báo hoàn thành])
    CheckTarget -- Chưa đạt --> CheckGauge{Kiểm tra thanh phôi hiện tại}
    
    CheckGauge -- Đầy 5 vạch xanh --> PreVerify[Xác minh an toàn trước khi bấm]
    CheckGauge -- Chưa đủ phôi --> OpenInventory[Mở Bottom Sheet kho phôi]
    
    OpenInventory --> ScanStock[Sắp xếp OVR ▲ & Quét kho phôi an toàn]
    ScanStock --> FillFromStock[Chọn phôi hợp lệ trong dải OVR & trần BP]
    
    FillFromStock --> StockEnough{Đã đủ 5 vạch / hết ô?}
    StockEnough -- Đủ phôi --> CloseSheet[Thu gọn Bottom Sheet]
    CloseSheet --> PreVerify
    
    StockEnough -- Thiếu phôi --> SwitchMarket[Chuyển sang tab Mua số lượng lớn]
    SwitchMarket --> SetupBuy[Nhập OVR, Trần giá BP, Số lượng cần]
    SetupBuy --> ConfirmBuy[Bấm Mua & Xác nhận thanh toán]
    
    ConfirmBuy --> WaitBuyResult{Chờ kết quả mua}
    WaitBuyResult -- Hết hàng 3 lần --> BumpOvr[Tự nâng OVR / Trần OVR lên 1]
    BumpOvr --> ScanStock
    WaitBuyResult -- Mua thành công --> DismissBuyModal[Bấm Xác nhận đóng modal chiêu mộ]
    DismissBuyModal --> ReturnStock[Quay lại tab Kho phôi & Lắp phôi mới mua]
    ReturnStock --> CloseSheet
    
    PreVerify --> ExecuteTap[Bấm NÂNG CẤP]
    ExecuteTap --> WatchOutcome{Theo dõi kết quả đập thẻ}
    
    WatchOutcome -- Thành công (+1) --> HandleSuccess[Chạm thoát màn kết quả -> Tiếp tục lên cấp mới]
    HandleSuccess --> DetectMain
    
    WatchOutcome -- Thất bại (Tụt cấp) --> HandleFailure[Chạm thoát màn thất bại -> Đọc cấp thẻ tụt]
    HandleFailure --> DetectMain
```

---

## 2. Bài Học Về OCR, Phân Loại Màn Hình & Tránh Xung Đột Từ Khóa

### 2.1. Hiện tượng che khuất bởi Cửa sổ nổi (Floating Window Occlusion)
* **Vấn đề**: Cửa sổ nổi của ứng dụng (`FloatingControlOverlay`) hiển thị cố định ở nửa trên màn hình để người dùng theo dõi và điều khiển. Khi game bật dialog *"KẾT QUẢ MUA SỐ LƯỢNG LỚN"*, mép trên của cửa sổ nổi che mất cụm từ `"KẾT QUẢ MUA"`, OCR chỉ còn nhận diện được cụm `"SỐ LƯỢNG LỚN"`.
* **Hậu quả**: Không nhận ra đây là màn hình `BUY_RESULT`.
* **Bài học**:
  - Không bao giờ dựa duy nhất vào tiêu đề (header) của dialog khi phân loại màn hình.
  - Cần kết hợp nhận diện các cụm từ nội dung ở vùng trung tâm và vùng dưới của popup:
    - `"chieu mo thanh cong"` / `"da chieu mo thanh cong tong cong"`
    - `"tong so tien chieu mo"`
    - `"chieumo"` (từ khóa đặc thù của chợ cầu thủ, không xuất hiện ở màn hình đập thẻ).

### 2.2. Xung đột ngữ nghĩa OCR (Semantic Collisions)
* **Vấn đề**: Nội dung thông báo mua thành công có câu *"Đã chiêu mộ **thành công** tổng cộng 5 cầu thủ"*. Logic kiểm tra màn hình đập thẻ thành công (`SUCCESS`) kiểm tra `"thanhcong" in compact`. Do đó, màn hình mua phôi bị phân loại nhầm thành màn hình đập thẻ thành công!
* **Hậu quả**: Vòng lặp mua phôi chờ `BUY_RESULT` bị bỏ qua (vòng `for poll` bị `continue`), dẫn tới timeout và dừng auto.
* **Bài học**:
  - Khi phân loại màn hình kết quả, các trạng thái riêng biệt phải loại trừ lẫn nhau bằng negation:
    - Màn hình `SUCCESS`: Phải có điều kiện `&& "chieumo" !in compact && "chieu mo" !in text`.
    - Màn hình `FAILURE`: Phải có điều kiện `&& "chieumo" !in compact`.
  - Luôn kiểm tra các màn hình modal/dialog chuyên biệt (`BUY_RESULT`, `BUY_CONFIRM`, `BUY_UNAVAILABLE`, `UPGRADE_CONFIRM`) **trước** các màn hình toàn cảnh (`SUCCESS`, `FAILURE`, `MAIN`).

### 2.3. Đọc OVR Thẻ Chính vs Bảng Thông Số Mục Tiêu
* **Vấn đề**:
  - Thẻ cầu thủ bên trái hiển thị cấp thẻ và base OVR hiện tại (ví dụ: Reus +2, OVR 107).
  - Bảng thông số chi tiết bên phải hiển thị chỉ số sau khi nâng (+1) (ví dụ: cấp 3, OVR 108).
* **Bài học**:
  - Luôn ưu tiên crop vùng OVR trên thẻ cầu thủ bên trái (`x: [0.080, 0.185]`, `y: [0.215, 0.258]`).
  - Nếu fallback sang đọc bảng bên phải, bắt buộc phải trừ đi 1 để ra đúng OVR hiện tại của thẻ, tránh tính toán dải OVR phôi bị lệch 1 bậc.

---

## 3. Bài Học Về Tọa Độ UI & Tương Tác Cảm Ứng (Accessibility Taps)

### 3.1. Sai lệch tọa độ theo tỉ lệ màn hình (Aspect Ratio & Coordinate Tuning)
* **Vấn đề**: Nút tam giác $\blacktriangledown$ dùng để thu gọn Bottom Sheet kho phôi từng được đặt ở `y = 0.364f * h`. Trên màn hình 1440x3120 (Samsung S25+), tọa độ này tương đương `y = 1135px`, nằm tụt xuống phía dưới thanh tiêu đề 75px, trúng vào khoảng trống của danh sách cầu thủ thay vì bấm vào nút tam giác tại `y = 1060px` (`0.340f * h`).
* **Hậu quả**: Bottom sheet không đóng được, bot bị kẹt ở trạng thái kho phôi.
* **Bài học**:
  - Đối với các nút nhỏ trên thanh công cụ game, luôn trích xuất ảnh crop tại pixel thực tế để kiểm tra tâm điểm nút (barycenter).
  - Tọa độ chuẩn xác cho nút thu gọn $\blacktriangledown$ trên FC Online Mobile:
    $$\text{PointF}(w \times 0.915f,\; h \times 0.350f)$$

### 3.2. Độ trễ hiệu ứng & Tính kiên trì của UI (Resilient Dismissal)
* **Vấn đề**: Sau khi bấm nút "Xác nhận" trên popup kết quả mua phôi, game cần gửi request lên server và chạy hiệu ứng mờ dần (fade out) mất khoảng 1.0s – 1.5s. Nếu bot chỉ `delay(900L)` rồi chụp màn hình 1 lần duy nhất, popup có thể vẫn còn hiển thị trên màn hình (`BUY_RESULT`), dẫn đến nhánh `else -> return false`.
* **Bài học**:
  - Không bao giờ giả định UI chuyển cảnh tức thì sau 1 lần delay ngắn.
  - Áp dụng kỹ thuật **Active Settling Loop**:
    ```kotlin
    var settledScreen: UpgradeScreen = UpgradeScreen.UNKNOWN
    for (closeWait in 1..4) {
        val after = takeScreenBitmapSafely() ?: continue
        settledScreen = fodderScanner.detectScreen(after)
        if (settledScreen == UpgradeScreen.OWNED_FODDER || settledScreen == UpgradeScreen.BULK_BUY) {
            break
        }
        if (settledScreen == UpgradeScreen.BUY_RESULT) {
            performHumanTap(PointF(0.500f * screenW, 0.886f * screenH)) // Tap lại nếu popup chưa đóng
        }
        delay(800L)
    }
    ```

### 3.3. Xác thực nút màu xanh lá (Color Sampling)
* **Vấn đề**: Nhầm lẫn giữa nút đang kích hoạt (sẵn sàng bấm) và nút bị vô hiệu hóa (disabled / xám).
* **Bài học**:
  - Màu xanh lá kích hoạt trong FC Online M có dải màu RGB rất đặc trưng:
    $$R < 65,\quad G > 170,\quad B \in [40, 155]$$
  - Quét mẫu theo dải ngang $\pm 48\text{px}$ quanh tâm nút để bỏ qua phần chữ màu trắng/đen in trên nút.

---

## 4. Bài Học Về Chiến Lược Quản Lý & Tự Động Mua Phôi

### 4.1. Nhận diện nhanh kho đã hết phôi (Fast Inventory Exhaustion Detection)
* **Vấn đề**: Nếu người dùng hết sạch phôi trong kho, bot từng phải cuộn xuống 5 lần rồi mới kết luận kho hết phôi, gây mất thời gian lãng phí (~15-20 giây mỗi lượt).
* **Bài học**:
  - Khi danh sách sắp xếp theo `OVR ▲` (tăng dần):
    - Nếu thẻ hiển thị nhỏ nhất $\le \text{minAllowedOvr}$ và thẻ hiển thị lớn nhất $\ge \text{maxAllowedOvr}$, nhưng không có bất kỳ thẻ nào an toàn (ví dụ: các thẻ đều đã bị khóa hoặc đang trong đội hình).
    - Có thể kết luận **kho đã hết phôi trong dải cho phép** ngay tại trang đầu tiên mà không cần cuộn!

### 4.2. Cơ chế Tự Động Nâng Trần OVR (Auto-Escalation Protocol)
* **Vấn đề**: Khi một OVR nào đó trên chợ bị cháy hàng (không có ai bán với giá $\le$ trần BP), nếu bot liên tục tìm kiếm ở OVR đó thì sẽ bị kẹt vĩnh viễn.
* **Giải pháp đã triển khai**:
  1. Thử mua tối đa 3 lần ở OVR hiện tại (bấm "Tìm kiếm lại").
  2. Nếu sau 3 lần vẫn thất bại: Tự động chuyển lên tìm mua $\text{OVR} + 1$.
  3. Nếu đã đạt mức trần OVR hiện tại: Tự động nâng mức trần OVR thêm 1 bậc (cho cả kho phôi và chợ).
  4. **Quan trọng**: Sau khi nâng trần OVR, bot phải quay lại **kiểm tra kho phôi trước** (vì có thể trong kho đã có sẵn phôi ở mức OVR mới này) trước khi phát lệnh mua mới trên chợ.

---

## 5. Bài Học Về Phục Hồi Thất Bại & Nâng Tiếp (Failure Recovery)

### 5.1. Xử lý khi đập thẻ thất bại (Card Level Drop)
* **Vấn đề**: Trong FC Online Mobile, khi đập xịt (đặc biệt từ +3 trở lên), thẻ sẽ bị tụt cấp (ví dụ +3 rớt về +2, +4 rớt về +2).
* **Bài học**:
  - Khi phát hiện `FAILURE`, bot chạm vào màn hình (`PointF(w * 0.5f, h * 0.9f)`) để thoát khỏi màn hình kết quả thất bại.
  - Khi quay lại màn hình chính:
    - Không được dùng lại biến cấp thẻ cũ.
    - Chụp lại màn hình, nhận diện lại cấp thẻ thực tế mới (ví dụ thẻ vừa tụt về +2).
    - Tính toán lại dải OVR phôi mới phù hợp với cấp thẻ và OVR mới.
    - Quét kho, mua bù phôi thiếu nếu cần, lắp đủ 5 vạch xanh và tiếp tục đập.
  - Vòng lặp tiếp tục không ngừng cho đến khi đạt đúng `targetLevel` (ví dụ: +5) thì mới dừng và phát thông báo chúc mừng.

---

## 6. Tổng Kết Quy Tắc Kiểm Thử Trên Thiết Bị Thực (Live Device Verification)

Mọi thay đổi liên quan đến luồng điều khiển, OCR hoặc tọa độ giao diện phải tuân thủ quy trình kiểm thử 4 bước:
1. **Unit Test**: Kiểm tra toàn bộ các chuỗi OCR text thô (raw text samples) bằng JUnit test (`UpgradeScreenTest`).
2. **Compile & Deploy**: Build APK debug và nạp qua `adb install -r`.
3. **Live Logcat Streaming**: Theo dõi trực tiếp qua logcat các tag `FCO_STATUS`, `FCO_BUY`, `FCO_OCR`, `FCO_SCREEN`.
4. **Screencap Validation**: Chụp màn hình (`screencap -p`) tại các điểm nút (chọn phôi, popup mua, xác minh trước khi đập) để đảm bảo không có hiện tượng click lệch hoặc nhận diện sai.
