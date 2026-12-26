package com.offline.pdfcompressor.engine

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSBase
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSStream
import com.tom_roush.pdfbox.cos.COSString
import com.tom_roush.pdfbox.pdmodel.common.PDStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import kotlin.math.ceil

/**
 * Re-encodes one image in place, and only if that makes it clearly smaller. Kinds that Android
 * cannot decode faithfully (CMYK, JPEG 2000) or that are already compact (black-and-white scans)
 * are left exactly as they are.
 */
internal class ImageCompressor(
    private val level: CompressionLevel,
    private val placements: ImagePlacements,
    /** Masks used by several images, which may be drawn at different sizes: these are kept. */
    private val sharedMasks: Set<COSStream>,
) {
    fun compress(image: COSStream) {
        try {
            val drawn = placements[image]
            compressColours(image, drawn)
            (image.getDictionaryObject(COSName.SMASK) as? COSStream)
                ?.takeIf { it !in sharedMasks }
                ?.let { compressMask(it, drawn) }
        } catch (e: OutOfMemoryError) {
            // Too large for this phone: this image keeps its original data.
        } catch (e: Exception) {
            // Damaged or unusual image: likewise.
        }
    }

    private fun compressColours(image: COSStream, drawn: DrawnSize?) {
        if (image.getBoolean(COSName.IMAGE_MASK, false)) return
        if (image.containsKey(COSName.DECODE)) return
        // A colour-key mask matches exact pixel values, which JPEG does not keep.
        if (image.getDictionaryObject(COSName.MASK) is COSArray) return
        // "Matte" means the colours were pre-multiplied with a mask of the same dimensions.
        val mask = image.getDictionaryObject(COSName.SMASK) as? COSStream
        if (mask?.containsKey(COSName.getPDFName("Matte")) == true) return

        val colours = Colours.of(image.getDictionaryObject(COSName.COLORSPACE)) ?: return
        val filters = image.filterNames()
        val oldSize = image.rawLength()
        val encoded: ByteArray
        val width: Int
        val height: Int

        if (filters.lastOrNull() == COSName.DCT_DECODE) {
            if (image.containsKey(COSName.DECODE_PARMS)) return
            if (oldSize > MAX_JPEG_BYTES) return
            val data = PDStream(image).createInputStream(listOf(COSName.DCT_DECODE.name)).use { it.readBytes() }
            val jpeg = readJpeg(data) ?: return
            if (colours.palette != null || jpeg.components != colours.channels) return

            val (targetWidth, targetHeight) = targetSize(jpeg.width, jpeg.height, drawn)
            val bitmap = decodeJpeg(jpeg, targetWidth, targetHeight) ?: return
            width = bitmap.width
            height = bitmap.height
            encoded = bitmap.toJpeg()
            if (encoded.size >= oldSize * WORTHWHILE) {
                // Not worth another lossy pass, but dropping the metadata is free.
                if (filters.size == 1 && jpeg.stripped.size < oldSize) image.replaceData(jpeg.stripped, COSName.DCT_DECODE)
                return
            }
        } else {
            if (filters.any { it in UNSUPPORTED }) return
            val bits = image.getInt(COSName.BITS_PER_COMPONENT)
            if (bits != 8 && !(colours.palette != null && (bits == 2 || bits == 4))) return
            val w = image.getInt(COSName.WIDTH)
            val h = image.getInt(COSName.HEIGHT)
            if (w <= 0 || h <= 0 || w.toLong() * h < MIN_PIXELS) return

            val (targetWidth, targetHeight) = targetSize(w, h, drawn)
            val pixels = image.createInputStream().use {
                readScaled(it, w, h, bits, colours, targetWidth, targetHeight)
            } ?: return
            val bitmap = Bitmap.createBitmap(pixels, targetWidth, targetHeight, Bitmap.Config.ARGB_8888)
            width = targetWidth
            height = targetHeight
            encoded = bitmap.toJpeg()
            if (encoded.size >= oldSize * WORTHWHILE) return
            image.removeItem(COSName.DECODE_PARMS)
        }

        image.replaceData(encoded, COSName.DCT_DECODE)
        image.setInt(COSName.WIDTH, width)
        image.setInt(COSName.HEIGHT, height)
        image.setInt(COSName.BITS_PER_COMPONENT, 8)
        // Android always writes three-channel JPEGs, so greyscale images become RGB.
        image.setItem(COSName.COLORSPACE, colours.rgbSpace)
        image.removeItem(COSName.METADATA)
    }

    /** Transparency masks are scaled down but stay lossless, so edges do not get halos. */
    private fun compressMask(mask: COSStream, drawn: DrawnSize?) {
        if (mask.containsKey(COSName.DECODE) || mask.containsKey(COSName.getPDFName("Matte"))) return
        if (mask.getInt(COSName.BITS_PER_COMPONENT) != 8) return
        if (mask.filterNames().any { it in UNSUPPORTED || it == COSName.DCT_DECODE }) return
        val w = mask.getInt(COSName.WIDTH)
        val h = mask.getInt(COSName.HEIGHT)
        if (w <= 0 || h <= 0) return
        val (targetWidth, targetHeight) = targetSize(w, h, drawn)
        if (targetWidth == w && targetHeight == h) return

        val pixels = mask.createInputStream().use {
            readScaled(it, w, h, 8, Colours(1, null, COSName.DEVICEGRAY), targetWidth, targetHeight)
        } ?: return
        val data = deflate(ByteArray(pixels.size) { pixels[it].toByte() })
        if (data.size >= mask.rawLength()) return
        mask.removeItem(COSName.DECODE_PARMS)
        mask.replaceData(data, COSName.FLATE_DECODE)
        mask.setInt(COSName.WIDTH, targetWidth)
        mask.setInt(COSName.HEIGHT, targetHeight)
    }

    /** The size that gives the level's resolution where the image is drawn largest; never bigger. */
    private fun targetSize(width: Int, height: Int, drawn: DrawnSize?): Pair<Int, Int> {
        if (drawn == null || drawn.width <= 0f || drawn.height <= 0f) return width to height
        val wanted = maxOf(
            drawn.width / 72f * level.dpi / width,
            drawn.height / 72f * level.dpi / height,
        )
        // Shrinking by a few percent only blurs.
        if (wanted > 0.87f) return width to height
        return ceil(width * wanted).toInt().coerceIn(1, width) to
            ceil(height * wanted).toInt().coerceIn(1, height)
    }

    private fun decodeJpeg(jpeg: JpegInfo, targetWidth: Int, targetHeight: Int): Bitmap? {
        val options = BitmapFactory.Options().apply {
            inScaled = false
            inSampleSize = 1
            while (jpeg.width / (inSampleSize * 2) >= targetWidth && jpeg.height / (inSampleSize * 2) >= targetHeight) {
                inSampleSize *= 2
            }
        }
        val bitmap = BitmapFactory.decodeByteArray(jpeg.stripped, 0, jpeg.stripped.size, options) ?: return null
        if (bitmap.width <= targetWidth && bitmap.height <= targetHeight) return bitmap
        val scaled = Bitmap.createScaledBitmap(bitmap, targetWidth, targetHeight, true)
        if (scaled !== bitmap) bitmap.recycle()
        return scaled
    }

    private fun Bitmap.toJpeg(): ByteArray {
        val out = ByteArrayOutputStream()
        check(compress(Bitmap.CompressFormat.JPEG, level.jpegQuality, out)) { "JPEG encoding failed" }
        recycle()
        val data = out.toByteArray()
        // Android adds a colour profile to every file, which adds up with many small images.
        return readJpeg(data)?.stripped ?: data
    }

    private companion object {
        const val WORTHWHILE = 0.9
        const val MIN_PIXELS = 32 * 32
        const val MAX_JPEG_BYTES = 64L * 1024 * 1024
        val UNSUPPORTED = setOf(COSName.JPX_DECODE, COSName.JBIG2_DECODE, COSName.CCITTFAX_DECODE)
    }
}

/** How an image's samples turn into RGB. [palette] holds 0xRRGGBB values for indexed images. */
internal class Colours(val channels: Int, val palette: IntArray?, val rgbSpace: COSBase) {
    companion object {
        private val INDEXED = setOf("Indexed", "I")

        /** Null for colour spaces that are not plain grey or RGB, such as CMYK and spot colours. */
        fun of(space: COSBase?): Colours? {
            val array = space as? COSArray
            val name = (space as? COSName ?: array?.getObject(0) as? COSName)?.name
            return when (name) {
                "DeviceRGB", "RGB", "CalRGB" -> Colours(3, null, space!!)
                "DeviceGray", "G", "CalGray" -> Colours(1, null, COSName.DEVICERGB)
                "ICCBased" -> when ((array?.getObject(1) as? COSDictionary)?.getInt(COSName.N)) {
                    3 -> Colours(3, null, space!!)
                    1 -> Colours(1, null, COSName.DEVICERGB)
                    else -> null
                }
                in INDEXED -> {
                    val base = of(array?.getObject(1)) ?: return null
                    if (base.palette != null) return null
                    val table = when (val lookup = array?.getObject(3)) {
                        is COSString -> lookup.bytes
                        is COSStream -> lookup.createInputStream().use { it.readBytes() }
                        else -> return null
                    }
                    val palette = IntArray(table.size / base.channels) { i ->
                        fun at(c: Int) = table[i * base.channels + c].toInt() and 0xFF
                        if (base.channels == 1) at(0) * 0x010101 else (at(0) shl 16) or (at(1) shl 8) or at(2)
                    }
                    Colours(1, palette, base.rgbSpace)
                }
                else -> null
            }
        }
    }
}

/**
 * Reads uncompressed samples row by row, averaging them down to the target size on the way, so a
 * huge image never has to fit in memory. Returns ARGB pixels, or null if data is missing.
 */
internal fun readScaled(
    input: InputStream, width: Int, height: Int, bits: Int, colours: Colours,
    targetWidth: Int, targetHeight: Int,
): IntArray? {
    val row = ByteArray(((width.toLong() * colours.channels * bits + 7) / 8).toInt())
    val pixels = IntArray(Math.multiplyExact(targetWidth, targetHeight))
    val sums = Array(4) { IntArray(targetWidth) } // red, green, blue, number of samples
    val columns = IntArray(width) { (it.toLong() * targetWidth / width).toInt() }
    val (reds, greens, blues, counts) = sums
    val maxSample = (1 shl bits) - 1

    for (y in 0 until height) {
        var filled = 0
        while (filled < row.size) {
            val read = input.read(row, filled, row.size - filled)
            if (read < 0) return null
            filled += read
        }
        for (x in 0 until width) {
            val rgb = when {
                colours.palette != null -> {
                    val bit = x * bits
                    val sample = (row[bit shr 3].toInt() and 0xFF) shr (8 - bits - (bit and 7)) and maxSample
                    colours.palette.getOrElse(sample) { 0 }
                }
                colours.channels == 1 -> (row[x].toInt() and 0xFF) * 0x010101
                else -> ((row[x * 3].toInt() and 0xFF) shl 16) or
                    ((row[x * 3 + 1].toInt() and 0xFF) shl 8) or
                    (row[x * 3 + 2].toInt() and 0xFF)
            }
            val column = columns[x]
            reds[column] += rgb shr 16
            greens[column] += rgb shr 8 and 0xFF
            blues[column] += rgb and 0xFF
            counts[column]++
        }
        val targetRow = (y.toLong() * targetHeight / height).toInt()
        val isLastOfRow = y == height - 1 || ((y + 1L) * targetHeight / height).toInt() != targetRow
        if (isLastOfRow) {
            for (x in 0 until targetWidth) {
                val n = counts[x]
                pixels[targetRow * targetWidth + x] = (0xFF shl 24) or
                    ((reds[x] + n / 2) / n shl 16) or
                    ((greens[x] + n / 2) / n shl 8) or
                    ((blues[x] + n / 2) / n)
            }
            sums.forEach { it.fill(0) }
        }
    }
    return pixels
}

internal fun COSStream.filterNames(): List<COSName> = when (val filters = getDictionaryObject(COSName.FILTER)) {
    is COSName -> listOf(filters)
    is COSArray -> (0 until filters.size()).mapNotNull { filters.getObject(it) as? COSName }
    else -> emptyList()
}

internal fun COSStream.replaceData(data: ByteArray, filter: COSName) {
    createRawOutputStream().use { it.write(data) }
    setItem(COSName.FILTER, filter)
}
