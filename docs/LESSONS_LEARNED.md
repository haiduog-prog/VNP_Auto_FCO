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

## 6. Bài Học Về Nâng Cấp Thẻ Cấp Cao (>= +8) & Cơ Chế Bảo Vệ Cấp Độ Bằng BP (BP Level Protection)

### 6.1. Đặc thù đập thẻ cấp cao (lên tới +13) & Nguyên tắc an toàn bảo vệ BP
* **Bối cảnh**: Trong FC Online Mobile, từ cấp thẻ +8 trở lên, tính năng "Bảo vệ cấp độ nâng cấp bằng BP" được kích hoạt để tránh rủi ro vỡ thẻ/tụt cấp nặng khi đập xịt.
* **Quy chuẩn triển khai**:
  - Mở rộng dải cấp độ mục tiêu `targetLevel` và nhận diện OCR / học mẫu số lên tới **+13**.
  - **Phát hiện trạng thái khiên xanh**: Quét vùng hiển thị `x in [0.40, 0.95]`, `y in [0.505, 0.540]` để tìm dải màu xanh lá đặc trưng (`r < 70, g > 160, b in 35..165`). Nếu đã có khiên xanh `Bảo vệ cấp độ nâng cấp BP (100%)` thì không cần thao tác lại.
  - **Quy trình kích hoạt bảo vệ tự động**:
    1. Chạm nút `Bảo vệ cấp độ nâng` tại `PointF(0.274f * w, 0.824f * h)`.
    2. Chạm mũi tên phải ► tại `PointF(0.914f * w, 0.778f * h)` để đẩy tỷ lệ bảo vệ lên mức tối đa 100%.
    3. Tích chọn ô `Duy trì giá trị tỷ lệ bảo vệ bằng BP` tại `PointF(0.926f * w, 0.820f * h)` để giữ thiết lập cho các lần đập tiếp theo.
    4. Bấm nút màu xanh `Áp dụng` tại `PointF(0.500f * w, 0.965f * h)`.
  - **Nguyên tắc an toàn tối thượng (Fail-Safe Rule)**: Đối với thẻ $\ge +8$, trước khi bấm Nâng cấp, nếu kiểm tra khiên bảo vệ BP chưa kích hoạt hoặc không thể bật (ví dụ tài khoản không đủ BP), bot **bắt buộc phải DỪNG NGAY LẬP TỨC** và cảnh báo người dùng. Tuyệt đối không bấm đập liều khi chưa có khiên bảo vệ.

### 6.2. Chính sách chọn phôi linh hoạt cho thẻ cấp cao (Flexible Fodder Selection)
* **Vấn đề**: Ở các thẻ cấp thấp (+1..+5), bot thường yêu cầu phôi phải là thẻ +1 (viền xám). Tuy nhiên với thẻ cấp cao (+8..+13), người dùng sử dụng phôi OVR rất lớn (115, 116...), các thẻ này thường có cấp thẻ +2, +3 hoặc thẻ mùa sự kiện đặc biệt (không phải +1 viền xám).
* **Bài học**:
  - Gỡ bỏ điều kiện lọc cứng `isRowBadgeLevel1Grey` trong kho phôi. Cho phép chọn mọi loại thẻ phôi bất kể cấp độ thẻ (+1 đến +5 hay $\ge +6$) miễn là: thẻ chưa khóa, nằm trong mức trần OVR cho phép, và giá $\le$ trần BP.
  - Kiểm tra thanh vạch tỉ lệ: Ngay khi nạp phôi mà thanh đạt Full 5 vạch xanh lá (`isUpgradeGaugeFullGreen`), dừng chọn thêm phôi và chuyển sang bước nâng cấp ngay.

### 6.3. Xử lý thông báo thay đổi giá & Bảo toàn cấp thẻ khi thất bại
* **Popup Thông báo BP (`UpgradeScreen.BP_NOTICE`)**:
  - Khi nâng cấp thành công với thẻ có giá trị cao, game hiển thị popup: *"Giá của cầu thủ đã thay đổi do nâng cấp thành công. Vui lòng kiểm tra lại số BP tiêu hao cần thiết để Bảo vệ nâng cấp bằng BP."*
  - Bổ sung nhận diện màn hình `BP_NOTICE` và tự động chạm nút `Xác nhận` tại `PointF(0.500f * w, 0.662f * h)` để trở về màn hình chính.
* **Bảo toàn cấp thẻ khi đập xịt (Failure Recovery with BP Protection)**:
  - Khi nâng cấp thất bại dưới sự bảo vệ của BP 100%: Cấp thẻ không bị tụt (ví dụ thẻ +11 giữ nguyên +11), game tự động hoàn tất và trở về màn hình `MAIN`.
  - Bot cập nhật thông báo bảo toàn cấp thẻ: *"🛡️ Thẻ đã được bảo vệ bởi BP (vẫn giữ cấp +N). Tiếp tục nâng lại..."* và lập tức tiếp tục chu trình nạp phôi để đập lại mà không bị gián đoạn.

### 6.4. Đảm bảo và duy trì tuyệt đối tỷ lệ bảo vệ BP 100% (Strict 100% BP Protection Enforcement)
* **Vấn đề thực tế phát hiện**:
  - Từng có trường hợp game hiển thị: `Bảo vệ cấp độ nâng cấp BP (20%)` hoặc `(30%)`, nhưng bot vẫn nhận định là đã được bảo vệ và tiếp tục chu trình nâng cấp.
  - **Nguyên nhân cốt lõi**:
    1. Hàm kiểm tra cũ chỉ đếm số lượng pixel xanh lá (`r < 70, g > 160, b in 35..165`). Vì khi ở mức 20% hay 40%, khiên và dòng chữ vẫn mang màu xanh lá nên bot bị nhận diện sai là đã bật.
    2. Trong popup cài đặt bảo vệ: Mỗi lần chạm nút mũi tên phải ► chỉ tăng 10% (ví dụ từ 20% lên 30%). Code cũ chỉ chạm 2 lần nên không thể nào chạm tới mốc 100%.
    3. Ô checkbox "Duy trì giá trị tỷ lệ bảo vệ bằng BP": Nếu đã được tích sẵn (màu xanh dương) mà bot chạm thêm một lần nữa sẽ bị bỏ chọn (uncheck).
    4. Tọa độ nút "Áp dụng" màu xanh lá cũ (y = 0.965f) nằm quá sát mép trên, dễ trượt bấm do rung sai số.
* **Giải pháp khắc phục triệt để**:
  1. **Nhận diện chính xác 100% (`isBpProtection100PercentActive`)**:
     - Kết hợp kiểm tra pixel xanh lá của khiên và OCR vùng chữ: Bắt buộc chuỗi văn bản phải chứa cụm `"100"` (loại bỏ hoàn toàn các mức 20%, 30%, 40%...).
  2. **Đẩy kịch trần 100%**:
     - Chạm nút mũi tên phải ► liên tục 9 lần (mỗi lần tăng 10%) để đảm bảo từ bất kỳ mức nào (kể cả 0% hay 10%) đều đạt mức tối đa 100%.
  3. **Kiểm tra trạng thái Checkbox (`isBpPersistenceCheckboxChecked`)**:
     - Quét điểm ảnh màu xanh dương rực rỡ (`Blue > 190, Red < 90`). CHỈ chạm vào checkbox khi nó CHƯA được tích chọn (tránh làm mất dấu check).
  4. **Tọa độ bấm Áp dụng chuẩn**:
     - `PointF(0.500f * w, 0.974f * h)` trúng chính xác trọng tâm nút màu xanh lá ở đáy màn hình.
  5. **Nguyên tắc Fail-Safe tuyệt đối**:
     - Sau khi bấm Áp dụng, bot chụp lại màn hình chính và xác minh lại bằng OCR. Nếu vẫn chưa đạt đúng 100%, bot DỪNG NGAY auto nâng cấp và cảnh báo người dùng.

---

## 7. Tổng Kết Quy Tắc Kiểm Thử Trên Thiết Bị Thực (Live Device Verification)

Mọi thay đổi liên quan đến luồng điều khiển, OCR hoặc tọa độ giao diện phải tuân thủ quy trình kiểm thử 4 bước:
1. **Unit Test**: Kiểm tra toàn bộ các chuỗi OCR text thô (raw text samples) bằng JUnit test (`UpgradeScreenTest`).
2. **Compile & Deploy**: Build APK debug và nạp qua `adb install -r`.
3. **Live Logcat Streaming**: Theo dõi trực tiếp qua logcat các tag `FCO_STATUS`, `FCO_BUY`, `FCO_OCR`, `FCO_SCREEN`.
4. **Screencap Validation**: Chụp màn hình (`screencap -p`) tại các điểm nút (chọn phôi, popup mua, xác minh trước khi đập) để đảm bảo không có hiện tượng click lệch hoặc nhận diện sai.

---

## 8. Bài Học Về Nhận Diện Huy Hiệu Kim Cương (+11..+13) & Xung Đột Bậc Màu (Diamond Badge & Tier Compatibility)

### 8.1. Nguyên nhân cốt lõi gây lỗi "Chưa rõ số cấp thẻ" trên thẻ cấp cao
* **Hiện tượng**: Trên thiết bị thực với thẻ J. Stones (+11 đang nâng +12), ảnh crop huy hiệu hiển thị số `12` cực kỳ rõ nét và OCR đọc chuẩn xác `Raw OCR text: 'LV\n12'`, nhưng hệ thống vẫn báo: `⚠️ Chưa rõ số cấp thẻ. 🟢 FULL 5 VẠCH XANH LÁ`.
* **Cơ chế gây lỗi**:
  - Huy hiệu +11..+13 trong FC Online Mobile là huy hiệu Kim Cương / Bạch Kim / Cầu Vồng (Diamond / Iridescent). Nền huy hiệu có độ sáng cao ($avg \ge 140$).
  - Thuật toán `detectBadgeTierRange` cũ chỉ định nghĩa 4 nhóm: `1..1` (Xám), `2..4` (Đồng), `5..7` (Bạc), `8..10` (Vàng). Khi gặp nền sáng cao của huy hiệu Kim Cương, nó bị nhận diện nhầm thành Bạc (`5..7`).
  - Sau đó, bước xác minh OCR kiểm tra điều kiện `ocrLevel in tierRange`: với `ocrLevel = 12` và `tierRange = 5..7`, biểu thức `12 in 5..7` trả về `false`! Kết quả OCR đúng bị loại bỏ hoàn toàn và trả về `level = null`.

### 8.2. Giải pháp khắc phục triệt để
1. **Nhận diện dải màu Kim Cương (+11..+13)**:
   - Quét quang phổ màu phản quang đặc trưng (ánh xanh ngọc Cyan: $B > 175, G > 155, R < 145$ và ánh hồng tím: $R > 190, B > 175, G < 160$).
   - Nếu phát hiện $\ge 20$ pixel phản quang trên nền sáng $\to$ xác định là bậc `11..13`.
2. **Quy tắc tương thích bậc huy hiệu (`isTierCompatible`)**:
   - Cả Bạc (`5..7`) và Kim Cương (`11..13`) đều là dạng nền sáng chữ đen.
   - Hàm `isTierCompatible(level, tierRange)` cho phép hoán đổi tương thích giữa `5..7` và `11..13` để ngay cả khi ánh sáng màn hình bị tối/lệch màu, OCR số hai chữ số (11, 12, 13) hoặc số một chữ số (5, 6, 7) không bao giờ bị loại bỏ sai.
3. **Hiệu chỉnh vùng đọc thẻ bên trái (`leftCardRect`)**:
   - Thu gọn tọa độ đáy từ `0.335f * h` về `0.318f * h` để loại bỏ hoàn toàn logo mùa thẻ (ví dụ `BOE`) nằm ngay dưới số cấp thẻ, ngăn OCR đọc lẫn text mùa giải.
4. **Đồng bộ hóa ẩn Menu Nổi khi chụp ảnh (`takeScreenBitmapSafely`)**:
   - Đảm bảo delay an toàn 160ms sau khi set `View.INVISIBLE` cho Menu Nổi để SurfaceFlinger kịp tổng hợp khung hình game sạch bên dưới, tránh việc panel cài đặt che mất vị trí huy hiệu thẻ.


### 8.3. Bài Học Về Cài Đặt Ban Đầu Bảo Vệ BP Khi Thẻ Vừa Đạt Cấp Mới (Initial BP Protection Setup & 10-Step Increment)

* **Hiện tượng trong video người dùng (`Screen_recording_20261016_113307.mp4`)**:
  - Khi bắt đầu chạy auto nâng cấp lần đầu tiên cho thẻ J. Stones (+12) hoặc ngay sau khi nâng cấp thành công lên cấp mới (+11 -> +12), bot mở popup cài đặt bảo vệ BP, nhưng chỉ đẩy tỉ lệ lên được 90% (thay vì 100%). Sau khi đóng popup, bot lập tức dừng lại với cảnh báo Fail-Safe:
    `"Dừng: Bảo vệ BP chưa đạt 100% cho thẻ +12. Dừng lại để bảo vệ thẻ an toàn!"`.
  - Khi người dùng bấm lại nút "CHẠY TỰ ĐỘNG" lần thứ hai thì bot đẩy tiếp lên 100% và chu trình nâng cấp chạy hoàn hảo suốt 2 phút tiếp theo.

* **Nguyên nhân cốt lõi**:
  1. **Xuất phát điểm 0%**: Khi thẻ chưa từng được cài đặt bảo vệ bằng BP (trạng thái hiển thị *"Không sử dụng"*), tỉ lệ xuất phát trong popup là **0%** (chứ không phải 10%).
  2. **10 bước tăng dần**: Mỗi lần bấm nút mũi tên phải ► chỉ tăng đúng 10%. Để tăng từ 0% lên 100%, game yêu cầu chính xác 10 lần bấm:
     $$0\% \xrightarrow{1} 10\% \xrightarrow{2} 20\% \xrightarrow{3} 30\% \xrightarrow{4} 40\% \xrightarrow{5} 50\% \xrightarrow{6} 60\% \xrightarrow{7} 70\% \xrightarrow{8} 80\% \xrightarrow{9} 90\% \xrightarrow{10} 100\%$$
  3. **Thiếu 1 lần chạm trong code cũ**: Code cũ chỉ thực hiện `repeat(9)` vì nhầm lẫn rằng game khởi điểm ở 10%. Do đó, với thẻ mới bắt đầu từ 0%, 9 lần chạm chỉ đạt 90%!
  4. **Fail-Safe hoạt động đúng thiết kế**: Sau khi bấm Áp dụng, hệ thống quét màn hình chính thấy hiển thị `(90%)` chứ không phải `(100%)` nên bot kích hoạt cơ chế dừng khẩn cấp để ngăn chặn rủi ro tụt cấp thẻ của người dùng.
  5. **Tại sao lần thứ 2 chạy được**: Ở lần 2, do lần 1 đã lưu mức 90%, bot chỉ cần thêm 1 lần bấm là chạm trần 100% (và các lần bấm còn lại bị chặn an toàn ở trần 100%).

* **Giải pháp khắc phục triệt để**:
  1. **Tăng số lần chạm lên 14 lần (`repeat(14)`)**:
     - Do game tự động khóa (disable) nút mũi tên phải ► khi đã đạt trần 100%, việc thực hiện 14 lần bấm (với độ trễ 130ms) đảm bảo đạt 100% từ bất kỳ mức xuất phát nào (kể cả 0%) và bù trừ hoàn hảo hiện tượng giật lag khung hình.
  2. **Nhận diện trạng thái mở của Popup Sheet (`isBpPopupOpen`)**:
     - Phân tích độ sáng trung bình vùng sheet ($y = 0.72..0.75, x = 0.30..0.70$): popup sheet có nền trắng/xám sáng ($R,G,B > 200$) chiếm $> 70\%$ diện tích, phân biệt tuyệt đối với nền tối ($R,G,B < 60$) của màn hình nâng cấp chính.
  3. **Xác thực 2 lớp ngay trong Popup trước khi Áp dụng (`isBpPopupAt100Percent`)**:
     - **Lớp 1 (OCR)**: Quét vùng hiển thị số phần trăm ($x = 0.65..0.88, y = 0.755..0.800$) đảm bảo chứa chuỗi `"100"`.
     - **Lớp 2 (Pixel trạng thái nút)**: Quét biểu tượng mũi tên phải ► ($x = 0.89..0.93, y = 0.765..0.792$). Khi đã đạt 100%, mũi tên bị mờ sang màu xám nhạt (không còn pixel tối màu $R,G,B < 140$).
  4. **Tự động sửa lỗi & Hủy an toàn**:
     - Nếu sau 14 lần chạm mà popup vẫn chưa đạt 100%, bot tự động chạm thêm 6 lần nữa.
     - Nếu vẫn không đạt 100%, bot chạm ra ngoài ($x=0.5, y=0.3$) để đóng popup mà **KHÔNG bấm Áp dụng**, ngăn chặn việc vô tình lưu mức 90% vào game.
  5. **Polling xác minh sau Áp dụng**:
     - Cho phép vòng lặp kiểm tra tối đa 3 lần (mỗi lần cách nhau 400ms) trên màn hình chính để chờ animation đóng popup hoàn tất trước khi đưa ra quyết định.

---

## 9. Bài Học Về Điều Hướng Tìm Phôi Trong Kho Sở Hữu (Fast-Forward Navigation vs Granular Search)

### 9.1. Hiện tượng trong video người dùng (Screen_recording_20261016_130741.mp4)
* **Bối cảnh**: Thẻ chính đang nâng cấp là D. Raum (+12, OVR 121), dải phôi cần tìm là OVR 121..121, trần giá 10M BP.
* **Tình huống**:
  - Trong kho người dùng đã sắp xếp tăng dần theo OVR ▲, danh sách xuất phát từ OVR 107.
  - Phía dưới OVR 118, người dùng có sẵn hơn 10 thẻ phôi OVR 121 giá rẻ an toàn (Raúl 3.54M, Ronaldo 3.57M, Ronaldinho 3.56M, Morientes 3.61M, W. Anton 6.23M, F. Nmecha 4.35M... đều < 10M BP).
  - Tuy nhiên bot chỉ cuộn 5 lần ngắn (107 -> 116 -> 117 -> 117 -> 118), rồi dừng cuộn, kết luận kho hết phôi và tự động chuyển sang tab Mua số lượng lớn trên chợ để đặt mua 5 phôi OVR 121.

### 9.2. Nguyên nhân cốt lõi (Root Cause)
1. **Gộp chung biến đếm cuộn (Navigation vs Search Collision)**:
   - Trong hàm selectSafeFodderInOwnedTab, biến scrollAttempt được dùng chung cho cả việc lướt tới vùng OVR hợp lệ (maxVis < minAllowedOvr) lẫn tìm thẻ an toàn trong dải.
   - Giới hạn cứng maxScrolls = 5 là quá nhỏ đối với tài khoản có nhiều phôi cấp thấp nằm phía trên.
2. **Cử chỉ cuộn chậm và ngắn (Slow Crawl Gesture)**:
   - Cử chỉ vuốt cũ từ 0.77h lên 0.58h chỉ dài 0.19h (~590px trên S25+), thời lượng 520ms, mỗi lần vuốt chỉ dịch chuyển được 3–4 hàng thẻ.
   - Do đó, sau 5 lần vuốt, bot chỉ lướt qua được ~20 thẻ (từ OVR 107 mới lên tới 118). Đến lần thứ 6, điều kiện scrollAttempt <= maxScrolls bị vi phạm, bot bỏ cuộc khi chỉ còn cách dải OVR 121 đúng 1 nhịp lướt.

### 9.3. Kiến trúc giải pháp tối ưu
1. **Phân tách rạch ròi 2 chế độ cuộn**:
   - **Lướt nhanh chuyển vùng (
avScrollAttempt, trần 25 lần)**: Dành riêng cho việc lướt nhanh (fast-forward) đến dải OVR hợp lệ khi toàn bộ màn hình đang ở OVR quá thấp (maxVis < minAllowedOvr) hoặc OVR quá cao (minVis > maxAllowedOvr).
   - **Tìm kiếm cẩn thận (searchScrollAttempt, trần 8 lần)**: Dành cho việc tìm thêm các thẻ an toàn khi đã nằm trong dải OVR mục tiêu.
2. **Cử chỉ lướt quán tính cực nhanh (Fast Flick Gesture - performFodderListFastScrollDown)**:
   - Vuốt dứt khoát từ 0.85h lên 0.48h (biên độ 0.37h ~ 1150px) với thời lượng chỉ 260ms (giảm từ 520ms) và settle delay 650ms.
   - Tạo lực quán tính (momentum flick) nhảy vọt qua 8–12 thẻ mỗi lần vuốt, lướt qua 40 thẻ chỉ trong 3–4 nhịp vuốt (~5–6 giây).
3. **Phát hiện chạm đáy thông minh (End-of-List Detection)**:
   - So sánh minVis và maxVis giữa 2 lần cuộn liên tiếp. Nếu không có bất kỳ thay đổi nào trong 2 lần liên tục (consecutiveNoChangeCount >= 2), kết luận danh sách kho đã chạm đáy thực sự và dừng cuộn an toàn.
4. **Dừng sớm khi vượt dải OVR (Ascending Early Exit)**:
   - Khi danh sách sắp xếp tăng dần OVR ▲ mà minVis > maxAllowedOvr và không còn thẻ an toàn, dừng ngay lập tức vì tất cả thẻ bên dưới chắc chắn có OVR cao hơn dải yêu cầu.

### 9.4. Kết quả kiểm thử thực tế trên thiết bị Samsung Galaxy S25+
* **Logcat ghi nhận trực tiếp**:
  `	ext
  10-16 13:44:27.198: 🔽 Đang ở OVR 107 (cần 121..121) -> Lướt nhanh xuống dưới (1/25)...
  10-16 13:44:28.758: 🔽 Đang ở OVR 116 (cần 121..121) -> Lướt nhanh xuống dưới (2/25)...
  10-16 13:44:30.435: 🔽 Đang ở OVR 118 (cần 121..121) -> Lướt nhanh xuống dưới (3/25)...
  10-16 13:44:31.814: 🔽 Đang ở OVR 120 (cần 121..121) -> Lướt nhanh xuống dưới (4/25)...
  10-16 13:44:33.330: 🛡️ Chọn phôi 0/5: OVR 121 (3.54M) - Né: 17.3M, 118M
  10-16 13:44:34.601: 🛡️ Chọn phôi 1/5: OVR 121 (3.54M)
  10-16 13:44:35.936: 🛡️ Chọn phôi 2/5: OVR 121 (3.57M)
  10-16 13:44:37.443: 🛡️ Chọn phôi 3/5: OVR 121 (3.61M)
  10-16 13:44:38.854: 🛡️ Chọn phôi 4/5: OVR 121 (3.84M)
  10-16 13:44:40.161: Đủ thanh/phôi. Test dừng tại bảng chọn, chưa nâng cấp.
  `
* **Thời gian đáp ứng**: Chỉ mất 4 nhịp lướt (~6 giây) từ OVR 107 xuống thẳng 121, chọn đầy đủ 5 phôi an toàn có giá rẻ nhất, đạt FULL 5 VẠCH XANH LÁ (100%), không mua phôi ngoài chợ.
