package com.offline.pdfcompressor

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.Looper
import android.view.View
import android.widget.TextView
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Random

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w400dp-h800dp-xhdpi")
class MainActivityTest {

    private val app get() = RuntimeEnvironment.getApplication()

    private fun samplePdf(): ByteArray = PDDocument().use { doc ->
        val random = Random(5)
        val pixels = IntArray(1200 * 900) { (0xFF shl 24) or ((it / 1200 / 4) * 0x10101) + random.nextInt(24) }
        val jpeg = ByteArrayOutputStream()
        Bitmap.createBitmap(pixels, 1200, 900, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.JPEG, 95, jpeg)
        val page = PDPage().also(doc::addPage)
        val image = PDImageXObject.createFromByteArray(doc, jpeg.toByteArray(), "x")
        PDPageContentStream(doc, page).use { it.drawImage(image, 50f, 300f, 240f, 180f) }
        ByteArrayOutputStream().also { doc.save(it) }.toByteArray()
    }

    private fun waitFor(activity: MainActivity, id: Int) {
        repeat(600) {
            shadowOf(Looper.getMainLooper()).idle()
            if (activity.findViewById<View>(id).visibility == View.VISIBLE) return
            Thread.sleep(50)
        }
        throw AssertionError("View did not appear: " + activity.resources.getResourceEntryName(id))
    }

    private fun screenshot(activity: MainActivity, name: String) {
        val dir = System.getenv("PDF_TEST_OUTPUT") ?: return
        val view = activity.window.decorView
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test
    fun sharedPdfIsCompressedAndSaved() {
        val source = Uri.parse("content://other.app/Holiday.pdf")
        val pdf = samplePdf()
        shadowOf(app.contentResolver).registerInputStreamSupplier(source) { ByteArrayInputStream(pdf) }

        val intent = Intent(app, MainActivity::class.java).setAction(Intent.ACTION_SEND)
            .setType("application/pdf").putExtra(Intent.EXTRA_STREAM, source)
        val activity = Robolectric.buildActivity(MainActivity::class.java, intent).setup().get()

        waitFor(activity, R.id.ready_group)
        screenshot(activity, "ready")
        activity.findViewById<View>(R.id.compress).performClick()
        waitFor(activity, R.id.done_group)
        shadowOf(Looper.getMainLooper()).idle()
        screenshot(activity, "done")
        val title = activity.findViewById<TextView>(R.id.result_title).text.toString()
        assertTrue(title, title.endsWith("% smaller"))

        activity.findViewById<View>(R.id.save).performClick()
        val request = shadowOf(activity).nextStartedActivityForResult
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, request.intent.action)
        assertEquals("document-compressed.pdf", request.intent.getStringExtra(Intent.EXTRA_TITLE))

        val target = Uri.parse("content://documents/saved.pdf")
        val saved = ByteArrayOutputStream()
        shadowOf(app.contentResolver).registerOutputStream(target, saved)
        shadowOf(activity).receiveResult(request.intent, -1, Intent().setData(target))
        repeat(100) {
            shadowOf(Looper.getMainLooper()).idle()
            if (saved.size() == 0) Thread.sleep(50)
        }
        PDDocument.load(saved.toByteArray()).use { assertEquals(1, it.numberOfPages) }
        assertTrue(saved.size() < pdf.size)

        activity.findViewById<View>(R.id.share).performClick()
        assertEquals(Intent.ACTION_CHOOSER, shadowOf(activity).nextStartedActivity.action)
    }

    @Test
    fun chooseButtonOpensTheFilePicker() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        shadowOf(Looper.getMainLooper()).idle()
        screenshot(activity, "empty")
        activity.findViewById<View>(R.id.pick).performClick()
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, shadowOf(activity).nextStartedActivityForResult.intent.action)
    }

    @Test
    fun appHasNoNetworkPermission() {
        val info = app.packageManager.getPackageInfo(app.packageName, PackageManager.GET_PERMISSIONS)
        assertNull(info.requestedPermissions?.find { it == Manifest.permission.INTERNET })
    }
}
