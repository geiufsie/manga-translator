# Tài liệu Kiến trúc & Chức năng Hàm (`PJ Manga`)

**Tiếng Việt** | [English](ARCHITECTURE.en.md)

Tài liệu mô tả cấu trúc package, class và hàm chính của ứng dụng **Manga Translator** (Android Kotlin, `com.mangatranslator`) sau khi kiểm tra, tinh gọn code và sửa lỗi.

---

## 1. Tổng quan luồng xử lý chính

```text
ScreenCaptureService (MediaProjection)
        │
        ▼
MangaVisionDetector (YOLO26n-seg Panel + Bubble)
        │
        ▼
OcrRouter ──► HayaiOcrEngine / CharspotOcrEngine (JP)
          └──► PaddleOcrEngine (EN / CN / Final Sweep)
        │
        ├──► (Song song) BubbleInpaintPipeline
        │         ├── Nền phẳng: TextSegmenter (ONNX FP16) + fill
        │         └── Nền phức tạp: HayaiInpainter (AI) hoặc Border Fill
        │
        └──► (Song song) TranslationRouter
                  └── Gemini / Groq / Cloudflare / NvidiaNim / Google (Web + ML Kit) / LocalGemma4
        │
        ▼
BubbleOverlayRenderer + BubbleOverlapResolver (vẽ overlay + xử lý đè nhau)
```

---

## 2. Package gốc (`com.mangatranslator`)

| File | Chức năng chính |
|---|---|
| `App.kt` | Khởi tạo lớp `Application`, cấu hình vòng đời toàn app. |
| `MainActivity.kt` | Entry point mở thẳng `BrowserActivity` theo mặc định; chỉ chạy luồng xin quyền `POST_NOTIFICATIONS` → `SYSTEM_ALERT_WINDOW` → `MediaProjection` → `OverlayService` khi được gọi với `EXTRA_START_OVERLAY = true` (từ trong trình duyệt hoặc `TranslatorTileService`). |

---

## 3. `bubble/` — Phát hiện & phân loại bóng thoại

| File | Class / Hàm chính | Mô tả |
|---|---|---|
| `BubbleModels.kt` | `BubbleType`, `BubbleDetection`, `VisionResult` | Định nghĩa loại bóng thoại (`DIALOGUE`, `NARRATIVE`, `THOUGHT`, `OUT`, ...) và dữ liệu bounding box + mask. |
| `MangaVisionDetector.kt` | `detect(...)`, `release()` | Chạy 2 model ONNX YOLO26n-seg (Panel & Bubble), xử lý NMS, trích xuất mask từng bóng thoại; dùng helper chung `copyAssetToFile`. |
| `NestedBubbleFilter.kt` | `filter(...)` | Lọc bỏ bóng thoại lồng nhau trùng lặp hoặc quá nhỏ nằm trọn trong bóng thoại khác. |
| `BubbleBorderMergeHelper.kt` | `merge(...)` | Gộp các vùng viền/bóng thoại bị tách rời do sát nhau. |
| `PanelMaskUtils.kt` | Các hàm thao tác mask panel | Hỗ trợ cắt/tính toán vùng panel để xác định thứ tự đọc chính xác. |

---

## 4. `inpaint/` — Xóa chữ gốc trên bóng thoại

| File | Class / Hàm chính | Mô tả |
|---|---|---|
| `BubbleInpaintPipeline.kt` | `processBubbles(src, bubbles, useHayaiForComplex, dilatePx)`, `recyclePatches(...)` | Điều phối xóa chữ song song: phân loại nền phẳng/phức tạp, gọi `TextSegmenter` và `HayaiInpainter` (hoặc border fill), tự recycle patch khi lỗi/hủy coroutine. |
| `TextSegmenter.kt` | `segment(...)`, `release()` | Model ONNX `text_segment_fp16.onnx` (384×384) tách pixel nét chữ trong bóng thoại; dùng `copyAssetToFile`. |
| `HayaiInpainter.kt` | `inpaint(...)`, `release()` | Model ONNX `text_inpaint_fp16.onnx` (512×512 ROI) tái tạo nền phức tạp; dùng `copyAssetToFile`. |
| `InpaintMaskOps.kt` | Các hàm giãn nở (dilate), làm mượt, gom cụm ROI | Thao tác hình thái học trên mask boolean trước khi inpaint. |

---

## 5. `model/` — Phân loại lỗi

| File | Class / Hàm chính | Mô tả |
|---|---|---|
| `ErrorCode.kt` | `enum class ErrorCode`, `fromThrowable(t)`, `fromHttpCode(...)` | Phân loại lỗi chuẩn hóa (`QUOTA_EXCEEDED`, `AUTH_FAILED`, `NETWORK_TIMEOUT`, `OCR_FAILED`, `DETECTOR_FAILED`, `CAPTURE_FAILED`, ...). Kiểm tra đúng stacktrace của `HayaiOcr`, `CharspotOcr`, `PaddleOcr`, `BertOcr`. |

---

## 6. `ocr/` — Nhận dạng chữ (OCR)

| File | Class / Hàm chính | Mô tả |
|---|---|---|
| `OcrModels.kt` | `SourceLanguage`, `OcrBackend`, `OcrEngineResult` | Enum ngôn ngữ nguồn (`JAPANESE`, `ENGLISH`, `CHINESE`) và backend OCR (`ONNX`, `CHARSPOT`). |
| `OcrRouter.kt` | `recognize(...)`, `releaseInactiveSessions()` | Điều hướng OCR theo `selectedLanguage` và `backend`; giải phóng session native không còn dùng để tiết kiệm RAM. |
| `HayaiOcrEngine.kt` | `recognize(...)`, `releaseSessions()` | Engine OCR tiếng Nhật mặc định (prefill + decode ONNX INT8). |
| `CharspotOcrEngine.kt` | `recognize(...)`, `releaseSessions()` | Engine OCR tiếng Nhật thay thế (Charspot). |
| `PaddleOcrEngine.kt` | `recognize(...)`, `detectTextBoxes(...)`, `releaseSessions()` | PP-OCRv5 Mobile (det + rec) dùng cho EN/CN và quét dòng text ngoài bóng thoại (Final Sweep). |
| `CpuTopologyDetector.kt` | `detect(...)` | Phát hiện cấu hình lõi CPU (big/LITTLE) để tối ưu số luồng ONNX Runtime. |

---

## 7. `translate/` — Dịch thuật & Quản lý ngữ cảnh

| File | Class / Hàm chính | Mô tả |
|---|---|---|
| `TranslationRouter.kt` | `translateBatch(...)`, `setSourceLanguage(...)`, `statsFor(...)` | Điều phối engine dịch đang chọn, fallback khi lỗi AI, quản lý cache & thống kê OK/lỗi từng engine. |
| `GeminiTranslateClient.kt` | `translateBatch(...)` | Client Gemini API hỗ trợ xoay vòng nhiều key. |
| `GroqTranslateClient.kt` | `translateBatch(...)` | Client Groq API (OpenAI-compatible). |
| `CloudflareTranslateClient.kt` | `translateBatch(...)` | Client Cloudflare Workers AI. |
| `NvidiaNimTranslateClient.kt` | `translateBatch(...)` | Client NVIDIA NIM API. |
| `OpenAiCompatTranslateClient.kt` | Lớp/helper chung OpenAI-compat | Parse & gọi HTTP theo chuẩn OpenAI Chat Completions. |
| `GoogleTranslateClient.kt` | `translateBatch(...)`, `checkMissingOfflineModels(...)`, `isDownloadingOfflineModel()`, `attachOfflineDownloadListener(...)`, `downloadOfflineModel(...)`, `deleteOfflineTargetModel(...)` | Gọi Google Translate web API; tự fallback sang `MlKitTranslateClient` khi offline hoặc bật `forceOffline`. |
| `MlKitTranslateClient.kt` | `getMissingModels(...)`, `isModelReady(...)`, `isDownloading(...)`, `attachDownloadListener(...)`, `downloadModel(...)`, `deleteModel(...)`, `translateBlocking(...)` | Dịch offline qua Google ML Kit. Dùng `downloadingListeners` map để nhiều callback UI cùng nhận trạng thái hoàn tất khi đóng/mở lại tab Dịch giữa chừng. |
| `LocalGemmaTranslateClient.kt` | `hasModel()`, `warmup()`, `translateBatch(...)` | Dịch offline on-device bằng LiteRT-LM Gemma 4 E2B. |
| `LocalGemmaModelDownloader.kt` | `startOrResumeDownload(...)`, `deleteInstalledModels()`, `normalizeDownloadUrl(...)`, `formatMb(...)` | Tải/resume và quản lý file model Gemma 4 cục bộ. |
| `TargetLanguage.kt` | `TargetLanguage` | Danh sách ngôn ngữ đích (code Google, ML Kit, tên hiển thị). |
| `TranslationPrompts.kt` | `formatBubbleLabel(...)`, system prompt builders | Xây dựng prompt dịch theo loại bóng thoại, cặp ngôn ngữ, quan hệ nhân vật và xưng hô. |
| `WordReplacementManager.kt` | `apply(...)`, lưu/nạp rule | Thay thế từ vựng/thuật ngữ sau khi dịch. |
| `FanTranslationManager.kt` | `getSeries()`, `getChapters(...)`, `loadChapter(...)`, `deleteChapter(...)` | Quản lý, nạp và tra cứu bản dịch fan theo bộ/chương. |

---

## 8. `service/` — Dịch vụ Overlay, Pipeline & Quick Panel

### 8.1 Core Service & Pipeline

| File | Class / Hàm chính | Mô tả |
|---|---|---|
| `OverlayService.kt` | `OverlayService`, `clearCachedMasks()`, `deduplicateBlocks(...)` | Foreground service quản lý toàn bộ trạng thái runtime, window overlay, controller con và dọn rác cache mask (`clearCachedMasks()`). |
| `OverlayServiceInit.kt` | `initializePipelineExt()`, `loadSettingsExt()`, `sourceLanguageFromPref(...)` | Extension tách riêng phần khởi tạo model/client và nạp `SharedPreferences`. |
| `TranslationPipelineController.kt` | `runPipeline(...)`, `runBubbleInpaint(...)` | Điều phối toàn bộ pipeline chụp → detect → OCR → inpaint song song dịch → render (bao gồm cả EN/JP OCR Test mode, giữ đúng `r.bubbleType`). |
| `PipelineStateController.kt` | `cleanup()`, `forceDestroy()`, quản lý overlay & `activeMaskBitmaps` | Quản lý thêm/gỡ overlay view trên `WindowManager` và recycle mask cũ tránh OOM. |
| `ScreenCaptureService.kt` | `captureFrame()` | Chụp màn hình từ `MediaProjection` + `VirtualDisplay`. |
| `TranslatorTileService.kt` | `requestUpdate(...)` | Quick Settings Tile trên thanh thông báo Android. |
| `OverlayNotificationManager.kt` | Xây dựng notification foreground | Hiển thị thông báo duy trì `OverlayService`. |

### 8.2 Render, Bố cục & Chế độ đặc biệt

| File | Class / Hàm chính | Mô tả |
|---|---|---|
| `BubbleOverlayRenderer.kt` | `spToPx(...)`, `calcFont(...)`, `buildLayouts(...)`, `renderOverlays(...)` | Tính cỡ chữ auto-fit (`spToPx(1f)` thay cho `scaledDensity` deprecated), quản lý typeface theo `BubbleType`, vẽ text & patch inpaint lên overlay. |
| `BubbleOverlapResolver.kt` | Giải xung đột bounding box | Di chuyển tối thiểu 4 hướng để các overlay không chồng lên nhau. |
| `BubbleTextLayoutHelper.kt` | `computeAutoMaxFontSp(...)`, `computeHarmonizedFontCap(...)` | Hàm thuần tính kích thước chữ tối ưu và đồng bộ cỡ chữ giữa các bóng thoại. |
| `DetectionSortUtils.kt` | Sắp xếp thứ tự đọc, hash khung hình | Gom nhóm theo panel và sắp xếp JP (phải→trái) / EN-CN (trái→phải). |
| `OcrPreprocessor.kt` | `tryAllPreprocessings(...)`, `postProcessJpOcr(...)`, `upscaleForOcr(...)` | Tiền xử lý ảnh crop trước khi đưa vào OCR (nguồn duy nhất của `upscaleForOcr`). |
| `VnModeController.kt` | Bật/tắt chế độ Visual Novel, loop realtime | Quản lý vùng quét VN riêng cho màn dọc/ngang và auto-retranslate. |
| `VnLayoutHelper.kt` | `isWideHorizontalBox(...)`, tính kích thước DBNet | Hỗ trợ box ngang rộng của Visual Novel. |
| `VnTextColor.kt` | Phân tích màu chữ VN | Xác định màu tương phản phù hợp khi vẽ chữ VN. |
| `DetectZoneController.kt` | Quản lý vùng quét tuỳ chỉnh | Lưu/rescale vùng detect khi xoay màn hình. |
| `SelectionModeController.kt` | Chế độ khoanh vùng thủ công | Cho phép nhấn đúp để chọn vùng dịch. |
| `FloatingButtonController.kt` | Nút nổi điều khiển | Quản lý vị trí, kéo thả và rescale khi xoay màn hình. |
| `DebugOverlayController.kt` | Overlay debug | Vẽ box panel/bubble và chỉ số phục vụ kiểm thử. |
| `FanImportController.kt` | `showFanImportDialogExt(...)` | Dialog overlay nhập file bản dịch fan. |
| `FilePickerActivity.kt` | Activity chọn file | Chọn file bản dịch/font từ bộ nhớ máy rồi trả về service. |
| `FontManager.kt` | Quản lý font tuỳ chỉnh (.ttf/.otf) | Nạp, cache và liệt kê typeface hệ thống & font người dùng thêm. |
| `OcrResult.kt` / `OverlayLayout.kt` | Data classes | Cấu trúc dữ liệu kết quả OCR và layout vẽ overlay. |

### 8.3 Hệ thống Quick Panel & Dropdown

| File | Class / Hàm chính | Mô tả |
|---|---|---|
| `QuickPanelController.kt` | `show()`, `dismiss()`, `dismissImmediate()`, `selectTab(...)` | Bottom sheet overlay 4 tab, xử lý IME bằng `SOFT_INPUT_ADJUST_NOTHING` + `WindowInsets.Type.ime()`. |
| `QuickPanelUiKit.kt` | `section`, `collapsibleSection`, `toggleRow`, `stepperWithHandle`, `dropdownSelectWithHandle`, `StepperHandle`, `DropdownHandle` | Bộ UI component phẳng cho Quick Panel; cung cấp handle có kiểu rõ ràng thay thế `getChildAt(...)`. |
| `QuickPanelLayoutHelper.kt` | `FONT_SIZES`, `fontLabel(...)`, `vnDetailSummary(...)`, `resolveTabSwipeTarget(...)`, `resolveGenderPairAfterToggle(...)` | Hằng số và hàm logic thuần dùng chung giữa các tab Quick Panel. |
| `QuickPanelScanTab.kt` | `buildScanTab()` | Tab Quét: chế độ Manga/VN, OCR backend, Detect Zone, cỡ chữ VN (`stepperWithHandle`), nâng cao & OCR Test mode. |
| `QuickPanelEngineTab.kt` | `buildEngineTab()` | Tab Dịch: chọn engine (`dropdownSelectWithHandle`), tải/xoá/attach callback ML Kit offline, quản lý Gemma 4 downloader (`bindGemmaDownloadActions`). |
| `QuickPanelSettingsTab.kt` | `buildSettingsTab(...)` | Tab Hiển thị: chọn font/cỡ chữ theo `BubbleType`, chế độ xoá chữ (Inpaint AI / Border Fill) và mở rộng mask (`stepperWithHandle`). |
| `QuickPanelContextTab.kt` | `buildContextTab(...)` | Tab Ngữ cảnh: điều hướng giữa Fan Translation, nhân vật/quan hệ và thay thế từ. |
| `QuickPanelFanTab.kt` | `buildFanTab()` | Sub-view Bản dịch Fan: bật/tắt, chọn series/chapter, nút xóa 2 lần có reset trạng thái & khóa đúng `armedChapter` khi đổi chương. |
| `QuickPanelRelTab.kt` | Quản lý quan hệ nhân vật | UI cấu hình giới tính và quan hệ xưng hô. |
| `QuickPanelApiManager.kt` | Quản lý API key | Giao diện thêm/xoá/kiểm tra API key theo provider. |
| `QuickPanelWordReplacementManager.kt` | Quản lý từ thay thế | UI thêm/sửa/xoá rule thay thế từ. |
| `LanguageDropdownMenu.kt` | Floating dropdown tìm kiếm ngôn ngữ đích | Menu nổi có tìm kiếm & xử lý IME inset. |
| `FontDropdownMenu.kt` | Floating dropdown tìm kiếm font | Menu nổi hiển thị preview typeface, tìm kiếm & `footerAction` thêm font. |

---

## 9. `util/` — Tiện ích dùng chung

| File | Class / Hàm chính | Mô tả |
|---|---|---|
| `AssetCopyUtils.kt` | `copyAssetToFile(context, assetName, preserveSubdirs, bufferSize, logTag)` | Copy model từ `assets/` sang `filesDir`, hỗ trợ giữ/làm phẳng thư mục con và kiểm tra đúng trường hợp `assetSize < 0`. |
| `BitmapUtils.kt` | `binarizeForOcr()`, `sharpenForOcr()`, `contrastStretch()`, `safeCrop()`, ... | Các hàm tiền xử lý ảnh bitmap an toàn. |
| `CropUtils.kt` | Cắt/kẹp toạ độ Rect | Đảm bảo vùng crop luôn hợp lệ trong biên ảnh. |
| `CoroutineSafety.kt` | Helper an toàn cho coroutine | Tiện ích bắt lỗi/bảo toàn cancellation. |
| `ApiKeySanitizer.kt` | Làm sạch API key | Loại bỏ khoảng trắng/ký tự không hợp lệ trong header. |
| `ApiKeyUsageTracker.kt` | Theo dõi cooldown/lỗi key | Chọn key ưu tiên khi xoay vòng. |
| `BertOcrCorrector.kt` | Sửa lỗi OCR hậu kỳ | Sửa các ký tự OCR nhầm lẫn thường gặp. |
| `TextValidator.kt` | `isValid(...)` | Lọc chuỗi rác/nhiễu sau OCR. |
| `UiStrings.kt` | Chuỗi song ngữ VI/EN | Cung cấp label động theo ngôn ngữ giao diện. |
| `WindowManagerExt.kt` | `safeAddView(...)` | Thao tác thêm/xoá view an toàn với `WindowManager`. |

---

## 10. `browser/` — Trình duyệt nhúng, Chống chặn & Reader Mode

| File | Class / Hàm chính | Mô tả |
|---|---|---|
| `BrowserNetworkConfig.kt` | `DohProvider`, `ProxyConfig`, `BrowserNetworkConfig` | Hàm thuần JVM cấu hình, validate URL DoH HTTPS, Proxy HTTP/SOCKS5, quyết định bypass DoH khi bật VPN (`shouldInterceptWithDoh`) và chuẩn hóa URL thanh địa chỉ. |
| `BrowserNetworkManager.kt` | `applySettings(...)`, `refreshVpnState(...)`, `interceptWebViewRequest(...)`, `flushCookies()`, `fetchBytes(...)`, `testConnectivity()` | Quản lý `OkHttp` + `DnsOverHttps` (có bootstrap IP), theo dõi VPN hệ thống (`TRANSPORT_VPN`) để tự nhường Chromium khi bật VPN, đồng bộ & flush `CookieManager`, và áp dụng Proxy lên `WebView` bằng `androidx.webkit.ProxyController` (log tag: `MTNetwork`). |
| `BrowserStorage.kt` | `normalizeBookmarkUrl`, `canonicalUrlKey`, `ensureDefaultBookmarks`, `addOrUpdateBookmark`, `toggleBookmark`, `removeBookmark`, `recordHistory`, `removeHistoryEntry`, `isInlineAutoTranslate`, `isAutoPretranslate`, `getReaderMode` | Lưu/sửa/xóa trang đã lưu (bookmark), seed mặc định 1 lần, tối đa 30 lịch sử gần đây và tùy chọn Dịch trực tiếp / Reader trong `SharedPreferences`. |
| `BrowserStartPageView.kt` | `BrowserStartPageView`, `showBookmarkEditorDialog(...)` | Trang mở đầu kiểu Chrome/Brave (ô tìm kiếm/URL, nút chuyển nhanh `Chế độ Overlay (Visual Novel)`, lưới tốc độ truy cập trang đã lưu có thêm/sửa/xóa, và lịch sử gần đây). |
| `BrowserAdBlocker.kt` | `interceptRequest(...)`, `shouldBlockUrl(...)`, `isAdRedirectUrl(...)`, `COSMETIC_HIDE_CSS_JS` | Bộ chặn quảng cáo/tracker kiểu Brave/Cốc Cốc: khớp domain/subdomain O(labels), chặn redirect clickjack, ẩn CSS an toàn và đếm số lượng đã chặn (hoạt động cả khi bật/tắt VPN, log tag: `MTAdBlock`). |
| `BrowserActivity.kt` | `BrowserActivity` | Trình duyệt 1 tab tối giản với Trang mở đầu mặc định, toolbar `[‹] [⌂] [Dịch] [URL] [⚙] [⋮]` (`Dịch` mặc định TẮT), banner lỗi mạng dạng thanh solid không đè chữ, chặn pop-up/redirect và Reader Mode trong `⋮` menu (log tag: `MTBrowser`). |
| `InlineWebTranslator.kt` | `InlineWebProtocol`, `InlineWebTranslator` | Thay ảnh `<img>` trực tiếp trên DOM theo ưu tiên viewport bằng URL ảo cùng origin `/__mt_translated__/<sha256>.jpg` phục vụ từ `ReaderTranslationCache` (tương thích CSP `'self'`, không base64 bloat), khôi phục ảnh gốc & `<picture><source>` khi tắt (log tag: `MTBrowser`). |
| `WebPageImageExtractor.kt` | `probePageCount(...)`, `extractChapter(...)`, `parseAndFilterCandidates(...)` | Script JS DOM tổng quát lọc `<img>` / lazy-load / `srcset` (fallback `<canvas>`), sắp thứ tự dọc & khử trùng lặp URL (log tag: `MTExtractor`). |
| `ReaderTranslationCache.kt` | `buildKey(...)`, `getFile(...)`, `putBytes(...)`, `evictIfNeeded()`, `clear()` | Cache đĩa LRU `150 MB` bằng khóa `SHA-256` theo URL + cấu hình dịch/render (log tag: `MTCache`). |
| `OffscreenBubbleRenderer.kt` | `render(srcBitmap, results, translations, fontConfig)` | Vẽ patch inpaint (hoặc nền phẳng có viền) và chữ auto-fit thẳng lên `Bitmap`, tái sử dụng `BubbleTextLayoutHelper` & `BubbleOverlapResolver` (log tag: `MTOffscreen`). |
| `PageTranslationEngine.kt` | `PageTranslationEngine`, `SharedPageTranslationEngine` | Pipeline AI độc lập không cần `OverlayService`, dùng chung instance & `Semaphore(1)` giữa `BrowserActivity` (dịch trực tiếp) và `ReaderActivity` để không nạp trùng model ONNX (log tag: `MTEngine`). |
| `ZoomableImageView.kt` | `ZoomableImageView` | `ImageView` hỗ trợ double-tap & pinch zoom (`1x–3.2x`), nhường sự kiện cuộn/lật cho `RecyclerView` / `ViewPager2` khi ở `1x`. |
| `ReaderActivity.kt` | `ReaderActivity` | Reader Mode hỗ trợ `Webtoon` (`RecyclerView`) và `Manga`/`Comic` (`ViewPager2`), chạm đổi Gốc ↔ Dịch, Auto Pre-translate `+2` trang kế và hủy job cũ khi nhảy trang (log tag: `MTReader`). |
| `BrowserSettingsSheet.kt` | `show(...)` | Bottom sheet cài đặt nội bộ dùng `QuickPanelUiKit` & chung `manga_translator_prefs` (nút chuyển Overlay mode tùy chọn, Ngôn ngữ, Engine, API key, Auto Pre-translate, Inpaint/Font, DoH/Proxy, xóa cache). |

### Logcat debugging tags

```powershell
adb logcat -s MTBrowser MTAdBlock MTReader MTNetwork MTExtractor MTCache MTOffscreen MTEngine
```

---

## 11. Kiểm thử

Chạy toàn bộ unit test và build debug APK:

```powershell
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug --console=plain
```
