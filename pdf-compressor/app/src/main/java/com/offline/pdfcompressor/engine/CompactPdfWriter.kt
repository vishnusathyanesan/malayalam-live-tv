package com.offline.pdfcompressor.engine

import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSBase
import com.tom_roush.pdfbox.cos.COSBoolean
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSDocument
import com.tom_roush.pdfbox.cos.COSFloat
import com.tom_roush.pdfbox.cos.COSInteger
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSObject
import com.tom_roush.pdfbox.cos.COSStream
import com.tom_roush.pdfbox.cos.COSString
import com.tom_roush.pdfbox.pdfwriter.COSWriter
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.IdentityHashMap
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream

/**
 * Writes a document as PDF 1.5+ with object streams and a cross-reference stream.
 *
 * PDFBox 2 can only write the older format, where every small object is stored uncompressed; that
 * makes many text-only PDFs larger than they started. Identical images and fonts are written once.
 */
internal class CompactPdfWriter(private val document: COSDocument) {

    private val numbers = IdentityHashMap<COSBase, Int>()

    fun write(output: OutputStream, checkCancelled: () -> Unit) {
        val trailer = document.trailer
        val root = requireNotNull(trailer.getDictionaryObject(COSName.ROOT)) { "PDF has no catalog" }
        val info = trailer.getDictionaryObject(COSName.INFO) as? COSDictionary

        val objects = reachableObjects(listOfNotNull(root, info))
        objects.forEachIndexed { i, base -> numbers[base] = i + 1 }
        val duplicates = mergeDuplicates(objects, checkCancelled)

        val out = CountingOutputStream(output)
        val version = maxOf(document.version, 1.5f)
        out.write("%PDF-$version\n".toByteArray(Charsets.US_ASCII))
        // Four high bytes tell transfer tools that this is a binary file.
        out.write(byteArrayOf('%'.code.toByte(), -30, -29, -49, -45, '\n'.code.toByte()))

        // Merged duplicates keep their number but nothing uses it: those entries stay "free".
        val entries = ArrayList<Entry>(objects.size + 64)
        repeat(objects.size + 1) { entries.add(Entry(0, 0, 0)) }

        val small = ArrayList<COSBase>()
        for (base in objects) {
            if (duplicates.containsKey(base)) continue
            if (base !is COSStream) {
                small.add(base)
                continue
            }
            checkCancelled()
            val number = numbers.getValue(base)
            entries[number] = Entry(1, out.count, 0)
            out.ascii("$number 0 obj\n")
            writeDictionary(base, out, base.rawLength())
            out.ascii("\nstream\n")
            base.createRawInputStream().use { it.copyTo(out) }
            out.ascii("\nendstream\nendobj\n")
        }

        for (group in small.chunked(OBJECTS_PER_STREAM)) {
            checkCancelled()
            val index = StringBuilder()
            val body = ByteArrayOutputStream()
            val container = entries.size
            group.forEachIndexed { i, base ->
                val number = numbers.getValue(base)
                index.append(number).append(' ').append(body.size()).append(' ')
                entries[number] = Entry(2, container.toLong(), i)
                writeContents(base, body)
                body.write('\n'.code)
            }
            val header = index.toString().toByteArray(Charsets.US_ASCII)
            val data = deflate(header + body.toByteArray())
            entries.add(Entry(1, out.count, 0))
            out.ascii(
                "$container 0 obj\n<</Type/ObjStm/N ${group.size}/First ${header.size}" +
                    "/Filter/FlateDecode/Length ${data.size}>>\nstream\n"
            )
            out.write(data)
            out.ascii("\nendstream\nendobj\n")
        }

        val xrefOffset = out.count
        val xrefNumber = entries.size
        entries.add(Entry(1, xrefOffset, 0))
        val table = ByteArrayOutputStream(entries.size * 8)
        entries.forEachIndexed { i, e ->
            table.write(e.type)
            for (shift in 32 downTo 0 step 8) table.write((e.position shr shift).toInt() and 0xFF)
            val last = if (i == 0) 0xFFFF else e.index
            table.write(last shr 8)
            table.write(last and 0xFF)
        }
        val data = deflate(table.toByteArray())
        out.ascii("$xrefNumber 0 obj\n<</Type/XRef/Size ${entries.size}/W[1 5 2]")
        out.ascii("/Root ${numbers.getValue(root)} 0 R")
        if (info != null) out.ascii("/Info ${numbers.getValue(info)} 0 R")
        (trailer.getDictionaryObject(COSName.ID) as? COSArray)?.let {
            out.ascii("/ID")
            writeContents(it, out)
        }
        out.ascii("/Filter/FlateDecode/Length ${data.size}>>\nstream\n")
        out.write(data)
        out.ascii("\nendstream\nendobj\nstartxref\n$xrefOffset\n%%EOF\n")
        out.flush()
    }

    /** Points identical images and embedded fonts at one copy. Returns the copies to leave out. */
    private fun mergeDuplicates(objects: List<COSBase>, checkCancelled: () -> Unit): Map<COSBase, Unit> {
        val dropped = IdentityHashMap<COSBase, Unit>()
        val firstByHash = HashMap<String, COSBase>()
        val candidates = objects.filterIsInstance<COSStream>().filter {
            it.getCOSName(COSName.SUBTYPE) == COSName.IMAGE || it.containsKey(COSName.LENGTH1)
        }
        // Masks first, so that images whose masks were merged compare as equal.
        val (withReferences, plain) = candidates.partition { stream ->
            stream.entrySet().any { it.key != COSName.LENGTH && it.value.let { v -> v is COSObject || v is COSStream } }
        }
        for (stream in plain + withReferences) {
            checkCancelled()
            val digest = MessageDigest.getInstance("SHA-256")
            DigestOutputStream(NullOutputStream, digest).use { sink ->
                writeDictionary(stream, sink, stream.rawLength())
                stream.createRawInputStream().use { it.copyTo(sink) }
            }
            val hash = digest.digest().joinToString("") { "%02x".format(it) }
            val first = firstByHash.getOrPut(hash) { stream }
            if (first !== stream) {
                numbers[stream] = numbers.getValue(first)
                dropped[stream] = Unit
            }
        }
        return dropped
    }

    /** Writes a value held by a dictionary or array: a reference if it is a numbered object. */
    private fun writeValue(value: COSBase?, out: OutputStream) {
        val target = value.resolve()
        if (target != null && (value is COSObject || target is COSStream)) {
            out.ascii("${numbers.getValue(target)} 0 R")
        } else {
            writeContents(target, out)
        }
    }

    private fun writeContents(base: COSBase?, out: OutputStream) {
        when (base) {
            is COSDictionary -> writeDictionary(base, out, null)
            is COSArray -> {
                out.ascii("[")
                for (i in 0 until base.size()) {
                    if (i > 0) out.ascii(" ")
                    writeValue(base.get(i), out)
                }
                out.ascii("]")
            }
            is COSName -> base.writePDF(out)
            is COSString -> COSWriter.writeString(base, out)
            is COSInteger -> base.writePDF(out)
            is COSFloat -> base.writePDF(out)
            is COSBoolean -> base.writePDF(out)
            else -> out.ascii("null")
        }
    }

    private fun writeDictionary(dictionary: COSDictionary, out: OutputStream, streamLength: Long?) {
        out.ascii("<<")
        for ((key, value) in dictionary.entrySet()) {
            if (streamLength != null && key == COSName.LENGTH) continue
            key.writePDF(out)
            out.ascii(" ")
            writeValue(value, out)
        }
        if (streamLength != null) out.ascii("/Length $streamLength")
        out.ascii(">>")
    }

    private class Entry(val type: Int, val position: Long, val index: Int)

    private class CountingOutputStream(private val target: OutputStream) : OutputStream() {
        var count = 0L
            private set

        override fun write(b: Int) {
            target.write(b)
            count++
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            target.write(b, off, len)
            count += len
        }

        override fun flush() = target.flush()
    }

    private object NullOutputStream : OutputStream() {
        override fun write(b: Int) = Unit
        override fun write(b: ByteArray, off: Int, len: Int) = Unit
    }

    private companion object {
        const val OBJECTS_PER_STREAM = 200
    }
}

private fun OutputStream.ascii(text: String) = write(text.toByteArray(Charsets.US_ASCII))

internal fun COSStream.rawLength(): Long {
    val buffer = ByteArray(16 * 1024)
    var total = 0L
    createRawInputStream().use { input ->
        while (true) {
            val read = input.read(buffer)
            if (read < 0) return total
            total += read
        }
    }
}

internal fun deflate(data: ByteArray): ByteArray {
    val deflater = Deflater(Deflater.BEST_COMPRESSION)
    try {
        val out = ByteArrayOutputStream(data.size / 2 + 64)
        DeflaterOutputStream(out, deflater).use { it.write(data) }
        return out.toByteArray()
    } finally {
        deflater.end()
    }
}
