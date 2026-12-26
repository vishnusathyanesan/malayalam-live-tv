package com.offline.pdfcompressor

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.format.Formatter
import android.view.WindowManager
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.core.content.IntentCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.snackbar.Snackbar
import com.offline.pdfcompressor.databinding.ActivityMainBinding
import com.offline.pdfcompressor.engine.CompressionLevel
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private val model: CompressViewModel by viewModels()
    private lateinit var ui: ActivityMainBinding

    private val pickPdf = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) model.open(uri)
    }
    private val savePdf = registerForActivityResult(ActivityResultContracts.CreateDocument(PDF)) { uri ->
        if (uri != null) model.save(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        ui = ActivityMainBinding.inflate(layoutInflater)
        setContentView(ui.root)
        ViewCompat.setOnApplyWindowInsetsListener(ui.root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.updatePadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        ui.pick.setOnClickListener { pickPdf.launch(arrayOf(PDF)) }
        ui.change.setOnClickListener { pickPdf.launch(arrayOf(PDF)) }
        ui.another.setOnClickListener { pickPdf.launch(arrayOf(PDF)) }
        ui.compress.setOnClickListener { model.compress() }
        ui.cancel.setOnClickListener { model.cancel() }
        ui.tryAgain.setOnClickListener { model.tryAgain() }
        ui.save.setOnClickListener {
            (model.state.value as? UiState.Done)?.let { savePdf.launch(it.output.name) }
        }
        ui.share.setOnClickListener { (model.state.value as? UiState.Done)?.let(::share) }

        ui.levels.check(
            when (model.level) {
                CompressionLevel.LIGHT -> R.id.level_light
                CompressionLevel.BALANCED -> R.id.level_balanced
                CompressionLevel.STRONG -> R.id.level_strong
            }
        )
        ui.levels.setOnCheckedChangeListener { _, id ->
            model.level = when (id) {
                R.id.level_light -> CompressionLevel.LIGHT
                R.id.level_strong -> CompressionLevel.STRONG
                else -> CompressionLevel.BALANCED
            }
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { model.state.collect(::render) }
                launch { model.messages.collect { Snackbar.make(ui.root, it, Snackbar.LENGTH_LONG).show() } }
            }
        }
        if (savedInstanceState == null) openShared(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        openShared(intent)
    }

    /** A PDF sent here from another app's share menu. */
    private fun openShared(intent: Intent) {
        if (intent.action != Intent.ACTION_SEND) return
        // Reopening from the recent apps list repeats the old intent.
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        val uri = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java) ?: return
        // Only files another app offers, never a path into this app's own storage.
        if (uri.scheme == "content" && uri.authority != "$packageName.files") model.open(uri)
    }

    private fun render(state: UiState) {
        ui.emptyGroup.isVisible = state is UiState.Empty
        ui.openingGroup.isVisible = state is UiState.Opening
        ui.readyGroup.isVisible = state is UiState.Ready
        ui.workingGroup.isVisible = state is UiState.Working
        ui.doneGroup.isVisible = state is UiState.Done
        val pdf = when (state) {
            is UiState.Ready -> state.pdf
            is UiState.Working -> state.pdf
            is UiState.Done -> state.pdf
            else -> null
        }
        ui.fileCard.isVisible = pdf != null
        if (pdf != null) {
            ui.fileName.text = pdf.name
            ui.fileSize.text = size(pdf.size)
        }
        ui.change.isVisible = state is UiState.Ready
        // Large files take a while; if the phone slept, Android could stop the work.
        if (state is UiState.Working) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            ui.progress.setProgressCompat(state.progress, true)
            ui.progressText.text = getString(R.string.compressing, state.progress)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        if (state is UiState.Done) renderResult(state)
    }

    private fun renderResult(done: UiState.Done) {
        val result = done.result
        ui.save.isVisible = result.isSmaller
        ui.share.isVisible = result.isSmaller
        ui.signatureNote.isVisible = result.isSmaller && result.hadSignature
        if (result.isSmaller) {
            ui.resultTitle.text = getString(R.string.smaller, result.savedPercent)
            ui.resultDetail.text =
                getString(R.string.sizes, size(result.originalSize), size(result.compressedSize))
        } else {
            ui.resultTitle.setText(R.string.no_gain)
            ui.resultDetail.setText(R.string.no_gain_detail)
        }
    }

    private fun size(bytes: Long) = Formatter.formatShortFileSize(this, bytes)

    private fun share(done: UiState.Done) {
        val uri = FileProvider.getUriForFile(this, "$packageName.files", done.output)
        val send = Intent(Intent.ACTION_SEND)
            .setType(PDF)
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        send.clipData = ClipData.newRawUri(done.output.name, uri)
        startActivity(Intent.createChooser(send, null))
    }

    private companion object {
        const val PDF = "application/pdf"
    }
}
