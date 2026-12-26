package com.offline.pdfcompressor.engine

import com.tom_roush.pdfbox.contentstream.PDFStreamEngine
import com.tom_roush.pdfbox.contentstream.operator.DrawObject
import com.tom_roush.pdfbox.contentstream.operator.Operator
import com.tom_roush.pdfbox.contentstream.operator.state.Concatenate
import com.tom_roush.pdfbox.contentstream.operator.state.Restore
import com.tom_roush.pdfbox.contentstream.operator.state.Save
import com.tom_roush.pdfbox.cos.COSBase
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSStream
import com.tom_roush.pdfbox.pdmodel.PDPage
import java.util.IdentityHashMap

/** The largest size, in points (1/72 inch), at which an image is drawn. */
internal class DrawnSize(var width: Float, var height: Float)

/** Records how large each image appears on the pages, which decides how many pixels it needs. */
internal class ImagePlacements : PDFStreamEngine() {

    private val sizes = IdentityHashMap<COSStream, DrawnSize>()
    private var userUnit = 1f

    /** False once a page could not be read: an image may then be drawn larger than recorded. */
    var complete = true
        private set

    init {
        addOperator(Concatenate())
        addOperator(Save())
        addOperator(Restore())
        addOperator(DrawObject())
    }

    operator fun get(image: COSStream): DrawnSize? = if (complete) sizes[image] else null

    fun scan(page: PDPage) {
        userUnit = page.userUnit
        try {
            processPage(page)
        } catch (e: Exception) {
            complete = false
        }
    }

    override fun processOperator(operator: Operator, operands: MutableList<COSBase>) {
        if (operator.name == "Do") {
            val name = operands.firstOrNull() as? COSName ?: return
            val xObjects = resources?.cosObject?.getDictionaryObject(COSName.XOBJECT) as? COSDictionary
            val xObject = xObjects?.getDictionaryObject(name) as? COSStream ?: return
            if (xObject.getCOSName(COSName.SUBTYPE) == COSName.IMAGE) {
                val matrix = graphicsState.currentTransformationMatrix
                val width = matrix.scalingFactorX * userUnit
                val height = matrix.scalingFactorY * userUnit
                val size = sizes.getOrPut(xObject) { DrawnSize(0f, 0f) }
                size.width = maxOf(size.width, width)
                size.height = maxOf(size.height, height)
                return
            }
        }
        super.processOperator(operator, operands)
    }

    override fun operatorException(operator: Operator, operands: MutableList<COSBase>, e: java.io.IOException) {
        complete = false
    }
}
