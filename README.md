<div align="center">

![Manga Translator — Hero Banner](docs/images/hero-banner.jpg)

# Manga Translator

**Đọc manga và truyện tranh nước ngoài tự nhiên ngay trên màn hình Android.**  
*Không cần chuyển app · Không cần chụp màn hình thủ công · Giữ nguyên nét vẽ gốc*

[![Android 12+](https://img.shields.io/badge/Android-12%2B-3DDC84?logo=android&logoColor=white)](https://developer.android.com/about/versions/12)
[![Languages](https://img.shields.io/badge/Ng%C3%B4n%20ng%E1%BB%AF-59%20ng%C3%B4n%20ng%E1%BB%AF%20%C4%91%C3%ADch-white)](#linh-hoạt-6-công-cụ-dịch--có-cả-offline)
[![Offline](https://img.shields.io/badge/Ch%E1%BA%BF%20%C4%91%E1%BB%99-H%E1%BB%97%20tr%E1%BB%A3%20Offline-4F46E5)](#linh-hoạt-6-công-cụ-dịch--có-cả-offline)
[![License: AGPL v3](https://img.shields.io/badge/License-AGPL%20v3-blue.svg)](LICENSE)

**Tiếng Việt** | [English](README.en.md)

</div>

---

## Đọc truyện mượt mà như đang cầm bản đã dịch

**Manga Translator** hoạt động như một lớp phủ thông minh nằm gọn trên mọi ứng dụng đọc truyện hoặc trình duyệt. Bạn chỉ cần chạm vào nút nổi, ứng dụng sẽ tự nhận diện khung thoại, xóa chữ cũ gọn gàng, dịch theo ngữ cảnh và đặt bản dịch cân đối ngay bên trong từng bóng thoại.

Sau khi dịch xong, **nút nổi tự động ẩn đi** để không che khuất khung tranh — khi muốn đọc tiếp hoặc tắt bản dịch, bạn chỉ cần chạm nhẹ lên màn hình.

### Điểm nổi bật

- **Một chạm là đọc được** — Dịch trực tiếp trên trình duyệt, ứng dụng đọc truyện, hoặc ảnh lưu trong máy từ **tiếng Nhật, tiếng Anh và tiếng Trung** sang **59 ngôn ngữ**.
- **Hiển thị tự nhiên theo thời gian thực** — Với các công cụ dịch hỗ trợ luồng nhanh, từng bóng thoại xuất hiện lần lượt ngay khi dịch xong thay vì phải chờ cả trang.
- **Tôn trọng nét vẽ gốc** — Tự nhận diện nền đơn giản hay nền có họa tiết/chuyển sắc để chọn cách xóa chữ phù hợp, giữ trọn viền bóng thoại và chi tiết tranh.
- **Tối ưu cho người hay đọc đêm** — Tự động thích ứng với ứng dụng lọc ánh sáng xanh / giảm sáng màn hình để tránh tình trạng mảng vá bị sẫm màu.
- **Tùy biến sâu nhưng gọn gàng** — Hỗ trợ chọn font chữ riêng (nhập `.ttf` / `.otf`), thiết lập xưng hô nhân vật, từ điển thay thế, nhập bản dịch `.xlsx` có sẵn và chế độ đọc Visual Novel.

---

## Xóa chữ sạch, xếp chữ vừa vặn

Thay vì đè những khung trắng vuông vức che mất tranh, Manga Translator xóa gọn phần chữ gốc bên trong bóng thoại rồi **xếp từng dòng bản dịch bám theo dáng thực của bóng** — căn giữa cân đối, hạn chế chữ quá nhỏ và tránh tràn sang bóng thoại liền kề.

![So sánh trước và sau khi dịch và xóa chữ thông minh](docs/images/before-after-inpaint.jpg)

- **Giữ nguyên viền bóng thoại:** Các khung nền phẳng (trắng, kem, xám, đen hoặc màu trơn) chỉ tô đúng phần chữ cần xóa, nên đường viền gốc vẫn sắc nét.
- **Xử lý cả nền khó:** Với bóng có họa tiết, chuyển sắc hoặc chữ nằm trên tranh, ứng dụng tự chọn chế độ tái tạo nền thông minh (hoặc chuyển sang vẽ viền cổ điển nếu bạn thích).
- **Đồng bộ cỡ chữ trên cả trang:** Hạn chế tình trạng bóng ngắn chữ quá to hoặc bóng dài chữ lí nhí khó đọc.
- **Chủ động tinh chỉnh:** Có thể điều chỉnh độ rộng vùng xóa chữ (`0–12px`) ngay trong bảng cài đặt nếu gặp bộ truyện có viền chữ dày.

---

## Đọc ban đêm không còn đốm lệch màu

Khi bạn bật ứng dụng đọc đêm hoặc lọc ánh sáng xanh, màu sắc thu được từ màn hình sẽ tối và ấm hơn bình thường. Nếu không xử lý, phần nền mới được vá vào bóng thoại sẽ bị lọc tối thêm một lần nữa và tạo ra vết nâu sẫm khá khó chịu.

**Manga Translator** tự động nhận biết lớp phủ ban đêm và cân chỉnh lại màu nền khi xóa chữ, giúp bản dịch hòa tiệp hoàn toàn với trang truyện — đồng thời vẫn giữ nguyên độ mượt cho bước nhận diện chữ.

> Nút bật/tắt **Khử lọc ban đêm** nằm sẵn trong tab **Hiển thị → Xoá chữ bóng thoại** và được bật sẵn mặc định.

---

## Tốc độ thực tế (Benchmark)

Đo trực tiếp trên chip **Snapdragon 8s Gen 3** (`24069RA21C`, màn hình `1220×2712`, chế độ xóa chữ AI mặc định `d=4px`):

![Biểu đồ tốc độ xử lý thực tế trên Snapdragon 8s Gen 3](docs/images/benchmark-chart.png)

| Kịch bản đo thực tế | Tìm khung | Đọc chữ (OCR) | Xóa chữ | Vẽ lớp phủ | Tổng thời gian |
|---|---:|---:|---:|---:|---:|
| 7 bóng thoại nền phẳng *(OCR Test)* | `0.22 s` | `1.39 s` | `0.25 s`* | `0.10 s` | **`2.02 s`** |
| 14 bóng thoại nền phẳng *(OCR Test)* | `0.19 s` | `2.58 s` | `0.34 s` | `0.12 s` | **`3.23 s`** |
| 22 bóng thoại nền phẳng *(OCR Test)* | `0.23 s` | `3.47 s` | `0.52 s` | `0.12 s` | **`4.38 s`** |
| 17 bóng thoại (1 bóng nền phức tạp*) | `0.24 s` | `3.25 s` | `1.53 s`* | `0.13 s` | **`5.19 s`** |
| **7 bóng thoại dịch thật (Gemini Streaming)** | `0.21 s` | — | `0.22 s` | *Bóng đầu sau `~1.0 s`* | **`~3.00 s`** |

- **Chip đo thực tế:** **Snapdragon 8s Gen 3**.
- **Model dịch local (Gemma 4 Offline):** **`20 token/s`** (chạy trực tiếp trên máy, không cần Internet).
- **Khởi tạo ứng dụng lần đầu:** `~1.53 s` để nạp sẵn mô hình nhận diện khung tranh, bóng thoại và đọc chữ.
- **Xóa chữ nền phẳng:** trung bình chỉ **`17–20 ms` mỗi bóng thoại**, và khi dịch thật sẽ chạy song song với lúc chờ bản dịch nên gần như không cộng thêm thời gian chờ.

<sub>* Lần đầu chạy có bao gồm thời gian nạp mô hình xóa chữ (tách chữ `~44 ms`, tái tạo nền phức tạp `~0.6 s`).</sub>

---

## Bảng điều khiển tối giản, mọi thứ trong tầm tay

Toàn bộ tùy chỉnh gói gọn trong **Quick Panel** giao diện tối đơn sắc với 4 tab rõ ràng: **Dịch**, **Quét**, **Ngữ cảnh** và **Hiển thị**.

![Quick Panel thực tế với đầy đủ 4 tab Dịch, Quét, Ngữ cảnh và Hiển thị](docs/images/quick-panel.png)

- **Dịch:** Chuyển đổi nhanh ngôn ngữ nguồn/đích (menu tìm kiếm **59 ngôn ngữ** sắp xếp theo bảng chữ cái), chọn công cụ dịch, xem số lượt thành công/lỗi tự làm mới mỗi ngày.
- **Quét:** Khoanh vùng quét trên màn hình để bỏ qua thanh điều hướng, tùy chỉnh chế độ đọc và kiểm tra khung nhận diện.
- **Ngữ cảnh:** Cài sẵn mối quan hệ/cách xưng hô nhân vật, từ điển thay thế tên riêng, nhập bản dịch `.xlsx` và thiết lập cho Visual Novel.
- **Hiển thị:** Menu tìm kiếm font chữ có xem trước trực tiếp (hỗ trợ nhập font ngoài `.ttf` / `.otf`), chỉnh chế độ xóa chữ và bật/tắt khử lọc ban đêm. *(Gợi ý font truyện tranh đẹp: **`CCUrbanBarbarianGiant`** cho lời thoại và **`000 FM Atlas`** cho suy nghĩ/chú thích.)*

---

## Linh hoạt 6 công cụ dịch — có cả Offline

Bạn có thể bắt đầu ngay với Google Translate mà **không cần cấu hình gì**, hoặc thêm khóa API miễn phí/trả phí của các mô hình AI để câu thoại tự nhiên và sát ngữ cảnh hơn. Khi một công cụ gặp lỗi hoặc hết hạn mức, ứng dụng tự động chuyển sang phương án dự phòng.

| Công cụ | Phù hợp khi | Ghi chú |
|---|---|---|
| **Google Translate** | Muốn dùng ngay, không cần tài khoản | Hoạt động không cần khóa API; có nút tải/xóa gói dịch ngoại tuyến cho từng ngôn ngữ ngay trên thẻ |
| **Gemini** | Ưu tiên câu thoại tự nhiên, tốc độ nhanh | Hỗ trợ nhiều khóa xoay vòng và hiển thị từng bóng thoại ngay khi dịch xong |
| **Groq** | Cần phản hồi rất nhanh | Dùng khóa cá nhân, quản lý trực tiếp trong ứng dụng |
| **Cloudflare Workers AI** | Muốn thêm lựa chọn dự phòng ổn định | Dùng Account ID và API Token cá nhân |
| **NVIDIA NIM** | Thích trải nghiệm các mô hình ngôn ngữ lớn | Hỗ trợ xoay vòng nhiều khóa |
| **Gemma 4 Offline** | Đọc truyện không cần Internet | Tải mô hình một lần để dịch hoàn toàn trên máy |

---

## Bắt đầu trong 3 bước

1. **Cài đặt & cấp quyền:** Cho phép ứng dụng hiển thị trên ứng dụng khác, chụp màn hình khi bạn bấm dịch, và gửi thông báo hoạt động.
2. **Chọn ngôn ngữ & công cụ:** Mở Quick Panel để chọn cặp ngôn ngữ (mặc định dùng ngay được với Google Translate) và font chữ yêu thích.
3. **Chạm để dịch:** Mở trang truyện bất kỳ, nhấn nút nổi để dịch — nút tự ẩn để bạn đọc thoải mái; chạm lên màn hình để đóng bản dịch và hiện lại nút nổi.

---

## Quyền riêng tư & An toàn

- **Xử lý hình ảnh ngay trên máy:** Việc tìm khung thoại, nhận dạng chữ và xóa chữ đều diễn ra cục bộ trên điện thoại của bạn — không tải ảnh chụp màn hình lên máy chủ ngoài.
- **Kiểm soát dữ liệu gửi đi:** Chỉ phần văn bản đã tách từ bóng thoại mới được gửi tới công cụ dịch bạn tự chọn (hoặc giữ 100% trên máy khi dùng gói ngoại tuyến / Gemma 4 Offline).
- **Bảo vệ khóa API:** Khóa API cá nhân được mã hóa bằng `AndroidKeyStore` (AES-256-GCM) trên thiết bị và loại trừ khỏi bản sao lưu đám mây (`allowBackup="false"`, kèm `backup_rules.xml` & `data_extraction_rules.xml`).

---

## Nguồn mô hình AI (Credits)

Xin gửi lời cảm ơn tới các tác giả và cộng đồng mã nguồn mở đã phát hành các mô hình sử dụng trong ứng dụng:

| Vai trò | Mô hình | Nguồn / Tác giả | Giấy phép |
|---|---|---|---|
| **OCR tiếng Nhật (Chính xác)** | Hayai OCR v2.7 Supernova | [JustANormalTinkerer/hayai-ocr-v2.7-supernova](https://huggingface.co/JustANormalTinkerer/hayai-ocr-v2.7-supernova) | `Apache 2.0` |
| **OCR tiếng Nhật (Tốc độ cao)** | Charspot Small | [muscgab/manga-ocr-charspot-small](https://huggingface.co/muscgab/manga-ocr-charspot-small) | Code: `Apache 2.0` · Weights: `CC BY-NC-SA 4.0` |
| **OCR tiếng Anh / Trung & chữ ngoài bóng** | PP-OCRv5 Mobile | [PaddlePaddle/PaddleOCR](https://github.com/PaddlePaddle/PaddleOCR) ([det](https://huggingface.co/PaddlePaddle/PP-OCRV5_mobile_det_safetensors) · [rec](https://huggingface.co/PaddlePaddle/PP-OCRv5_mobile_rec)) | `Apache 2.0` |
| **Tách nét chữ bóng thoại (Text Segmentation)** | `text_segment_fp16.onnx` | Tự phát triển · [Hugging Face](https://huggingface.co/trungnguyensun/PJ-MANGA-TRANSLATOR/tree/main/assets) | Riêng của dự án |
| **Xóa chữ / tái tạo nền (Inpainting)** | Hayai Inpaint Nano | [JustANormalTinkerer/hayai-inpaint-nano](https://huggingface.co/JustANormalTinkerer/hayai-inpaint-nano) | `Apache 2.0` *(huấn luyện trên `Manga109-s`)* |
| **Nhận diện khung tranh & bóng thoại** | YOLO26n-seg (`panel` / `bubble`) | Kiến trúc Ultralytics · [Hugging Face](https://huggingface.co/trungnguyensun/PJ-MANGA-TRANSLATOR/tree/main/assets) | `AGPL v3.0` (Ultralytics) |
| **Sửa lỗi OCR tiếng Anh** | OCR Corrector v2 | Tự phát triển · [Hugging Face](https://huggingface.co/trungnguyensun/PJ-MANGA-TRANSLATOR/tree/main/assets) | Riêng của dự án |
| **Dịch ngoại tuyến (tuỳ chọn)** | ML Kit Translation / Gemma 4 | Google ML Kit · LiteRT-LM | Theo điều khoản nhà phát hành |

---

## Hướng dẫn Build & Cài đặt (dành cho lập trình viên)

### Yêu cầu
- Android 12 (API 31) trở lên, thiết bị `arm64-v8a`
- Android Studio với JDK 17
- Khóa API tùy chọn cho các engine AI (Google Translate dùng được ngay không cần key)

### 1. Clone repo & tải model vào `app/src/main/assets/`

Các file model nhị phân và font thương mại đều được loại trừ qua `.gitignore`. Tải trọn bộ các gói model tại **[Hugging Face — trungnguyensun/PJ-MANGA-TRANSLATOR/assets](https://huggingface.co/trungnguyensun/PJ-MANGA-TRANSLATOR/tree/main/assets)** rồi đặt vào đúng thư mục trước khi build:

| Thư mục | Tệp | Chức năng |
|---|---|---|
| `yolo-detection/` | `panel_detection_yolo26n_seg_int8.onnx`, `bubble_detection_yolo26n_seg_v3_int8.onnx` | Nhận diện khung tranh & bóng thoại |
| `jp-ocr-accurate/` | `hayai_prefill_int8.onnx`, `hayai_decode_int8.onnx`, `hayai_onnx_config.json`, `pos_embedding.npy`, `tokenizer.json` | Hayai OCR v2.7 INT8 (JP) |
| `jp-ocr-fast/` | `charspot_small.onnx`, `charspot_vocab.json` | Charspot OCR (JP nhanh) |
| `en-cn-ocr/` | `ppocrv5_mobile_det.onnx`, `ppocrv5_mobile_rec.onnx`, `ppocrv5_dict.txt` | PP-OCRv5 Mobile (EN/CN & Final Sweep) |
| `en-ocr-corrector/` | `ocr_corrector_v2.onnx`, `corrector_v2_config.json` | Sửa lỗi OCR tiếng Anh (tùy chọn) |
| `inpaint/` | `text_segment_fp16.onnx`, `text_inpaint_fp16.onnx` | Tách nét chữ & Hayai Inpaint Nano |
| `fonts/` | *(tùy chọn `.ttf` / `.otf`)* | Có thể nhập font trực tiếp trong app |

### 2. Chạy unit test & build APK

Trên **Windows** (PowerShell):

```powershell
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug
adb install -r app\build\outputs\apk\debug\app-debug.apk
```

Trên **Linux / macOS**, mở dự án bằng Android Studio (hoặc tạo script `gradlew` bằng `gradle wrapper`).

Bản release đã bật sẵn R8 (`minifyEnabled true`, `shrinkResources true`). Hãy cấu hình `signingConfigs.release` riêng trước khi phát hành.

### 3. Cấu trúc mã nguồn chính

```text
app/src/main/java/com/mangatranslator/
├── App.kt / MainActivity.kt
├── bubble/      # YOLO26n-seg detector, BubbleType, nested filtering, border merge
├── inpaint/     # TextSegmenter, HayaiInpainter, BubbleInpaintPipeline, InpaintMaskOps, NightFilterCompensator
├── model/       # ErrorCode classification
├── ocr/         # OcrRouter, HayaiOcrEngine, CharspotOcrEngine, PaddleOcrEngine, CpuTopologyDetector
├── service/     # OverlayService, TranslationPipelineController, BubbleOverlayRenderer,
│                # BubbleMaskTypesetter, PipelineStateController, VnModeController, QuickPanel*
├── translate/   # TranslationRouter, AI/Google/ML Kit/Gemma 4 clients, TargetLanguage (59),
│                # TranslationPrompts, FanTranslationManager, WordReplacementManager
└── util/        # ApiKeyCrypto, ApiKeySanitizer/UsageTracker, AssetCopyUtils, BitmapUtils,
                 # BertOcrCorrector, TextValidator, UiStrings, WindowManagerExt
```

Xem thêm: **[Hướng dẫn sử dụng](docs/USER_GUIDE.md)** · **[Kiến trúc mã nguồn](docs/ARCHITECTURE.md)** · **[Mục lục tài liệu](docs/README.md)** · **[File mẫu bản dịch Fan](docs/samples/%5BSampleManga%5D%5B001%5D.xlsx)**.

---

## Giấy phép

Dự án này được phát hành theo giấy phép **GNU Affero General Public License v3.0**. Xem chi tiết tại [LICENSE](LICENSE).
