package com.offline.pdfcompressor.engine

import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSStream
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.Collections
import java.util.IdentityHashMap
import java.util.zip.Inflater

class ProtectedPdfException : IOException("The PDF is encrypted")

/** [hadSignature]: the file was digitally signed; any change, including this one, voids that. */
class CompressionResult(val originalSize: Long, val compressedSize: Long, val hadSignature: Boolean) {
    val savedPercent: Int
        get() = if (originalSize <= 0) 0 else ((originalSize - compressedSize) * 100 / originalSize).toInt()

    /** Below one percent there is nothing worth keeping. */
    val isSmaller: Boolean get() = savedPercent >= 1
}

/** Makes PDFs smaller on the device. Large files are worked on through [tempDir], not in memory. */
class PdfCompressor(private val tempDir: File) {

    /**
     * Writes a smaller copy of [input] to [output]. [onProgress] gets values from 0 to 1, and
     * [checkCancelled] is called often and may throw to stop.
     */
    fun compress(
        input: File,
        output: File,
        level: CompressionLevel,
        onProgress: (Float) -> Unit = {},
        checkCancelled: () -> Unit = {},
    ): CompressionResult {
        val pageCount: Int
        val signed: Boolean
        open(input).use { document ->
            pageCount = document.numberOfPages
            if (pageCount == 0) throw IOException("The PDF has no pages")
            signed = document.documentCatalog.cosObject.let { catalog ->
                val form = catalog.getDictionaryObject(COSName.ACRO_FORM) as? COSDictionary
                (form?.getInt(COSName.getPDFName("SigFlags"), 0) ?: 0) and 1 != 0
            }
            onProgress(0.05f)

            val placements = ImagePlacements()
            document.pages.forEachIndexed { i, page ->
                checkCancelled()
                // Editing leftovers that no viewer shows.
                page.cosObject.removeItem(COSName.getPDFName("Thumb"))
                page.cosObject.removeItem(COSName.getPDFName("PieceInfo"))
                placements.scan(page)
                onProgress(0.05f + 0.15f * (i + 1) / pageCount)
            }

            compressStreams(document, level, placements, checkCancelled) {
                onProgress(0.2f + 0.65f * it)
            }
            output.outputStream().buffered().use {
                CompactPdfWriter(document.document).write(it, checkCancelled)
            }
        }
        onProgress(0.92f)
        checkCancelled()
        // Never hand over a file that does not open again.
        open(output).use {
            if (it.numberOfPages != pageCount) throw IOException("The compressed PDF failed its check")
        }
        onProgress(1f)
        return CompressionResult(input.length(), output.length(), signed)
    }

    private fun open(file: File): PDDocument {
        val document = try {
            PDDocument.load(file, MemoryUsageSetting.setupTempFileOnly().setTempDir(tempDir))
        } catch (e: InvalidPasswordException) {
            throw ProtectedPdfException()
        }
        // Opens without a password but restricts what may be done with it. Rewriting the file would
        // silently remove that protection.
        if (document.isEncrypted) {
            document.close()
            throw ProtectedPdfException()
        }
        return document
    }

    private fun compressStreams(
        document: PDDocument,
        level: CompressionLevel,
        placements: ImagePlacements,
        checkCancelled: () -> Unit,
        onProgress: (Float) -> Unit,
    ) {
        val streams = reachableObjects(listOf(document.documentCatalog.cosObject)).filterIsInstance<COSStream>()
        // A mask is handled together with the image it belongs to.
        val masks = IdentityHashMap<COSStream, Unit>()
        val sharedMasks = Collections.newSetFromMap(IdentityHashMap<COSStream, Boolean>())
        for (stream in streams) {
            for (key in listOf(COSName.SMASK, COSName.MASK)) {
                (stream.getDictionaryObject(key) as? COSStream)?.let {
                    if (masks.put(it, Unit) != null) sharedMasks.add(it)
                }
            }
        }
        val images = ImageCompressor(level, placements, sharedMasks)
        streams.forEachIndexed { i, stream ->
            checkCancelled()
            if (stream.getCOSName(COSName.SUBTYPE) == COSName.IMAGE && !masks.containsKey(stream)) {
                images.compress(stream)
            }
            deflateHarder(stream)
            onProgress((i + 1f) / streams.size)
        }
    }

    /** Lossless: packs uncompressed or weakly compressed data (page contents, fonts) tighter. */
    private fun deflateHarder(stream: COSStream) {
        try {
            val filters = stream.filterNames()
            if (stream.containsKey(COSName.F)) return // the data lives in another file
            val size = stream.rawLength()
            if (size == 0L || size > MAX_IN_MEMORY) return
            val plain = when {
                filters.isEmpty() -> stream.createRawInputStream().use { it.readBytes() }
                filters.size == 1 && filters[0] == COSName.FLATE_DECODE ->
                    inflate(stream.createRawInputStream().use { it.readBytes() }) ?: return
                else -> return
            }
            val packed = deflate(plain)
            // Any predictor settings still apply: the data before compression is unchanged.
            if (packed.size < size) stream.replaceData(packed, COSName.FLATE_DECODE)
        } catch (e: OutOfMemoryError) {
            // Keep the original data.
        }
    }

    /** Null unless the data is intact from start to end, so damaged streams are never rewritten. */
    private fun inflate(data: ByteArray): ByteArray? {
        val inflater = Inflater()
        try {
            inflater.setInput(data)
            val out = ByteArrayOutputStream(data.size * 3)
            val buffer = ByteArray(32 * 1024)
            while (!inflater.finished()) {
                val count = inflater.inflate(buffer)
                if (count == 0 && !inflater.finished()) return null
                out.write(buffer, 0, count)
                if (out.size() > MAX_IN_MEMORY) return null
            }
            return out.toByteArray()
        } catch (e: java.util.zip.DataFormatException) {
            return null
        } finally {
            inflater.end()
        }
    }

    private companion object {
        const val MAX_IN_MEMORY = 48L * 1024 * 1024
    }
}
