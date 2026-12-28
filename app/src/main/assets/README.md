# Assets Directory

Heavy ONNX models and commercial fonts are excluded from Git via `.gitignore`.
Download all required model packs from **[Hugging Face — trungnguyensun/PJ-MANGA-TRANSLATOR/assets](https://huggingface.co/trungnguyensun/PJ-MANGA-TRANSLATOR/tree/main/assets)** and place them in the following folders before building:

| Folder | Files | Purpose |
|---|---|---|
| `yolo-detection/` | `panel_detection_yolo26n_seg_int8.onnx`, `bubble_detection_yolo26n_seg_v3_int8.onnx` | Panel & speech bubble detection (YOLO26n-seg INT8) |
| `jp-ocr-accurate/` | `hayai_prefill_int8.onnx`, `hayai_decode_int8.onnx`, `hayai_onnx_config.json`, `pos_embedding.npy`, `tokenizer.json` | Japanese OCR — Hayai OCR v2.7 Supernova INT8 |
| `jp-ocr-fast/` | `charspot_small.onnx`, `charspot_vocab.json` | Japanese OCR — Charspot Small |
| `en-cn-ocr/` | `ppocrv5_mobile_det.onnx`, `ppocrv5_mobile_rec.onnx`, `ppocrv5_dict.txt` | English / Chinese OCR & Final Sweep (PP-OCRv5 Mobile) |
| `en-ocr-corrector/` | `ocr_corrector_v2.onnx`, `corrector_v2_config.json` | English OCR corrector v2 (optional) |
| `inpaint/` | `text_segment_fp16.onnx`, `text_inpaint_fp16.onnx` | Text stroke segmentation & Hayai Inpaint Nano |
| `fonts/` | *(optional `.ttf` / `.otf` files)* | Users can also import custom fonts directly in the app |

See model credits and licenses in the root [README.md](../../../../README.md#nguồn-mô-hình-ai-credits).
