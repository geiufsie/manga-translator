# Architecture & Code Reference (`PJ Manga`)

**English** | [Tiếng Việt](ARCHITECTURE.md)

Overview of packages, classes, and core functions in **Manga Translator** (Android Kotlin, `com.mangatranslator`).

> Related docs: [Home (README.en.md)](../README.en.md) · [Docs Index](README.md) · [User Guide](USER_GUIDE.en.md)

---

## 1. Main Pipeline Overview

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
        ├──► (Parallel) BubbleInpaintPipeline
        │         ├── Flat bg: TextSegmenter (ONNX FP16) + fill
        │         └── Complex bg: HayaiInpainter (AI) or Border Fill
        │
        └──► (Parallel) TranslationRouter
                  └── Gemini / Groq / Cloudflare / NvidiaNim / Google (Web + ML Kit) / LocalGemma4
        │
        ▼
BubbleOverlayRenderer + BubbleOverlapResolver (overlay rendering + overlap resolution)
```

---

## 2. Root Package (`com.mangatranslator`)

| File | Responsibility |
|---|---|
| `App.kt` | `Application` initialization and app-wide lifecycle configuration. |
| `MainActivity.kt` | Default launcher entry that opens `BrowserActivity` directly; runs the `POST_NOTIFICATIONS` → `SYSTEM_ALERT_WINDOW` → `MediaProjection` → `OverlayService` flow only when launched with `EXTRA_START_OVERLAY = true` (from the in-browser switcher or `TranslatorTileService`). |

---

## 3. `bubble/` — Panel & Bubble Detection

| File | Main Class / Functions | Description |
|---|---|---|
| `BubbleModels.kt` | `BubbleType`, `BubbleDetection`, `VisionResult` | Defines bubble categories (`DIALOGUE`, `NARRATIVE`, `THOUGHT`, `OUT`, ...) along with bounding box and mask data. |
| `MangaVisionDetector.kt` | `detect(...)`, `release()` | Runs two YOLO26n-seg ONNX models (Panel & Bubble), applies NMS, and extracts per-bubble masks; uses shared `copyAssetToFile`. |
| `NestedBubbleFilter.kt` | `filter(...)` | Removes duplicate or tiny nested bubbles completely enclosed inside larger ones. |
| `BubbleBorderMergeHelper.kt` | `merge(...)` | Merges closely split border/bubble fragments. |
| `PanelMaskUtils.kt` | Panel mask helpers | Crops/computes panel regions to determine accurate reading order. |

---

## 4. `inpaint/` — Original Text Removal

| File | Main Class / Functions | Description |
|---|---|---|
| `BubbleInpaintPipeline.kt` | `processBubbles(src, bubbles, useHayaiForComplex, dilatePx)`, `recyclePatches(...)` | Orchestrates parallel text removal: classifies flat vs. complex backgrounds, invokes `TextSegmenter` and `HayaiInpainter` (or border fill), and recycles patches safely on error/cancellation. |
| `TextSegmenter.kt` | `segment(...)`, `release()` | ONNX `text_segment_fp16.onnx` (384×384) model isolating text strokes inside bubbles; uses `copyAssetToFile`. |
| `HayaiInpainter.kt` | `inpaint(...)`, `release()` | ONNX `text_inpaint_fp16.onnx` (512×512 ROI) model reconstructing complex backgrounds; uses `copyAssetToFile`. |
| `InpaintMaskOps.kt` | Dilation, smoothing, ROI clustering, border-ink guard | Morphological operations on boolean masks prior to inpainting. |

---

## 5. `model/` — Error Classification

| File | Main Class / Functions | Description |
|---|---|---|
| `ErrorCode.kt` | `enum class ErrorCode`, `fromThrowable(t)`, `fromHttpCode(...)` | Normalized error classification (`QUOTA_EXCEEDED`, `AUTH_FAILED`, `NETWORK_TIMEOUT`, `OCR_FAILED`, `DETECTOR_FAILED`, `CAPTURE_FAILED`, ...), matching stack traces from `HayaiOcr`, `CharspotOcr`, `PaddleOcr`, and `BertOcr`. |

---

## 6. `ocr/` — Optical Character Recognition

| File | Main Class / Functions | Description |
|---|---|---|
| `OcrModels.kt` | `SourceLanguage`, `OcrBackend`, `OcrEngineResult` | Source language (`JAPANESE`, `ENGLISH`, `CHINESE`) and OCR backend (`ONNX`, `CHARSPOT`) enums. |
| `OcrRouter.kt` | `recognize(...)`, `releaseInactiveSessions()` | Routes OCR calls by `selectedLanguage` and `backend`; releases unused native sessions to save RAM. |
| `HayaiOcrEngine.kt` | `recognize(...)`, `releaseSessions()` | Default Japanese OCR engine (ONNX INT8 prefill + decode). |
| `CharspotOcrEngine.kt` | `recognize(...)`, `releaseSessions()` | Fast alternative Japanese OCR engine (Charspot). |
| `PaddleOcrEngine.kt` | `recognize(...)`, `detectTextBoxes(...)`, `releaseSessions()` | PP-OCRv5 Mobile (det + rec) for EN/CN OCR and floating-text Final Sweep. |
| `CpuTopologyDetector.kt` | `detect(...)` | Detects CPU big/LITTLE core layout to tune ONNX Runtime thread count. |

---

## 7. `translate/` — Translation & Context Management

| File | Main Class / Functions | Description |
|---|---|---|
| `TranslationRouter.kt` | `translateBatch(...)`, `setSourceLanguage(...)`, `statsFor(...)` | Coordinates the active engine, handles AI fallback, caching, and per-engine OK/error statistics. |
| `GeminiTranslateClient.kt` | `translateBatch(...)` | Gemini API client with multi-key rotation and streaming support. |
| `GroqTranslateClient.kt` | `translateBatch(...)` | Groq API client (OpenAI-compatible). |
| `CloudflareTranslateClient.kt` | `translateBatch(...)` | Cloudflare Workers AI client. |
| `NvidiaNimTranslateClient.kt` | `translateBatch(...)` | NVIDIA NIM API client. |
| `OpenAiCompatTranslateClient.kt` | Shared OpenAI-compatible helpers | HTTP invocation and parsing for OpenAI Chat Completions endpoints. |
| `GoogleTranslateClient.kt` | `translateBatch(...)`, `checkMissingOfflineModels(...)`, `isDownloadingOfflineModel()`, `attachOfflineDownloadListener(...)`, `downloadOfflineModel(...)`, `deleteOfflineTargetModel(...)` | Calls Google Translate web API; automatically falls back to `MlKitTranslateClient` when offline or `forceOffline` is enabled. |
| `MlKitTranslateClient.kt` | `getMissingModels(...)`, `isModelReady(...)`, `isDownloading(...)`, `attachDownloadListener(...)`, `downloadModel(...)`, `deleteModel(...)`, `translateBlocking(...)` | Offline translation via Google ML Kit. Uses a `downloadingListeners` map so multiple UI callbacks receive completion updates even when reopening the Translate tab mid-download. |
| `LocalGemmaTranslateClient.kt` | `hasModel()`, `warmup()`, `translateBatch(...)` | On-device offline translation powered by LiteRT-LM Gemma 4 E2B. |
| `LocalGemmaModelDownloader.kt` | `startOrResumeDownload(...)`, `deleteInstalledModels()`, `normalizeDownloadUrl(...)`, `formatMb(...)` | Downloads/resumes and manages local Gemma 4 model files. |
| `TargetLanguage.kt` | `TargetLanguage` | Supported target languages (Google codes, ML Kit codes, display names). |
| `TranslationPrompts.kt` | `formatBubbleLabel(...)`, system prompt builders | Builds translation prompts tailored by bubble type, language pair, character relationships, and pronouns. |
| `WordReplacementManager.kt` | `apply(...)`, persistence helpers | Applies post-translation word/term replacement rules. |
| `FanTranslationManager.kt` | `getSeries()`, `getChapters(...)`, `loadChapter(...)`, `deleteChapter(...)` | Loads, manages, and matches fan translation scripts by series/chapter. |

---

## 8. `service/` — Overlay Service, Pipeline & Quick Panel

### 8.1 Core Service & Pipeline

| File | Main Class / Functions | Description |
|---|---|---|
| `OverlayService.kt` | `OverlayService`, `clearCachedMasks()`, `deduplicateBlocks(...)` | Foreground service holding runtime state, overlay windows, child controllers, and mask cache cleanup (`clearCachedMasks()`). |
| `OverlayServiceInit.kt` | `initializePipelineExt()`, `loadSettingsExt()`, `sourceLanguageFromPref(...)` | Extension functions isolating model/client initialization and `SharedPreferences` loading. |
| `TranslationPipelineController.kt` | `runPipeline(...)`, `runBubbleInpaint(...)` | Drives the full capture → detect → OCR → parallel inpaint & translate → render pipeline (including EN/JP OCR Test mode while preserving `r.bubbleType`). |
| `PipelineStateController.kt` | `cleanup()`, `forceDestroy()`, overlay & `activeMaskBitmaps` management | Adds/removes overlay views on `WindowManager` and recycles stale masks to avoid OOM. |
| `ScreenCaptureService.kt` | `captureFrame()` | Captures screen frames via `MediaProjection` + `VirtualDisplay`. |
| `TranslatorTileService.kt` | `requestUpdate(...)` | Android Quick Settings Tile integration. |
| `OverlayNotificationManager.kt` | Foreground notification builder | Builds the persistent notification keeping `OverlayService` alive. |

### 8.2 Rendering, Layout & Special Modes

| File | Main Class / Functions | Description |
|---|---|---|
| `BubbleOverlayRenderer.kt` | `spToPx(...)`, `calcFont(...)`, `buildLayouts(...)`, `renderOverlays(...)` | Auto-fit font sizing (`spToPx(1f)` instead of deprecated `scaledDensity`), per-`BubbleType` typefaces, and rendering text + inpaint patches onto overlays. |
| `BubbleOverlapResolver.kt` | Bounding-box conflict resolver | Minimal 4-direction shifting so translated overlays do not overlap. |
| `BubbleTextLayoutHelper.kt` | `computeAutoMaxFontSp(...)`, `computeHarmonizedFontCap(...)` | Pure helpers computing optimal and page-harmonized font sizes. |
| `DetectionSortUtils.kt` | Reading-order sorting & frame hashing | Groups bubbles by panel and sorts JP (right → left) / EN-CN (left → right). |
| `OcrPreprocessor.kt` | `tryAllPreprocessings(...)`, `postProcessJpOcr(...)`, `upscaleForOcr(...)` | Crop preprocessing before OCR (single source of truth for `upscaleForOcr`). |
| `VnModeController.kt` | Visual Novel toggle & real-time loop | Manages separate portrait/landscape VN scan boxes and auto-retranslation. |
| `VnLayoutHelper.kt` | `isWideHorizontalBox(...)`, DBNet sizing | Supports wide horizontal Visual Novel dialogue boxes. |
| `VnTextColor.kt` | VN text color analyzer | Picks high-contrast text color for VN overlays. |
| `DetectZoneController.kt` | Custom scan zone manager | Persists/rescales scan zones across screen rotations. |
| `SelectionModeController.kt` | Manual selection zone mode | Double-tap region selection for targeted translation. |
| `FloatingButtonController.kt` | Floating action button | Manages position, dragging, auto-hide/restore, and rotation rescaling. |
| `DebugOverlayController.kt` | Debug overlay | Draws panel/bubble boxes and timing metrics for testing. |
| `FanImportController.kt` | `showFanImportDialogExt(...)` | Overlay dialog for importing fan translation spreadsheets. |
| `FilePickerActivity.kt` | File picker activity | Picks translation/font files from device storage and returns them to the service. |
| `FontManager.kt` | Custom `.ttf` / `.otf` font manager | Loads, caches, and lists system and user-imported typefaces. |
| `OcrResult.kt` / `OverlayLayout.kt` | Data classes | Data structures for OCR output and overlay layout definitions. |

### 8.3 Quick Panel & Dropdown Menus

| File | Main Class / Functions | Description |
|---|---|---|
| `QuickPanelController.kt` | `show()`, `dismiss()`, `dismissImmediate()`, `selectTab(...)` | 4-tab bottom-sheet overlay handling IME via `SOFT_INPUT_ADJUST_NOTHING` + `WindowInsets.Type.ime()`. |
| `QuickPanelUiKit.kt` | `section`, `collapsibleSection`, `toggleRow`, `stepperWithHandle`, `dropdownSelectWithHandle`, `StepperHandle`, `DropdownHandle` | Flat UI components for Quick Panel using typed handles instead of `getChildAt(...)`. |
| `QuickPanelLayoutHelper.kt` | `FONT_SIZES`, `fontLabel(...)`, `vnDetailSummary(...)`, `resolveTabSwipeTarget(...)`, `resolveGenderPairAfterToggle(...)` | Shared constants and pure UI helper functions across Quick Panel tabs. |
| `QuickPanelScanTab.kt` | `buildScanTab()` | Scan tab: Manga/VN mode, OCR backend, Scan Zone, VN font size (`stepperWithHandle`), advanced toggles, and OCR Test mode. |
| `QuickPanelEngineTab.kt` | `buildEngineTab()` | Translate tab: engine selector (`dropdownSelectWithHandle`), ML Kit offline pack download/delete/callback hooks, and Gemma 4 downloader (`bindGemmaDownloadActions`). |
| `QuickPanelSettingsTab.kt` | `buildSettingsTab(...)` | Display tab: font/size controls per `BubbleType`, text removal mode (`AI Inpaint` / `Border Fill`), and mask expansion (`stepperWithHandle`). |
| `QuickPanelContextTab.kt` | `buildContextTab(...)` | Context tab: navigation between Fan Translation, characters/relations, and word replacements. |
| `QuickPanelFanTab.kt` | `buildFanTab()` | Fan Translation sub-view: toggle, series/chapter selection, and two-step delete button with state reset (`armedChapter`). |
| `QuickPanelRelTab.kt` | Character relations editor | UI for managing genders and pronoun/address rules. |
| `QuickPanelApiManager.kt` | API key manager | Add, delete, and inspect API keys per provider. |
| `QuickPanelWordReplacementManager.kt` | Word replacement editor | Add, edit, and delete post-translation replacement rules. |
| `LanguageDropdownMenu.kt` | Searchable target-language dropdown | Floating menu with live search and IME inset handling. |
| `FontDropdownMenu.kt` | Searchable font dropdown | Floating menu with typeface previews, search, and `footerAction` to import fonts. |

---

## 9. `util/` — Shared Utilities

| File | Main Class / Functions | Description |
|---|---|---|
| `AssetCopyUtils.kt` | `copyAssetToFile(context, assetName, preserveSubdirs, bufferSize, logTag)` | Copies model assets from `assets/` to `filesDir` with optional subdirectory preservation and proper `assetSize < 0` handling. |
| `BitmapUtils.kt` | `binarizeForOcr()`, `sharpenForOcr()`, `contrastStretch()`, `safeCrop()`, ... | Safe bitmap preprocessing helpers. |
| `CropUtils.kt` | Rect clamping/cropping | Ensures crop regions stay within image bounds. |
| `CoroutineSafety.kt` | Coroutine safety helpers | Error handling helpers that preserve coroutine cancellation. |
| `ApiKeySanitizer.kt` | API key sanitization | Strips whitespace and invalid header characters. |
| `ApiKeyUsageTracker.kt` | Cooldown/error tracking | Picks preferred keys during rotation. |
| `BertOcrCorrector.kt` | Post-OCR corrector | Fixes common OCR character confusions. |
| `TextValidator.kt` | `isValid(...)` | Filters noisy/invalid OCR strings. |
| `UiStrings.kt` | Bilingual VI/EN strings | Supplies dynamic labels for the active UI language. |
| `WindowManagerExt.kt` | `safeAddView(...)` | Safe `WindowManager` add/remove helpers. |

---

## 10. `browser/` — Embedded Browser, Anti-Blocking & Reader Mode

| File | Main Class / Functions | Description |
|---|---|---|
| `BrowserNetworkConfig.kt` | `DohProvider`, `ProxyConfig`, `BrowserNetworkConfig` | Pure-JVM config, HTTPS DoH URL validation, HTTP/SOCKS5 proxy rules, VPN DoH-bypass decision (`shouldInterceptWithDoh`), and address-bar normalization. |
| `BrowserNetworkManager.kt` | `applySettings(...)`, `refreshVpnState(...)`, `interceptWebViewRequest(...)`, `flushCookies()`, `fetchBytes(...)`, `testConnectivity()` | Manages `OkHttp` + `DnsOverHttps` (with direct bootstrap IPs), monitors system VPN (`TRANSPORT_VPN`) to yield back to native Chromium, syncs/flushes `CookieManager`, and routes `WebView` proxy via `androidx.webkit.ProxyController` (log tag: `MTNetwork`). |
| `BrowserStorage.kt` | `normalizeBookmarkUrl`, `canonicalUrlKey`, `ensureDefaultBookmarks`, `addOrUpdateBookmark`, `toggleBookmark`, `removeBookmark`, `recordHistory`, `removeHistoryEntry`, `isInlineAutoTranslate`, `isAutoPretranslate`, `getReaderMode` | Persists saved sites (add/edit/delete with URL validation & one-time default seeding), last 30 history entries, inline web translate toggle, and Reader Mode preferences in `SharedPreferences`. |
| `BrowserStartPageView.kt` | `BrowserStartPageView`, `showBookmarkEditorDialog(...)` | Chrome/Brave-style monochrome dark Start Page with search/URL pill bar, quick `Overlay mode (Visual Novel)` card, speed-dial saved sites grid (add/edit/delete), and compact recent history list. |
| `BrowserAdBlocker.kt` | `interceptRequest(...)`, `shouldBlockUrl(...)`, `isAdRedirectUrl(...)`, `COSMETIC_HIDE_CSS_JS` | Brave/Cốc Cốc-style built-in ad & tracker blocker: O(labels) domain/subdomain matching, clickjack redirect blocking, conservative cosmetic CSS injection, and per-page/total counters (works with VPN ON/OFF, log tag: `MTAdBlock`). |
| `BrowserActivity.kt` | `BrowserActivity` | Simplified 1-tab browser launching to the Start Page with toolbar `[‹] [⌂] [Dịch] [URL] [⚙] [⋮]` (`Dịch` defaults OFF), solid non-overlapping network error strip, popup/redirect blocking, and Reader Mode inside `⋮` menu (log tag: `MTBrowser`). |
| `InlineWebTranslator.kt` | `InlineWebProtocol`, `InlineWebTranslator` | Viewport-prioritized in-place `<img>` replacement using same-origin virtual URLs `/__mt_translated__/<sha256>.jpg` served from `ReaderTranslationCache` (CSP `'self'` friendly, no base64 bloat) with clean restoration including `<picture><source>` (log tag: `MTBrowser`). |
| `WebPageImageExtractor.kt` | `probePageCount(...)`, `extractChapter(...)`, `parseAndFilterCandidates(...)` | Generic JS DOM extractor supporting `<img>`, lazy-load attributes, `srcset`, and `<canvas>` fallback with dedup and vertical sorting (log tag: `MTExtractor`). |
| `ReaderTranslationCache.kt` | `buildKey(...)`, `getFile(...)`, `putBytes(...)`, `evictIfNeeded()`, `clear()` | `150 MB` disk LRU cache keyed by `SHA-256` of image URL + translation/render config (log tag: `MTCache`). |
| `OffscreenBubbleRenderer.kt` | `render(srcBitmap, results, translations, fontConfig)` | Offscreen `Bitmap` renderer reusing `BubbleTextLayoutHelper` and `BubbleOverlapResolver` without `WindowManager` overlays (log tag: `MTOffscreen`). |
| `PageTranslationEngine.kt` | `PageTranslationEngine`, `SharedPageTranslationEngine` | Standalone AI pipeline holder with single-flight `Semaphore(1)` shared across `BrowserActivity` (inline mode) and `ReaderActivity` so ONNX models are never loaded twice (log tag: `MTEngine`). |
| `ZoomableImageView.kt` | `ZoomableImageView` | Pinch/double-tap zoom (`1x–3.2x`) cooperating cleanly with parent `RecyclerView` / `ViewPager2`. |
| `ReaderActivity.kt` | `ReaderActivity` | Native Reader Mode supporting `Webtoon` (`RecyclerView`) and `Manga`/`Comic` (`ViewPager2`), tap-to-toggle Original/Translated, and `+2` page background pre-translate (log tag: `MTReader`). |
| `BrowserSettingsSheet.kt` | `show(...)` | In-Activity settings sheet reusing `QuickPanelUiKit` and shared `manga_translator_prefs` (optional Overlay mode switcher, languages, engine, API keys, pre-translate, inpaint/fonts, DoH/Proxy, cache clearing). |

### Logcat Debugging Tags

```powershell
adb logcat -s MTBrowser MTAdBlock MTReader MTNetwork MTExtractor MTCache MTOffscreen MTEngine
```

---

## 11. Testing

Run all unit tests and build a debug APK:

```powershell
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug --console=plain
```
