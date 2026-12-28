# Manga Translator User Guide

**English** | [Tiếng Việt](USER_GUIDE.md)

Translate manga, comics, and Visual Novels directly on your Android screen through a lightweight overlay — no manual screenshots and no app switching.

> Related docs: [Home (README.en.md)](../README.en.md) · [Docs Index](README.md) · [Architecture Reference](ARCHITECTURE.en.md)

---

## 1. Installation & First-Time Permissions

When opening the app for the first time, grant all **3 permissions** in order:
1. **Notifications** *(Android 13+)* — keeps the background translation service running reliably.
2. **Display over other apps** — allows the floating button and translated overlays to render above your reader or browser.
3. **Screen capture** — captures only when you tap translate; images are processed completely on-device.

Once granted, the **floating button** appears on screen. Open any reader app or browser and start reading.

---

## 2. Floating Button Gestures

| Gesture | Action |
|---|---|
| **Single tap** | Translate full screen *(cancels if busy; exits Zone/VN mode if active)* |
| **Double tap** | Toggle **manual selection zone** mode |
| **Triple tap** | Quickly toggle **Visual Novel (VN)** mode |
| **Long press (~0.4 s)** | Open the **Quick Panel** |
| **Drag & drop** | Reposition the floating button (position is saved automatically) |

> **Clean reading tip:** After translation finishes, the floating button **automatically hides** so it never covers artwork. Tap anywhere on the overlay to dismiss the translation and bring the button back.  
> Pull down the top drag handle (or tap outside the sheet) to close the **Quick Panel**. Use the **VI / EN** toggle in the top-right corner of the Quick Panel to switch UI language.

---

## 3. Exploring the 4 Quick Panel Tabs

### `Translate` Tab — Languages & Translation Engines
- **Language bar:** Select source **`JP` / `EN` / `CN`** → choose target language (**59 languages**, searchable dropdown).
- **Translation engines (6 options):**
  - **Google Translate:** Works immediately with **no API key required**. Each language card includes inline **Download / Delete** buttons for offline packs.
  - **Gemini:** Recommended for natural dialogue, with **Streaming** (each bubble appears as soon as it is translated) and multi-key rotation.
  - **Groq / Cloudflare Workers AI / NVIDIA NIM:** Fast fallback AI providers.
  - **Gemma 4 Offline:** 100% on-device offline translation after downloading the model once.
- **Manage API Keys:** Add multiple keys, inspect failing keys, and check daily success/error counts (**auto-resets daily**).
- **Heavy Model / Thinking Mode:** Shown when supported by the selected engine to prioritize quality on complex dialogue.
- **Options:**
  - `Bubble Type Distinction`: Separates dialogue, inner thoughts, and floating/caption text for more natural tone.
  - `Word Replacements`: Automatically replaces character names or terms after translation.
  - `Streaming`: Displays each bubble progressively as soon as it completes (supported engines only).
  - `Cache`: Temporarily caches results for instant re-translation and quota savings.
  - `Clear Context History`: Clears previous page / VN conversation context when switching to a new series.
- **AI Tuning** *(collapsible)*: Adjust `Temperature` (default `0.30`; lower = more literal, higher = more natural/creative).

### `Scan` Tab — Detection & Visual Novel Mode
- **Scan Setup:**
  - `Reading Order`: **Manga** (right → left) or **Comic** (left → right).
  - `OCR Engine` *(shown when source is `JP`)*: **ONNX** (Hayai OCR — accuracy) or **Charspot** (speed).
- **Scan Zone:** Enable `Limit Scan Zone` → `Adjust scan zone` to ignore browser address bars or navigation bars. *(Cannot be used simultaneously with VN mode.)*
- **Visual Novel:**
  - Toggle `Enable VN Mode` and use `Setup VN Region` to lock the dialogue box (and optional speaker name box).
  - Under `VN Settings`: adjust `Font Size`, `Alignment`, enable `Real-time Auto-scan` (`0.5s` / `1s` / `2s` / `3s`), tap-to-advance options, and `EN Dual-OCR` *(when source is EN)*.
- **Advanced** *(collapsible)*:
  - `Grayscale`: Converts frames to grayscale before OCR (helpful for low-contrast colored pages).
  - `Final Sweep`: Runs a supplemental full-page pass to catch floating text missed by the bubble detector.
  - `OCR Test mode`: Shows only detected boxes, raw OCR output, and per-stage timing without sending text to translate — ideal for isolating OCR vs. translation issues.

### `Context` Tab — Pronouns & Fan Translations
- **Relations:**
  - Manage **`Characters`** (up to **16 characters**, selectable gender M/F).
  - Configure **`Pronouns / Address`** between character pairs using quick presets or custom text; inner-thought pronouns can be configured separately.
- **Fan Translation:**
  - Enable `Fan Translation` → tap `Add file` to import **`.xlsx` / `.xls`** scripts (e.g. `[Onepiece][001].xlsx`; sample file available at [[SampleManga][001].xlsx](samples/%5BSampleManga%5D%5B001%5D.xlsx)).
  - Toggle or delete individual active chapters; unmatched lines automatically fall back to AI translation.

### `Display` Tab — Fonts & Text Removal
- **Bubble Font:**
  - Configure **`Speech`** and **`Thought`** independently *(floating/narrative text shares `Thought`)*.
  - Open the font picker to select a font or tap **`+ Add font (.ttf / .otf)`** to import custom comic fonts from storage.
  - **Recommended fonts:** **`CCUrbanBarbarianGiant.ttf`** (dialogue) and **`000 FM Atlas.otf`** (thoughts / captions) — download and import them directly in the app.
  - Adjust **B** (bold), **I** (italic), and **Size (`-` / `+`)**.
- **Bubble Text Removal:**
  - `Complex bg`: Choose **`AI Inpaint`** (reconstructs screentones/gradients while preserving bubble borders) or **`Border Fill`** (classic solid fill with border).
  - `Mask expand` *(`0–12px`, shown for `AI Inpaint`)*: Increase slightly if thick original text outlines remain; the border-ink guard protects speech-bubble outlines automatically.
- **Night filter fix:** Keep **enabled** (default) when reading with a blue-light filter or screen dimmer to prevent darkened or brownish fill patches.

---

## 4. Tips for Best Results

- **Hitting AI rate limits or slow responses?** Add 2–3 free API keys (or add Groq/Cloudflare as backups) — the app automatically rotates keys and falls back on `429`/`503`.
- **Dark/muddy patches while reading at night?** Make sure `Night filter fix` is turned on in the **Display** tab.
- **Debugging a missed bubble?** Temporarily enable **OCR Test mode** (`Scan → Advanced`) to verify whether detection, OCR, or translation caused the issue.
- **Using custom comic fonts?** Save `.ttf` or `.otf` files to your phone, then open **Display → Bubble Font → `+ Add font (.ttf / .otf)`**.

---

## 5. Error Code Reference

| Code | Meaning | How to Fix |
|---|---|---|
| `E001` | Model still loading | Wait a few seconds and tap translate again |
| `E101` / `E102` | Screen capture failed / service stopped | Reopen the app and grant screen capture permission again |
| `E201` / `E202` | Detection failed / no text regions found | Check `Scan Zone` or try again on a clearer page |
| `E301` / `E302` | OCR initialization / execution error | Check available memory or switch OCR backend |
| `E303` / `E304` | No readable text / filtered out | Enable `OCR Test mode` to inspect raw OCR (bubbles `< 2` chars, punctuation-only, or credit lines are skipped) |
| `E400` | Invalid request | Check your model / language configuration |
| `E401` / `E403` | Missing or invalid API key | Open **Manage API Keys** to add/verify your key, or switch to Google Translate |
| `E429` | Rate limit / quota exceeded | Add backup keys, wait a few minutes, or switch engine |
| `E500` / `E505` | Translation failed / response parse error | Retry or switch to another engine |
| `E503` | Translation server overloaded | Wait briefly or switch to Groq / Google Translate |
| `E504` | Network timeout | Check Wi-Fi / mobile data, or use offline packs / Gemma 4 Offline |
