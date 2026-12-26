package com.offline.pdfcompressor.engine

import java.io.ByteArrayOutputStream

internal class JpegInfo(val width: Int, val height: Int, val components: Int, val stripped: ByteArray)

/**
 * Reads a JPEG's header and removes its metadata (EXIF, thumbnails, colour profiles, comments).
 * A PDF viewer takes the colour space from the PDF, not from the JPEG, so nothing visible is lost.
 * Returns null if the file is damaged.
 */
internal fun readJpeg(data: ByteArray): JpegInfo? {
    fun u8(i: Int) = data[i].toInt() and 0xFF
    fun u16(i: Int) = (u8(i) shl 8) or u8(i + 1)
    if (data.size < 4 || u16(0) != 0xFFD8) return null

    val out = ByteArrayOutputStream(data.size)
    out.write(data, 0, 2)
    var width = 0
    var height = 0
    var components = 0
    var pos = 2
    while (pos + 4 <= data.size) {
        if (u8(pos) != 0xFF) return null
        val marker = u8(pos + 1)
        if (marker == 0xFF) { // padding
            pos++
            continue
        }
        val length = u16(pos + 2)
        val end = pos + 2 + length
        if (length < 2 || end > data.size) return null
        val isFrameHeader = marker in 0xC0..0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC
        if (isFrameHeader) {
            if (length < 8) return null
            height = u16(pos + 5)
            width = u16(pos + 7)
            components = u8(pos + 9)
        }
        if (marker == 0xDA) { // start of scan: the rest is image data
            if (width == 0 || height == 0) return null
            out.write(data, pos, data.size - pos)
            return JpegInfo(width, height, components, out.toByteArray())
        }
        // APP14 says how the colours are encoded, so it stays.
        val isMetadata = marker in 0xE1..0xEF && marker != 0xEE || marker == 0xFE
        if (!isMetadata) out.write(data, pos, end - pos)
        pos = end
    }
    return null
}
