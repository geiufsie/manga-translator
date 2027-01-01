# Hướng dẫn sử dụng Manga Translator

**Tiếng Việt** | [English](USER_GUIDE.en.md)

Ứng dụng dịch trực tiếp manga, truyện tranh và Visual Novel ngay trên màn hình Android thông qua lớp phủ (overlay) — không cần chụp màn hình thủ công hay chuyển qua lại giữa các ứng dụng.

> Tài liệu liên quan: [Trang chủ](../README.md) · [Mục lục tài liệu](README.md) · [Kiến trúc mã nguồn](ARCHITECTURE.md)

---

## 1. Mở ứng dụng & cấp quyền Overlay khi cần

Khi mở ứng dụng, app **vào thẳng Trình duyệt dịch (trang mở đầu)** — **không cần cấp quyền Overlay hay chụp màn hình** khi đọc truyện web.
- **Trình duyệt dịch** *(mặc định)* — giao diện mở đầu giống trình duyệt hiện đại (ô tìm kiếm/URL, lưới trang web đã lưu có thể thêm/sửa/xóa, lịch sử gần đây), hỗ trợ **DoH / Proxy chống nhà mạng chặn**, **Dịch trực tiếp trên web** và **Reader Mode**.
- **Chế độ Overlay (Visual Novel / app ngoài)** — chạm thẻ **`Chế độ Overlay (Visual Novel)`** ngay trên trang mở đầu, trong **`Menu (⋮)`**, hoặc **`Cài đặt (⚙)`** (hoặc bật từ ô Quick Settings tile). Chỉ khi đó app mới yêu cầu **3 quyền** theo thứ tự:
  1. **Thông báo** *(Android 13+)* — giúp dịch vụ chạy ổn định ở nền.
  2. **Hiển thị trên ứng dụng khác** — cho phép hiện nút nổi và bản dịch đè lên Visual Novel/app đọc truyện.
  3. **Chụp màn hình** — chỉ chụp đúng lúc bạn bấm dịch; ảnh được xử lý hoàn toàn trên máy.

---

## 1B. Sử dụng Trình duyệt dịch, trang mở đầu, chống chặn & Reader Mode

1. **Trang mở đầu & duyệt web tối giản (`BrowserActivity`):**
   - **Trang mở đầu (Start Page):** hiển thị ngay khi mở app hoặc khi chạm nút **Trang chủ (`⌂`)** — gồm ô tìm kiếm/nhập URL, nút chuyển nhanh **`Chế độ Overlay (Visual Novel)`**, lưới **Trang đã lưu** (`+ Thêm trang`, chạm giữ ô để sửa tên/URL hoặc xóa) và danh sách **Lịch sử gần đây**.
   - Thanh trên gồm **Quay lại (`‹`)**, **Trang chủ (`⌂`)**, nút **`Dịch`** *(mặc định TẮT khi mở app)*, **ô URL/tìm kiếm**, **Cài đặt (`⚙`)**, và **Menu (`⋮`: Lưu trang / Tiến / Tải lại / Chế độ đọc / Chặn quảng cáo / Trang đã lưu / Lịch sử / Chế độ Overlay)**.
   - **Chặn quảng cáo tích hợp (`Chặn quảng cáo`, mặc định BẬT):** chặn domain/subdomain quảng cáo, pop-under, tracker, redirect clickjack và ẩn khung quảng cáo bằng CSS gọn nhẹ (tương tự Brave/Cốc Cốc). Không chặn CDN ảnh truyện hay trang xác minh bot; hoạt động cả khi bật lẫn tắt VPN. Có thể bật/tắt nhanh trong **`Menu (⋮)`** hoặc **`⚙ → Riêng tư`**.
   - Nếu trang yêu cầu đăng nhập hoặc xác minh người dùng, bạn thao tác trực tiếp ngay trong trình duyệt.
2. **Tránh bị nhà mạng chặn (`⚙ → Mạng`):**
   - **DNS-over-HTTPS (DoH):** mặc định bật **`Cloudflare (1.1.1.1)`**; có thể đổi sang `Google (8.8.8.8)`, `AdGuard DNS`, tắt, hoặc nhập URL DoH HTTPS tùy chỉnh (có sẵn IP bootstrap trực tiếp).
   - **Tự động nhường mạng gốc khi bật VPN hệ thống:** khi máy đang bật VPN (`tun0`/`TRANSPORT_VPN`), trình duyệt tự động tạm bỏ qua tầng DoH OkHttp để Chromium xử lý trực tiếp qua VPN, tránh xung đột cookie hoặc lỗi tải ảnh/logo.
   - **Proxy HTTP / SOCKS5:** nhập giao thức, host, port để định tuyến toàn bộ lưu lượng `WebView` qua proxy (`ProxyController`).
   - Có nút **`Kiểm tra kết nối mạng`** để thử ngay độ trễ/mã HTTP.
   - *Lưu ý kỹ thuật:* **DoH** xử lý triệt để chặn/giả mạo DNS. Nếu nhà mạng chặn **SNI/DPI**, hãy bật **Proxy HTTP/SOCKS5** hoặc bấm **`Mở Cài đặt mạng Android`** để bật Private DNS / VPN hệ thống (như WARP `1.1.1.1`).
3. **Dịch trực tiếp trên trang web (`Dịch`) & Reader Mode:**
   - **Dịch trực tiếp trên web:** chạm nút **`Dịch`** cạnh nút Trang chủ (`⌂`) để tự động quét các ảnh `<img>` trên trang (ưu tiên ảnh đang hiện trên màn hình trước, tự quét cuốn chiếu khi cuộn SPA), dịch bằng cùng pipeline AI/cache `150 MB` và thay thế ảnh trực tiếp bằng URL nội bộ cùng origin (`/__mt_translated__/<sha256>.jpg` — tương thích CSP `'self'`, không phình base64). Tắt nút này sẽ khôi phục ngay ảnh gốc (bao gồm `srcset` và `<picture><source>`).
   - **Chế độ đọc (Reader Mode):** mở trong **`Menu (⋮) → Chế độ đọc (Reader)`** để bóc ảnh sang trình đọc native (dùng chung cache đĩa với chế độ Dịch trực tiếp).
   - Hỗ trợ **3 kiểu đọc:** `Webtoon ↓` (cuộn dọc), `Manga (R→L)`, `Comic (L→R)`.
   - Chạm ngắn vào trang để đổi nhanh **Gốc ↔ Dịch**; chạm đúp hoặc chụm 2 ngón để phóng to (`1x–3.2x`).
   - **Auto Pre-translate** *(mặc định bật)*: tự động dịch trang đang xem + **2 trang kế tiếp** ở nền, tự hủy job cũ khi nhảy trang và lưu **cache LRU `150 MB` trên đĩa** (có nút xóa trong cài đặt).

### Debug nhanh qua Logcat

```powershell
adb logcat -s MTBrowser MTAdBlock MTReader MTNetwork MTExtractor MTCache MTOffscreen MTEngine
```

- `MTAdBlock`: số request/redirect quảng cáo và tracker bị chặn trên từng trang.
- `MTNetwork`: chế độ DoH/Proxy, mã HTTP, thời gian tải ảnh và kết quả kiểm tra kết nối *(không in cookie/API key)*.
- `MTBrowser`: điều hướng trang, chặn pop-up/redirect, số ảnh DOM quét được.
- `MTExtractor`: số trang truyện bóc được và kích thước ảnh mẫu.
- `MTReader` / `MTCache`: cache HIT/MISS, pre-translate window, hủy job nền, LRU eviction.
- `MTEngine` / `MTOffscreen`: thời gian Detect / OCR / Translate / Render từng trang.

---

## 2. Thao tác nhanh với nút nổi

| Thao tác | Tác dụng |
|---|---|
| **Chạm 1 lần** | Dịch toàn màn hình *(nếu đang xử lý thì hủy; nếu đang ở chế độ Chọn vùng/VN thì thoát)* |
| **Chạm 2 lần** | Bật/tắt chế độ **chọn vùng thủ công** |
| **Chạm 3 lần** | Bật/tắt nhanh chế độ **Visual Novel (VN)** |
| **Nhấn giữ (~0.4 giây)** | Mở bảng điều khiển **Quick Panel** |
| **Kéo thả** | Di chuyển nút nổi sang vị trí khác (ứng dụng tự lưu vị trí) |

> **Mẹo đọc gọn gàng:** Sau khi dịch xong, nút nổi sẽ **tự ẩn đi** để không che khung tranh. Chạm nhẹ lên màn hình để đóng lớp phủ bản dịch và hiện lại nút nổi.  
> Vuốt thanh nắm trên cùng xuống (hoặc chạm ra vùng tối bên ngoài) để đóng **Quick Panel**. Góc trên phải Quick Panel có nút chuyển ngôn ngữ giao diện **VI / EN**.

---

## 3. Làm quen với 4 tab trong Quick Panel

### Tab `Dịch` — Ngôn ngữ & công cụ dịch
- **Thanh ngôn ngữ:** Chọn nguồn **`JP` / `EN` / `CN`** → chọn ngôn ngữ đích (hỗ trợ **59 ngôn ngữ**, có ô tìm kiếm).
- **Công cụ dịch (6 lựa chọn):**
  - **Google Translate:** Dùng được ngay **không cần API key**. Ngay trên thẻ có nút **Tải gói / Xóa** để dùng offline cho từng cặp ngôn ngữ.
  - **Gemini:** Khuyến nghị cho câu thoại tự nhiên, hỗ trợ **Streaming** (từng bóng hiện ra ngay khi dịch xong) và xoay vòng nhiều key.
  - **Groq / Cloudflare Workers AI / NVIDIA NIM:** Các lựa chọn AI dự phòng tốc độ cao.
  - **Gemma 4 Offline:** Dịch hoàn toàn không cần Internet sau khi tải model về máy.
- **Quản lý API Keys:** Bấm vào để thêm nhiều key, kiểm tra key lỗi và xem thống kê thành công/lỗi (bộ đếm **tự làm mới mỗi ngày**).
- **Mô hình nặng / Thinking Mode:** Xuất hiện tương ứng với các công cụ hỗ trợ, giúp ưu tiên chất lượng dịch khi câu thoại phức tạp.
- **Tùy chọn dịch:**
  - `Phân biệt bóng thoại`: Phân tách lời thoại, suy nghĩ nội tâm và chữ ngoài bóng để dịch đúng giọng điệu.
  - `Từ điển thay thế`: Tự động thay thế tên riêng/thuật ngữ sau khi dịch.
  - `Streaming`: Hiển thị từng bóng thoại ngay khi xong (chỉ áp dụng cho công cụ hỗ trợ stream).
  - `Bộ nhớ đệm`: Lưu tạm kết quả để dịch lại tức thì và tiết kiệm quota.
  - `Xóa lịch sử ngữ cảnh`: Xóa ngữ cảnh trang trước/hội thoại VN khi đổi bộ truyện mới.
- **Tinh chỉnh AI** *(mục thu gọn)*: Điều chỉnh `Temperature` (mặc định `0.30`; thấp = sát nghĩa, cao = tự nhiên/sáng tạo hơn).

### Tab `Quét` — Nhận diện khung & Visual Novel
- **Cấu hình quét:**
  - `Chiều đọc`: Chọn **Manga** (phải → trái) hoặc **Comic** (trái → phải).
  - `Bộ OCR` *(chỉ hiện khi nguồn là `JP`)*: **ONNX** (Hayai OCR — ưu tiên chính xác) hoặc **Charspot** (ưu tiên tốc độ).
- **Vùng quét:** Bật `Giới hạn vùng quét` → `Điều chỉnh vùng quét` để bỏ qua thanh địa chỉ trình duyệt hoặc thanh điều hướng. *(Không dùng đồng thời với chế độ VN.)*
- **Visual Novel:**
  - `Bật chế độ VN` và `Thiết lập vùng VN` để khoanh cố định khung thoại (và khung tên nhân vật nếu có).
  - Trong `Tùy chỉnh VN`: chỉnh `Cỡ chữ`, `Căn lề`, bật `Tự động quét (Real-time)` (`0.5s` / `1s` / `2s` / `3s`), tùy chọn chạm tiếp tục và `EN Dual-OCR` *(khi nguồn là EN)*.
- **Nâng cao** *(mục thu gọn)*:
  - `Chuyển ảnh xám`: Chuyển ảnh sang grayscale trước khi OCR (hữu ích cho truyện nền màu tương phản kém).
  - `Final Sweep`: Quét bổ sung toàn trang để bắt thêm chữ ngoài bóng mà bộ phát hiện khung bỏ sót.
  - `OCR Test mode`: Chỉ hiện khung nhận diện, kết quả OCR và thời gian xử lý từng bước (không gửi đi dịch) — rất tiện để kiểm tra xem lỗi nằm ở khâu OCR hay khâu dịch.

### Tab `Ngữ cảnh` — Xưng hô & bản dịch Fan
- **Quan hệ:**
  - Quản lý danh sách **`Nhân vật`** (tối đa **16 nhân vật**, chọn giới tính Nam/Nữ).
  - Cài **`Cách xưng hô`** giữa từng cặp nhân vật bằng các mẫu có sẵn hoặc tự nhập tay; có thể chỉnh riêng cách xưng hô trong suy nghĩ nội tâm.
- **Bản dịch Fan:**
  - Bật `Bật bản dịch Fan` → bấm `Thêm file` để nhập file **`.xlsx` / `.xls`** (ví dụ: `[Onepiece][001].xlsx`, có thể tải file mẫu tại [[SampleManga][001].xlsx](samples/%5BSampleManga%5D%5B001%5D.xlsx)).
  - Hỗ trợ chọn hoặc xóa từng chương đang kích hoạt; các câu chưa khớp trong file sẽ tự fallback sang AI dịch bù.

### Tab `Hiển thị` — Font chữ & xóa chữ gốc
- **Font thoại:**
  - Tùy chỉnh riêng cho **`Thoại`** và **`Suy nghĩ`** *(chữ ngoài bóng dùng chung với `Suy nghĩ`)*.
  - Bấm danh sách font để chọn hoặc chọn **`+ Thêm font (.ttf / .otf)`** để nhập font chữ truyện tranh từ máy.
  - **Gợi ý font:** **`CCUrbanBarbarianGiant.ttf`** (lời thoại) và **`000 FM Atlas.otf`** (suy nghĩ / dẫn chuyện) — tự tải và nhập trực tiếp trong ứng dụng.
  - Chỉnh **B** (đậm), **I** (nghiêng) và **Cỡ chữ (`-` / `+`)**.
- **Xoá chữ bóng thoại:**
  - `Nền phức tạp`: Chọn **`Inpaint AI`** (tự tái tạo nền họa tiết/chuyển sắc và giữ nguyên viền bóng thoại) hoặc **`Vẽ viền`** (tô nền phẳng kèm viền cổ điển).
  - `Mở rộng mask` *(`0–12px`, hiện khi dùng `Inpaint AI`)*: Tăng nhẹ nếu còn sót viền chữ gốc dày; thuật toán tự khóa đường viền bóng thoại để hạn chế ăn vào viền.
- **Khử lọc ban đêm:** Nên **bật** (mặc định bật) khi đọc truyện kèm ứng dụng lọc ánh sáng xanh/giảm sáng màn hình để tránh mảng vá bị sẫm hoặc lệch màu nâu.

---

## 4. Mẹo sử dụng hiệu quả

- **Dịch bị lỗi hoặc chờ lâu với AI?** Thêm 2–3 API key miễn phí (hoặc thêm cả Groq/Cloudflare làm dự phòng) — ứng dụng sẽ tự xoay key và tự chuyển engine khi gặp lỗi `429`/`503`.
- **Truyện đọc ban đêm bị tối màu?** Đảm bảo `Khử lọc ban đêm` trong tab **Hiển thị** đang bật.
- **Kiểm tra bóng thoại bị bỏ sót:** Bật tạm **OCR Test mode** (`Quét → Nâng cao`) để xem ứng dụng có nhận đúng khung và đọc đúng chữ hay không.
- **Cần cài font mới?** Tải file `.ttf` hoặc `.otf` về máy, vào **Hiển thị → Font thoại → `+ Thêm font (.ttf / .otf)`** để nhập trực tiếp.

---

## 5. Tra cứu nhanh mã lỗi

| Mã lỗi | Ý nghĩa | Cách xử lý |
|---|---|---|
| `E001` | Model đang tải | Đợi vài giây rồi chạm dịch lại |
| `E101` / `E102` | Lỗi chụp màn hình / dịch vụ đã dừng | Mở lại app để cấp lại quyền chụp màn hình |
| `E201` / `E202` | Lỗi nhận diện / không thấy khung chữ | Kiểm tra `Vùng quét` hoặc tắt bớt lọc, thử lại trên trang rõ chữ hơn |
| `E301` / `E302` | Lỗi khởi tạo / chạy OCR | Kiểm tra dung lượng bộ nhớ hoặc chuyển bộ OCR |
| `E303` / `E304` | Không đọc được chữ / bị bộ lọc loại | Thử bật `OCR Test mode` xem chữ OCR ra là gì (bóng `< 2` ký tự, chỉ toàn dấu câu hoặc chứa từ khóa credit sẽ bị bỏ qua) |
| `E400` | Yêu cầu không hợp lệ | Kiểm tra lại cấu hình model / ngôn ngữ |
| `E401` / `E403` | Chưa có hoặc API key không hợp lệ | Mở **Quản lý API Keys** để thêm/kiểm tra lại key, hoặc chuyển sang Google Translate |
| `E429` | Vượt giới hạn request / hết quota | Thêm key dự phòng, đợi vài phút hoặc đổi engine |
| `E500` / `E505` | Dịch thất bại / lỗi xử lý kết quả | Thử dịch lại hoặc đổi sang công cụ khác |
| `E503` | Máy chủ dịch đang quá tải | Đợi một lúc hoặc chuyển sang Groq / Google Translate |
| `E504` | Hết thời gian chờ kết nối mạng | Kiểm tra Wi-Fi / 4G hoặc dùng gói offline / Gemma 4 Offline |
