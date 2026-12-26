package com.offline.pdfcompressor

import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import java.io.File

/** [progress] is the download's percentage, or null when nothing is being downloaded. */
data class UpdateState(val release: ReleaseInfo? = null, val progress: Int? = null)

sealed interface UpdateEvent {
    data class Offer(val release: ReleaseInfo) : UpdateEvent
    data class Install(val apk: File) : UpdateEvent
    data class Message(val text: Int) : UpdateEvent
}

class UpdateViewModel(app: Application) : AndroidViewModel(app) {

    val updater = Updater(app)

    private val _state = MutableStateFlow(UpdateState())
    val state = _state.asStateFlow()

    private val _events = Channel<UpdateEvent>(Channel.BUFFERED)
    val events = _events.receiveAsFlow()

    private var job: Job? = null

    init {
        // Each time the app is opened. Being offline is normal, so failure is silent here.
        check(userAsked = false)
    }

    fun check(userAsked: Boolean) {
        if (userAsked) _events.trySend(UpdateEvent.Message(R.string.checking_updates))
        job?.cancel()
        job = viewModelScope.launch {
            try {
                val release = updater.availableUpdate()
                _state.value = UpdateState(release)
                if (release != null) {
                    _events.trySend(UpdateEvent.Offer(release))
                } else if (userAsked) {
                    _events.trySend(UpdateEvent.Message(R.string.up_to_date))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("PdfCompressor", "Update check failed", e)
                if (userAsked) _events.trySend(UpdateEvent.Message(R.string.update_check_failed))
            }
        }
    }

    fun download() {
        val release = state.value.release ?: return
        if (state.value.progress != null) return
        _state.value = UpdateState(release, 0)
        job = viewModelScope.launch {
            try {
                val apk = updater.download(release) { _state.value = UpdateState(release, it) }
                _events.trySend(UpdateEvent.Install(apk))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("PdfCompressor", "Update download failed", e)
                _events.trySend(UpdateEvent.Message(R.string.update_failed))
            } finally {
                _state.value = UpdateState(release)
            }
        }
    }
}
