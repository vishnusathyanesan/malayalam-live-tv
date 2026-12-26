package com.offline.pdfcompressor

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.offline.pdfcompressor.engine.CompressionLevel
import com.offline.pdfcompressor.engine.CompressionResult
import com.offline.pdfcompressor.engine.PdfCompressor
import com.offline.pdfcompressor.engine.ProtectedPdfException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/** A PDF copied into the app's private storage. */
data class PickedPdf(val name: String, val file: File) {
    val size: Long = file.length()
}

sealed interface UiState {
    data object Empty : UiState
    data object Opening : UiState
    data class Ready(val pdf: PickedPdf) : UiState
    data class Working(val pdf: PickedPdf, val progress: Int) : UiState
    data class Done(val pdf: PickedPdf, val output: File, val result: CompressionResult) : UiState
}

class CompressViewModel(app: Application) : AndroidViewModel(app) {

    private val workDir = File(app.cacheDir, "work")

    private val _state = MutableStateFlow<UiState>(UiState.Empty)
    val state = _state.asStateFlow()

    /** String resources to show once. */
    private val _messages = Channel<Int>(Channel.BUFFERED)
    val messages = _messages.receiveAsFlow()

    var level = CompressionLevel.BALANCED
    private var job: Job? = null

    init {
        // The PDFs are private, so leftovers do not stay around. Recent ones are kept for now: an
        // app they were just shared with may still be reading them.
        val limit = System.currentTimeMillis() - 60 * 60 * 1000
        workDir.listFiles()?.filter { it.lastModified() < limit }?.forEach { it.deleteRecursively() }
    }

    fun open(uri: Uri) {
        val previousJob = job
        _state.value = UiState.Opening
        job = viewModelScope.launch {
            previousJob?.cancelAndJoin()
            _state.value = UiState.Opening
            try {
                _state.value = UiState.Ready(withContext(Dispatchers.IO) { copyIn(uri) })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fail(R.string.error_open, e, UiState.Empty)
            }
        }
    }

    private fun copyIn(uri: Uri): PickedPdf {
        workDir.deleteRecursively()
        val dir = File(workDir, System.currentTimeMillis().toString())
        if (!dir.mkdirs()) throw IOException("Cannot create $dir")
        val resolver = getApplication<Application>().contentResolver
        val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        } ?: "document.pdf"
        val file = File(dir, "input.pdf")
        val source = resolver.openInputStream(uri) ?: throw IOException("Cannot read the PDF")
        source.use { input -> file.outputStream().use { input.copyTo(it) } }
        return PickedPdf(name, file)
    }

    fun compress() {
        val pdf = (state.value as? UiState.Ready)?.pdf ?: return
        val level = level
        _state.value = UiState.Working(pdf, 0)
        job = viewModelScope.launch {
            val output = File(pdf.file.parentFile, compressedName(pdf.name))
            try {
                val result = withContext(Dispatchers.Default) {
                    PdfCompressor(pdf.file.parentFile!!).compress(
                        pdf.file, output, level,
                        onProgress = {
                            // Not after a cancel, or it would overwrite the state set there.
                            ensureActive()
                            _state.value = UiState.Working(pdf, (it * 100).toInt())
                        },
                        checkCancelled = { ensureActive() },
                    )
                }
                _state.value = UiState.Done(pdf, output, result)
            } catch (e: CancellationException) {
                output.delete()
                throw e
            } catch (e: ProtectedPdfException) {
                fail(R.string.error_protected, e, UiState.Ready(pdf))
            } catch (e: OutOfMemoryError) {
                fail(R.string.error_memory, e, UiState.Ready(pdf))
            } catch (e: Exception) {
                fail(R.string.error_compress, e, UiState.Ready(pdf))
            }
        }
    }

    private fun fail(message: Int, cause: Throwable, next: UiState) {
        Log.w("PdfCompressor", "Failed", cause)
        _state.value = next
        _messages.trySend(message)
    }

    fun cancel() {
        val working = state.value as? UiState.Working ?: return
        val running = job
        job = viewModelScope.launch {
            running?.cancelAndJoin()
            _state.value = UiState.Ready(working.pdf)
        }
    }

    /** Back to the level choice, with the same PDF. */
    fun tryAgain() {
        (state.value as? UiState.Done)?.let { _state.value = UiState.Ready(it.pdf) }
    }

    fun save(target: Uri) {
        val done = state.value as? UiState.Done ?: return
        viewModelScope.launch {
            val message = try {
                withContext(Dispatchers.IO) {
                    val out = getApplication<Application>().contentResolver.openOutputStream(target, "wt")
                        ?: throw IOException("Cannot write to the chosen place")
                    out.use { sink -> done.output.inputStream().use { it.copyTo(sink) } }
                }
                R.string.saved
            } catch (e: IOException) {
                Log.w("PdfCompressor", "Save failed", e)
                R.string.error_save
            } catch (e: SecurityException) {
                Log.w("PdfCompressor", "Save failed", e)
                R.string.error_save
            }
            _messages.trySend(message)
        }
    }
}

/** "Report.pdf" becomes "Report-compressed.pdf", without characters a file name cannot have. */
internal fun compressedName(original: String): String {
    val base = original.replace(Regex("""[\\/:*?"<>|\p{Cntrl}]"""), "_")
        .replace(Regex("""\.pdf$""", RegexOption.IGNORE_CASE), "")
        .trim().take(60).ifEmpty { "document" }
    return "$base-compressed.pdf"
}
