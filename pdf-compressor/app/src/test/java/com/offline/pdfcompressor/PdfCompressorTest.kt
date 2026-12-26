package com.offline.pdfcompressor

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import com.offline.pdfcompressor.engine.CompressionLevel
import com.offline.pdfcompressor.engine.CompressionResult
import com.offline.pdfcompressor.engine.PdfCompressor
import com.offline.pdfcompressor.engine.ProtectedPdfException
import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSInteger
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSStream
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.encryption.AccessPermission
import com.tom_roush.pdfbox.pdmodel.encryption.StandardProtectionPolicy
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDDocumentOutline
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem
import com.tom_roush.pdfbox.text.PDFTextStripper
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.TestName
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Random
import java.util.concurrent.CancellationException
import kotlin.math.abs
import kotlin.math.sin

@RunWith(RobolectricTestRunner::class)
class PdfCompressorTest {

    @get:Rule
    val temp = TemporaryFolder()

    @get:Rule
    val test = TestName()

    /** Smooth shapes with a little noise, like a photo. Left half reddish, right half bluish. */
    private fun photoPixels(width: Int, height: Int): IntArray {
        val random = Random(1)
        return IntArray(width * height) { i ->
            val x = i % width
            val y = i / width
            val wave = (40 * sin(x / 37.0) + 30 * sin(y / 23.0)).toInt() + random.nextInt(13)
            fun c(v: Int) = (v + wave).coerceIn(0, 255)
            if (x < width / 2) Color.rgb(c(180), c(70), c(70)) else Color.rgb(c(70), c(70), c(180))
        }
    }

    private fun photoJpeg(width: Int, height: Int, quality: Int = 95) = ByteArrayOutputStream().also {
        Bitmap.createBitmap(photoPixels(width, height), width, height, Bitmap.Config.ARGB_8888)
            .compress(Bitmap.CompressFormat.JPEG, quality, it)
    }.toByteArray()

    private fun pdf(name: String = "in.pdf", build: (PDDocument) -> Unit): File {
        val file = temp.newFile(name)
        PDDocument().use {
            build(it)
            it.save(file)
        }
        // Lets the results be examined with other PDF tools.
        System.getenv("PDF_TEST_OUTPUT")?.let { dir -> file.copyTo(File(dir, "${test.methodName}-in.pdf"), true) }
        return file
    }

    private fun PDDocument.page(draw: (PDPageContentStream) -> Unit) {
        val page = PDPage(PDRectangle.A4)
        addPage(page)
        PDPageContentStream(this, page).use(draw)
    }

    private fun compress(input: File, level: CompressionLevel = CompressionLevel.BALANCED): Pair<File, CompressionResult> {
        val output = temp.newFile()
        val result = PdfCompressor(temp.root).compress(input, output, level)
        System.getenv("PDF_TEST_OUTPUT")?.let { dir -> output.copyTo(File(dir, "${test.methodName}-$level-out.pdf"), true) }
        return output to result
    }

    private fun images(document: PDDocument, page: Int = 0): List<PDImageXObject> {
        val resources = document.getPage(page).resources
        return resources.xObjectNames.map { resources.getXObject(it) as PDImageXObject }
    }

    private fun raw(stream: COSStream) = stream.createRawInputStream().use { it.readBytes() }

    private fun assertPhotoColours(jpeg: ByteArray) {
        val bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
        fun average(fromX: Int, toX: Int): List<Int> {
            val pixels = (fromX until toX).flatMap { x -> (0 until bitmap.height step 3).map { bitmap.getPixel(x, it) } }
            return listOf(pixels.map(Color::red), pixels.map(Color::green), pixels.map(Color::blue)).map { it.average().toInt() }
        }
        val left = average(0, bitmap.width / 2 - 4)
        val right = average(bitmap.width / 2 + 4, bitmap.width)
        assertTrue("left $left", left[0] - left[2] > 80 && abs(left[1] - left[2]) < 12)
        assertTrue("right $right", right[2] - right[0] > 80 && abs(right[1] - right[0]) < 12)
    }

    @Test
    fun photoShrinksToTheLevelsResolutionAndKeepsItsColours() {
        // 1600 px over 360 pt (5 inches) is 320 dpi.
        val input = pdf { doc ->
            val image = PDImageXObject.createFromByteArray(doc, photoJpeg(1600, 1200), "photo")
            doc.page { it.drawImage(image, 50f, 300f, 360f, 270f) }
        }
        val sizes = CompressionLevel.entries.map { level ->
            val (output, result) = compress(input, level)
            PDDocument.load(output).use { doc ->
                val image = images(doc).single()
                assertEquals(level.dpi * 5.0, image.width.toDouble(), 2.0)
                assertEquals(level.dpi * 3.75, image.height.toDouble(), 2.0)
                assertPhotoColours(raw(image.cosObject))
            }
            assertEquals(output.length(), result.compressedSize)
            result.compressedSize
        }
        assertTrue("$sizes", input.length() > sizes[0] && sizes[0] > sizes[1] && sizes[1] > sizes[2])
        assertTrue("$sizes", sizes[1] < input.length() / 4)
    }

    @Test
    fun imageDrawnTwiceKeepsEnoughDetailForTheLargerUse() {
        val input = pdf { doc ->
            val image = PDImageXObject.createFromByteArray(doc, photoJpeg(1600, 1200), "photo")
            doc.page { it.drawImage(image, 50f, 300f, 36f, 27f) }
            doc.page { it.drawImage(image, 50f, 300f, 360f, 270f) }
        }
        val (output, _) = compress(input)
        PDDocument.load(output).use { assertEquals(750.0, images(it).single().width.toDouble(), 2.0) }
    }

    @Test
    fun losslessRgbPhotoBecomesJpeg() {
        val input = pdf { doc ->
            val pixels = photoPixels(900, 600)
            val bytes = ByteArray(pixels.size * 3)
            pixels.forEachIndexed { i, p ->
                bytes[i * 3] = Color.red(p).toByte()
                bytes[i * 3 + 1] = Color.green(p).toByte()
                bytes[i * 3 + 2] = Color.blue(p).toByte()
            }
            val image = rawImage(doc, bytes, 900, 600, 8, COSName.DEVICERGB)
            doc.page { it.drawImage(image, 50f, 300f, 432f, 288f) }
        }
        val (output, result) = compress(input)
        assertTrue("${result.savedPercent}", result.savedPercent > 80)
        PDDocument.load(output).use { assertPhotoColours(raw(images(it).single().cosObject)) }
    }

    @Test
    fun greyscaleImageStaysCorrect() {
        val input = pdf { doc ->
            val pixels = photoPixels(900, 600)
            val bytes = ByteArray(pixels.size) { Color.red(pixels[it]).toByte() }
            val image = rawImage(doc, bytes, 900, 600, 8, COSName.DEVICEGRAY)
            doc.page { it.drawImage(image, 50f, 300f, 432f, 288f) }
        }
        val (output, result) = compress(input)
        assertTrue(result.isSmaller)
        PDDocument.load(output).use { doc ->
            val image = images(doc).single().cosObject
            assertEquals(COSName.DEVICERGB, image.getDictionaryObject(COSName.COLORSPACE))
            val jpeg = raw(image)
            val bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
            val p = bitmap.getPixel(20, 20)
            assertTrue(abs(Color.red(p) - Color.blue(p)) < 6)
        }
    }

    @Test
    fun transparencyMaskIsScaledWithoutLoss() {
        val input = pdf { doc ->
            val image = PDImageXObject.createFromByteArray(doc, photoJpeg(1600, 1200), "photo")
            val random = Random(2)
            // Opaque left half, noisy right half.
            val alpha = ByteArray(1600 * 1200) { if (it % 1600 < 800) -1 else random.nextInt(256).toByte() }
            image.cosObject.setItem(COSName.SMASK, rawImage(doc, alpha, 1600, 1200, 8, COSName.DEVICEGRAY).cosObject)
            doc.page { it.drawImage(image, 50f, 300f, 360f, 270f) }
        }
        val (output, _) = compress(input)
        PDDocument.load(output).use { doc ->
            val mask = images(doc).single().cosObject.getDictionaryObject(COSName.SMASK) as COSStream
            val width = mask.getInt(COSName.WIDTH)
            assertEquals(750.0, width.toDouble(), 2.0)
            val data = mask.createInputStream().use { it.readBytes() }
            assertEquals(width * mask.getInt(COSName.HEIGHT), data.size)
            assertEquals(255, data[width * 10 + 10].toInt() and 0xFF)
        }
    }

    @Test
    fun cmykAndBlackAndWhiteImagesAreLeftAlone() {
        val cmyk = ByteArray(400 * 400 * 4).also { Random(3).nextBytes(it) }
        val bits = ByteArray(50 * 400).also { Random(4).nextBytes(it) }
        val input = pdf { doc ->
            val a = rawImage(doc, cmyk, 400, 400, 8, COSName.DEVICECMYK)
            val b = rawImage(doc, bits, 400, 400, 1, COSName.DEVICEGRAY)
            doc.page {
                it.drawImage(a, 50f, 300f, 50f, 50f)
                it.drawImage(b, 50f, 500f, 50f, 50f)
            }
        }
        val (output, _) = compress(input, CompressionLevel.STRONG)
        PDDocument.load(output).use { doc ->
            val (a, b) = images(doc).sortedByDescending { it.bitsPerComponent }
            assertArrayEquals(cmyk, a.cosObject.createInputStream().use { it.readBytes() })
            assertArrayEquals(bits, b.cosObject.createInputStream().use { it.readBytes() })
        }
    }

    @Test
    fun textDocumentShrinksAndKeepsTextOutlineAndLabels() {
        val input = pdf { doc ->
            val outline = PDDocumentOutline().also { doc.documentCatalog.documentOutline = it }
            doc.documentInformation.title = "Report (final) \\ മലയാളം"
            repeat(60) { n ->
                doc.page {
                    it.beginText()
                    it.setFont(PDType1Font.HELVETICA, 12f)
                    it.newLineAtOffset(50f, 700f)
                    it.showText("Page number $n (with brackets)")
                    it.endText()
                }
                outline.addLast(PDOutlineItem().apply { title = "Chapter $n"; setDestination(doc.getPage(n)) })
            }
        }
        val (output, result) = compress(input)
        assertTrue("${result.savedPercent}", result.savedPercent > 30)
        val expected = PDDocument.load(input).use { PDFTextStripper().getText(it) }
        PDDocument.load(output).use { doc ->
            assertEquals(expected, PDFTextStripper().getText(doc))
            assertEquals("Report (final) \\ മലയാളം", doc.documentInformation.title)
            val chapters = doc.documentCatalog.documentOutline.children().toList()
            assertEquals(60, chapters.size)
            assertEquals(doc.getPage(41), chapters[41].findDestinationPage(doc))
        }
    }

    @Test
    fun identicalImagesAreStoredOnce() {
        val jpeg = photoJpeg(600, 400)
        val input = pdf { doc ->
            repeat(5) {
                val image = PDImageXObject.createFromByteArray(doc, jpeg, "logo")
                doc.page { it.drawImage(image, 50f, 300f, 144f, 96f) }
            }
        }
        val (output, _) = compress(input)
        PDDocument.load(output).use { doc ->
            val stored = doc.document.objects.count {
                (it.`object` as? COSStream)?.getCOSName(COSName.SUBTYPE) == COSName.IMAGE
            }
            assertEquals(1, stored)
            repeat(5) { assertPhotoColours(raw(images(doc, it).single().cosObject)) }
        }
    }

    @Test
    fun compressingTwiceDoesNotKeepDegradingImages() {
        val input = pdf { doc ->
            val image = PDImageXObject.createFromByteArray(doc, photoJpeg(1600, 1200), "photo")
            doc.page { it.drawImage(image, 50f, 300f, 360f, 270f) }
        }
        val (once, _) = compress(input)
        val (twice, second) = compress(once)
        val (first, again) = listOf(once, twice).map { file -> PDDocument.load(file).use { raw(images(it).single().cosObject) } }
        assertArrayEquals(first, again)
        assertFalse("${second.savedPercent}", second.isSmaller)
    }

    @Test
    fun protectedPdfsAreRefused() {
        for ((i, userPassword) in listOf("secret", "").withIndex()) {
            val input = pdf("protected$i.pdf") { doc ->
                doc.page { }
                doc.protect(StandardProtectionPolicy("owner", userPassword, AccessPermission()).apply { encryptionKeyLength = 128 })
            }
            assertThrows(ProtectedPdfException::class.java) { compress(input) }
        }
    }

    @Test
    fun signedPdfIsReported() {
        val input = pdf { doc ->
            doc.page { }
            val form = COSDictionary().apply {
                setInt(COSName.getPDFName("SigFlags"), 3)
                setItem(COSName.FIELDS, COSArray().apply { add(COSInteger.get(0)) })
            }
            doc.documentCatalog.cosObject.setItem(COSName.ACRO_FORM, form)
        }
        assertTrue(compress(input).second.hadSignature)
    }

    @Test
    fun brokenFileFailsAndCancelStops() {
        val broken = temp.newFile("broken.pdf").apply { writeText("this is not a pdf") }
        assertThrows(java.io.IOException::class.java) { compress(broken) }

        val input = pdf { doc -> doc.page { } }
        assertThrows(CancellationException::class.java) {
            PdfCompressor(temp.root).compress(input, temp.newFile(), CompressionLevel.LIGHT) { throw CancellationException() }
        }
    }

    @Test
    fun outputNames() {
        assertEquals("Report-compressed.pdf", compressedName("Report.PDF"))
        assertEquals("_.._a-compressed.pdf", compressedName("/../a.pdf"))
        assertEquals("document-compressed.pdf", compressedName(".pdf"))
    }

    private fun rawImage(doc: PDDocument, data: ByteArray, width: Int, height: Int, bits: Int, space: com.tom_roush.pdfbox.cos.COSBase) =
        PDImageXObject(
            doc, ByteArrayInputStream(data), null, width, height, bits,
            com.tom_roush.pdfbox.pdmodel.graphics.color.PDDeviceRGB.INSTANCE,
        ).apply {
            cosObject.removeItem(COSName.FILTER)
            cosObject.createOutputStream(COSName.FLATE_DECODE).use { it.write(data) }
            cosObject.setItem(COSName.COLORSPACE, space)
        }
}
