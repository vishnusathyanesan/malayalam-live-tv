package com.offline.pdfcompressor.engine

import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSBase
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSObject
import com.tom_roush.pdfbox.cos.COSStream
import java.util.IdentityHashMap

/** Follows indirect references to the object itself; null if it is missing. */
internal fun COSBase?.resolve(): COSBase? {
    var base = this
    while (base is COSObject) base = base.getObject()
    return base
}

/**
 * Every object that has to be numbered in the output file, in the order it is first reached from
 * [roots]. Objects nothing points to (left behind by earlier edits) are not found, so they are
 * dropped when the file is rewritten.
 */
internal fun reachableObjects(roots: List<COSBase>): List<COSBase> {
    val seen = IdentityHashMap<COSBase, Unit>()
    val found = ArrayList<COSBase>()

    fun visit(value: COSBase?) {
        val target = value.resolve() ?: return
        // Streams are always indirect, whatever the way they are held in memory.
        if (value is COSObject || target is COSStream) {
            if (seen.put(target, Unit) == null) found.add(target)
            return
        }
        when (target) {
            is COSDictionary -> target.entrySet().forEach { visit(it.value) }
            is COSArray -> for (i in 0 until target.size()) visit(target.get(i))
        }
    }

    for (root in roots) if (seen.put(root, Unit) == null) found.add(root)
    var next = 0
    while (next < found.size) {
        when (val container = found[next++]) {
            is COSDictionary -> container.entrySet().forEach { (key, value) ->
                // The writer always writes a stream's length itself.
                if (!(container is COSStream && key == COSName.LENGTH)) visit(value)
            }
            is COSArray -> for (i in 0 until container.size()) visit(container.get(i))
        }
    }
    return found
}
