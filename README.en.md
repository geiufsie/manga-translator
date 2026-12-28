<div align="center">

![Manga Translator — Hero Banner](docs/images/en/hero-banner.jpg)

# Manga Translator

**Read foreign manga, comics, and Visual Novels naturally right on your Android screen.**  
*No app switching · No manual screenshots · Original artwork preserved*

[![Android 12+](https://img.shields.io/badge/Android-12%2B-3DDC84?logo=android&logoColor=white)](https://developer.android.com/about/versions/12)
[![Languages](https://img.shields.io/badge/Languages-59%20target%20languages-white)](#6-flexible-translation-engines--including-offline)
[![Offline](https://img.shields.io/badge/Mode-Offline%20Supported-4F46E5)](#6-flexible-translation-engines--including-offline)
[![License: AGPL v3](https://img.shields.io/badge/License-AGPL%20v3-blue.svg)](LICENSE)

[Tiếng Việt](README.md) | **English**

</div>

---

## Read naturally, like a finished scanlation

**Manga Translator** runs as a lightweight overlay on top of any reader app or browser. Tap the floating button and it automatically detects speech bubbles, erases original text cleanly, translates with context, and typesets the translation neatly inside each bubble.

Once translation completes, the **floating button automatically hides** so it never blocks the artwork — simply tap the screen to dismiss the overlay and bring the button back.

### Highlights

- **One-tap reading** — Translate directly inside browsers, comic readers, or local image viewers from **Japanese, English, and Chinese** into **59 target languages**.
- **Real-time streaming output** — With streaming-capable engines, each bubble appears as soon as it is translated instead of waiting for the full page.
- **Respects original artwork** — Automatically distinguishes flat backgrounds from screentones/gradients to pick the best removal method while preserving crisp bubble borders and line art.
- **Night-reading friendly** — Automatically detects blue-light / dimming overlays and compensates background colors to prevent muddy brown patches.
- **Deep yet clean customization** — Supports custom comic fonts (`.ttf` / `.otf`), character relationship & pronoun sheets, custom word replacement rules, `.xlsx` fan translation imports, and Visual Novel mode.

---

## Clean removal, balanced typesetting

Instead of slapping boxy white rectangles over artwork, Manga Translator removes only the original text strokes inside each bubble and **shapes translated lines to fit the actual bubble mask** — centered cleanly, sized consistently, and kept away from neighboring bubbles.

![Before and after translation and smart text removal](docs/images/en/before-after-inpaint.jpg)

- **Preserves bubble borders:** Flat bubbles (white, cream, gray, black, or solid colors) fill only the detected text mask, keeping original outlines razor sharp.
- **Handles complex backgrounds:** For screentones, gradients, or floating text over artwork, the app runs AI background reconstruction (or falls back to classic bordered fill if preferred).
- **Consistent sizing across the page:** Avoids giant text in short bubbles or unreadable micro-text in longer ones.
- **Tunable expansion:** Adjust text mask dilation (`0–12px`) right in the Display settings if a series has thick text outlines.

---

## Night reading without color mismatch

When reading with a blue-light filter or screen dimmer enabled, captured colors appear darker and warmer than usual. Without compensation, newly filled patches get dimmed a second time and stand out as dark brown blotches.

**Manga Translator** automatically detects night overlays and adjusts the inpaint fill color so translated bubbles blend seamlessly into the page — while keeping OCR accuracy smooth.

> The **Night filter fix** toggle is located under **Display → Bubble Text Removal** and is enabled by default.

---

## Real-world Benchmark

Measured directly on **Snapdragon 8s Gen 3** (`24069RA21C`, `1220×2712` screen, default AI inpainting `d=4px`):

![Real-world benchmark chart on Snapdragon 8s Gen 3](docs/images/en/benchmark-chart.png)

| Scenario | Detect | OCR | Inpaint | Render | Total |
|---|---:|---:|---:|---:|---:|
| 7 flat bubbles *(OCR Test)* | `0.22 s` | `1.39 s` | `0.25 s`* | `0.10 s` | **`2.02 s`** |
| 14 flat bubbles *(OCR Test)* | `0.19 s` | `2.58 s` | `0.34 s` | `0.12 s` | **`3.23 s`** |
| 22 flat bubbles *(OCR Test)* | `0.23 s` | `3.47 s` | `0.52 s` | `0.12 s` | **`4.38 s`** |
| 17 bubbles (1 complex bg*) | `0.24 s` | `3.25 s` | `1.53 s`* | `0.13 s` | **`5.19 s`** |
| **7 bubbles live translation (Gemini Streaming)** | `0.21 s` | — | `0.22 s` | *First bubble `~1.0 s`* | **`~3.00 s`** |

- **Chipset:** **Snapdragon 8s Gen 3**.
- **Local translation model (Gemma 4 Offline):** **`20 token/s`** (runs on-device with no Internet required).
- **Cold-start initialization:** `~1.53 s` to preload panel, bubble, and OCR models.
- **Flat bubble cleaning:** averages just **`17–20 ms` per bubble**, running in parallel with translation so it adds virtually zero wait time.

<sub>* First run includes one-time inpaint model loading (text segmentation `~44 ms`, complex background reconstruction `~0.6 s`).</sub>

---

## Minimalist control panel

All settings live inside a monochrome dark **Quick Panel** organized into 4 focused tabs: **Translate**, **Scan**, **Context**, and **Display**.

![Quick Panel showing all 4 tabs: Translate, Scan, Context, and Display](docs/images/en/quick-panel.png)

- **Translate:** Quickly switch source/target languages (searchable **59-language** menu), pick a translation engine, and monitor daily success/error counts.
- **Scan:** Limit the scan zone to ignore browser/navigation bars, adjust reading order, switch JP OCR engines, and run OCR Test mode.
- **Context:** Configure character names/pronouns, custom word replacement rules, import `.xlsx` fan translations, and manage Visual Novel settings.
- **Display:** Searchable font dropdown with live preview (supports importing external `.ttf` / `.otf` files), inpaint mode, mask expansion, and night filter fix.  
  *Recommended comic fonts:* **`CCUrbanBarbarianGiant.ttf`** (dialogue) and **`000 FM Atlas.otf`** (thoughts / captions) — download and import them directly in the app.

---

## 6 flexible translation engines — including Offline

Start immediately with Google Translate (**no API key required**), or add your own free/paid API keys for more natural, context-aware dialogue. When one engine hits a rate limit or error, the app automatically falls back to the next option.

| Engine | Best for | Notes |
|---|---|---|
| **Google Translate** | Instant use with zero setup | Works without an API key; includes inline download/delete buttons for per-language offline packs |
| **Gemini** | Natural dialogue & fast streaming | Supports multi-key rotation and progressive bubble streaming |
| **Groq** | Very fast responses | Uses personal API keys managed inside the app |
| **Cloudflare Workers AI** | Reliable edge fallback | Uses your Account ID and API Token |
| **NVIDIA NIM** | Large open-weight LLMs | Supports multi-key rotation |
| **Gemma 4 Offline** | Completely offline reading | Download the model once to translate 100% on-device |

---

## Get started in 3 steps

1. **Install & grant permissions:** Allow notifications, display over other apps, and screen capture.
2. **Choose languages & fonts:** Open the Quick Panel (long-press the floating button) to pick your language pair and import custom comic fonts (`CCUrbanBarbarianGiant.ttf` / `000 FM Atlas.otf` recommended).
3. **Tap to translate:** Open any manga page and tap the floating button — it auto-hides while reading; tap anywhere on the overlay to dismiss and bring it back.

---

## Privacy & Safety

- **On-device image processing:** Bubble detection, OCR, and text removal all happen locally on your phone — screenshots are never uploaded to external servers.
- **Minimal data sent:** Only extracted dialogue text is sent to the translation engine you choose (or kept 100% on-device with offline packs / Gemma 4 Offline).
- **Encrypted API keys:** Personal API keys are encrypted via `AndroidKeyStore` (AES-256-GCM) and excluded from Android cloud backups (`allowBackup="false"`, plus `backup_rules.xml` & `data_extraction_rules.xml`).

---

## Model Credits

Special thanks to the authors and open-source communities behind the models used in this project:

| Role | Model | Source / Author | License |
|---|---|---|---|
| **Japanese OCR (Accurate)** | Hayai OCR v2.7 Supernova | [JustANormalTinkerer/hayai-ocr-v2.7-supernova](https://huggingface.co/JustANormalTinkerer/hayai-ocr-v2.7-supernova) | `Apache 2.0` |
| **Japanese OCR (Fast)** | Charspot Small | [muscgab/manga-ocr-charspot-small](https://huggingface.co/muscgab/manga-ocr-charspot-small) | Code: `Apache 2.0` · Weights: `CC BY-NC-SA 4.0` |
| **EN / CN OCR & Final Sweep** | PP-OCRv5 Mobile | [PaddlePaddle/PaddleOCR](https://github.com/PaddlePaddle/PaddleOCR) ([det](https://huggingface.co/PaddlePaddle/PP-OCRV5_mobile_det_safetensors) · [rec](https://huggingface.co/PaddlePaddle/PP-OCRv5_mobile_rec)) | `Apache 2.0` |
| **Text Stroke Segmentation** | `text_segment_fp16.onnx` | Custom · [Hugging Face](https://huggingface.co/trungnguyensun/PJ-MANGA-TRANSLATOR/tree/main/assets) | Project License |
| **Inpainting / Background Reconstruction** | Hayai Inpaint Nano | [JustANormalTinkerer/hayai-inpaint-nano](https://huggingface.co/JustANormalTinkerer/hayai-inpaint-nano) | `Apache 2.0` *(trained on `Manga109-s`)* |
| **Panel & Bubble Detection** | YOLO26n-seg (`panel` / `bubble`) | Ultralytics Architecture · [Hugging Face](https://huggingface.co/trungnguyensun/PJ-MANGA-TRANSLATOR/tree/main/assets) | `AGPL v3.0` (Ultralytics) |
| **English OCR Corrector** | OCR Corrector v2 | Custom · [Hugging Face](https://huggingface.co/trungnguyensun/PJ-MANGA-TRANSLATOR/tree/main/assets) | Project License |
| **Offline Translation (Optional)** | ML Kit Translation / Gemma 4 | Google ML Kit · LiteRT-LM | Provider terms |

---

## Build & Install (for developers)

### Requirements
- Android 12 (API 31) or higher, `arm64-v8a` device
- Android Studio with JDK 17
- Optional API keys for AI engines (Google Translate works out of the box)

### 1. Clone repo & download models into `app/src/main/assets/`

Binary model packs and commercial fonts are excluded via `.gitignore`. Download all model packs from **[Hugging Face — trungnguyensun/PJ-MANGA-TRANSLATOR/assets](https://huggingface.co/trungnguyensun/PJ-MANGA-TRANSLATOR/tree/main/assets)** and place them into the folders below before building:

| Folder | Files | Purpose |
|---|---|---|
| `yolo-detection/` | `panel_detection_yolo26n_seg_int8.onnx`, `bubble_detection_yolo26n_seg_v3_int8.onnx` | Panel & speech bubble detection |
| `jp-ocr-accurate/` | `hayai_prefill_int8.onnx`, `hayai_decode_int8.onnx`, `hayai_onnx_config.json`, `pos_embedding.npy`, `tokenizer.json` | Hayai OCR v2.7 INT8 (JP) |
| `jp-ocr-fast/` | `charspot_small.onnx`, `charspot_vocab.json` | Charspot OCR (fast JP) |
| `en-cn-ocr/` | `ppocrv5_mobile_det.onnx`, `ppocrv5_mobile_rec.onnx`, `ppocrv5_dict.txt` | PP-OCRv5 Mobile (EN/CN & Final Sweep) |
| `en-ocr-corrector/` | `ocr_corrector_v2.onnx`, `corrector_v2_config.json` | English OCR corrector (optional) |
| `inpaint/` | `text_segment_fp16.onnx`, `text_inpaint_fp16.onnx` | Text stroke segmentation & Hayai Inpaint Nano |
| `fonts/` | *(optional `.ttf` / `.otf`)* | Recommended: `CCUrbanBarbarianGiant.ttf`, `000 FM Atlas.otf` (importable in-app) |

### 2. Run unit tests & build APK

On **Windows** (PowerShell):

```powershell
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug
adb install -r app\build\outputs\apk\debug\app-debug.apk
```

On **Linux / macOS**, open the project in Android Studio (or generate `gradlew` with `gradle wrapper`).

Release builds have R8 enabled (`minifyEnabled true`, `shrinkResources true`). Configure your own `signingConfigs.release` before distributing release builds.

---

## Documentation

- [User Guide](docs/USER_GUIDE.en.md) *([Tiếng Việt](docs/USER_GUIDE.md))*
- [Architecture & Code Reference](docs/ARCHITECTURE.en.md) *([Tiếng Việt](docs/ARCHITECTURE.md))*
- [Docs Index](docs/README.md) · [Sample Fan Translation XLSX](docs/samples/%5BSampleManga%5D%5B001%5D.xlsx)

---

## License

Released under the **GNU Affero General Public License v3.0**. See [LICENSE](LICENSE) for details.  
Note: bundled/optional `Charspot Small` weights are licensed under **`CC BY-NC-SA 4.0`** (non-commercial, attribution required).
