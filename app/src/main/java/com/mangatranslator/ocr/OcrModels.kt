package com.mangatranslator.ocr

enum class OcrQuality { GOOD, POOR, EMPTY }

data class OcrAttemptResult(
    val text: String,
    val quality: OcrQuality
)

data class PipelineResult(
    val text: String,
    val foundAt: String
)
