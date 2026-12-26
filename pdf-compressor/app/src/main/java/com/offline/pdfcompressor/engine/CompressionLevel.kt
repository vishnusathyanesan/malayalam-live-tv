package com.offline.pdfcompressor.engine

/** How hard images are squeezed. Text and vector graphics are never degraded. */
enum class CompressionLevel(val dpi: Int, val jpegQuality: Int) {
    LIGHT(dpi = 220, jpegQuality = 82),
    BALANCED(dpi = 150, jpegQuality = 65),
    STRONG(dpi = 100, jpegQuality = 45),
}
