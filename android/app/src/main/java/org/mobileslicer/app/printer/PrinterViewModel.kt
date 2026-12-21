// SPDX-License-Identifier: AGPL-3.0-or-later
package org.mobileslicer.app.printer

import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** The link to the printer. */
sealed interface Link {
    /** No printer set up yet. */
    data object None : Link
    data object Connecting : Link
    data class Online(val baseUrl: String, val hostname: String, val klipperVersion: String, val moonrakerVersion: String) : Link
    data class Failed(val message: String, val needsKey: Boolean = false) : Link
}

data class PrinterUiState(
    val addressText: String = "",
    val apiKey: String = "",
    /** Show the API key field (the printer asked for one, or one is saved). */
    val showKey: Boolean = false,
    /** Showing the address form even though a printer is set up. */
    val editing: Boolean = false,
    val link: Link = Link.None,
    val status: PrinterStatus? = null,
    /** Set when the last poll failed; [status] is then the last one that worked. */
    val statusError: String? = null,
    /** Slicer estimate of the file being printed, in seconds, from its header. */
    val estimate: Float? = null,
    /** Upload progress 0–1 while sending. */
    val upload: Float? = null,
    val uploadName: String? = null,
    /** A pause/resume/cancel request is on its way. */
    val sending: Boolean = false,
    val message: String? = null,
    /** G-code commands the printer offers (from Klipper's help), once connected; null if unknown. */
    val commands: Set<String>? = null,
)

class PrinterViewModel(app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("printer", Context.MODE_PRIVATE)
    private val network = LocalNetwork(app)
    private val uploadDir = File(app.cacheDir, "upload")

    private val _state = MutableStateFlow(
        PrinterUiState(
            addressText = prefs.getString(KEY_ADDRESS, "") ?: "",
            apiKey = prefs.getString(KEY_API, "") ?: "",
            showKey = !prefs.getString(KEY_API, "").isNullOrEmpty(),
        )
    )
    val state: StateFlow<PrinterUiState> = _state

    private var active = false
    private var pollJob: Job? = null
    private var estimateFor: String? = null

    init {
        // Reconnect to the saved printer.
        if (prefs.getString(KEY_BASE_URL, null) != null) connect()
    }

    private fun client(baseUrl: String) = Moonraker(baseUrl, _state.value.apiKey.ifBlank { null }, network::open)

    private fun online() = _state.value.link as? Link.Online

    fun setAddressText(t: String) = _state.update { it.copy(addressText = t) }
    fun setApiKey(t: String) = _state.update { it.copy(apiKey = t) }
    fun showApiKey() = _state.update { it.copy(showKey = true) }
    fun edit(on: Boolean) = _state.update { it.copy(editing = on) }
    fun clearMessage() = _state.update { it.copy(message = null) }

    /** The screen is visible: poll the printer while it is. */
    fun setActive(on: Boolean) {
        active = on
        if (on) startPolling() else { pollJob?.cancel(); pollJob = null }
    }

    fun connect() {
        val s = _state.value
        val address = PrinterAddress.parse(s.addressText)
        if (address == null) {
            _state.update { it.copy(link = Link.Failed("Enter the printer's IP address, for example 192.168.1.50.")) }
            return
        }
        pollJob?.cancel(); pollJob = null
        _state.update { it.copy(link = Link.Connecting, status = null, statusError = null, estimate = null) }
        estimateFor = null
        viewModelScope.launch {
            val saved = prefs.getString(KEY_BASE_URL, null)
            // Try the URL that worked last time first.
            val candidates = address.candidates().let { c -> if (saved != null && saved in c) listOf(saved) + (c - saved) else c }
            var failure: MoonrakerException? = null
            for (url in candidates) {
                try {
                    val link = withContext(Dispatchers.IO) {
                        val c = client(url)
                        val server = c.serverInfo()
                        // Printer details need Klipper; Moonraker alone is enough to connect.
                        val info = try { c.printerInfo() } catch (e: MoonrakerException) { null }
                        Link.Online(url, info?.hostname.orEmpty(), info?.klipperVersion.orEmpty(), server.moonrakerVersion)
                    }
                    val commands = withContext(Dispatchers.IO) { try { client(url).gcodeHelp().keys } catch (e: MoonrakerException) { null } }
                    _state.update { it.copy(commands = commands) }
                    prefs.edit()
                        .putString(KEY_ADDRESS, _state.value.addressText.trim())
                        .putString(KEY_BASE_URL, url)
                        .putString(KEY_API, _state.value.apiKey.trim())
                        .apply()
                    _state.update { it.copy(link = link, editing = false) }
                    startPolling()
                    return@launch
                } catch (e: CancellationException) {
                    throw e
                } catch (e: MoonrakerException) {
                    if (e.code == 401) {
                        _state.update {
                            it.copy(link = Link.Failed(
                                if (it.apiKey.isBlank()) "The printer asks for an API key. Copy it from Fluidd or Mainsail (Settings → Authorization) and connect again."
                                else "The printer didn't accept that API key.",
                                needsKey = true,
                            ), showKey = true)
                        }
                        return@launch
                    }
                    // Keep the most useful error: a reply that isn't Moonraker beats "couldn't reach".
                    if (failure == null || failure.code == 0) failure = e
                }
            }
            _state.update { it.copy(link = Link.Failed(failure?.message ?: "Couldn't connect.")) }
        }
    }

    /** Forgets the saved printer. */
    fun forget() {
        pollJob?.cancel(); pollJob = null
        prefs.edit().clear().apply()
        _state.value = PrinterUiState()
    }

    private fun startPolling() {
        if (!active || online() == null || pollJob?.isActive == true) return
        pollJob = viewModelScope.launch {
            while (isActive) {
                val link = online() ?: break
                val ok = poll(link.baseUrl)
                delay(if (ok) POLL_MS else RETRY_MS)
            }
        }
    }

    /** One status poll; false if it failed. */
    private suspend fun poll(baseUrl: String): Boolean = try {
        val c = client(baseUrl)
        val st = withContext(Dispatchers.IO) { c.status() }
        // The slicer's estimate of the job, read once per file.
        if (st.filename.isNotEmpty() && st.filename != estimateFor) {
            estimateFor = st.filename
            val est = withContext(Dispatchers.IO) { runCatching { c.estimatedTime(st.filename) }.getOrNull() }
            _state.update { it.copy(estimate = est) }
        }
        _state.update { if (online()?.baseUrl == baseUrl) it.copy(status = st, statusError = null) else it }
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: MoonrakerException) {
        _state.update { it.copy(statusError = e.message) }
        false
    }

    /**
     * Sends [gcode] to the printer as [name], and starts it when [print] is set.
     * Checks first that Klipper is ready and, for printing, that no job is running.
     */
    fun send(gcode: File, name: String, print: Boolean) {
        val link = online() ?: return
        if (_state.value.upload != null) return
        val remote = Moonraker.safeFileName(name)
        _state.update { it.copy(upload = 0f, uploadName = remote, message = null) }
        viewModelScope.launch {
            val msg = try {
                withContext(Dispatchers.IO) {
                    val c = client(link.baseUrl)
                    val st = c.status()
                    when {
                        !st.ready -> return@withContext "The printer isn't ready (Klipper is ${st.klippyState}). Check its screen, then try again."
                        print && st.busy -> return@withContext "The printer is already ${st.state} ${st.filename}. Wait for it to finish, or cancel it, then try again."
                    }
                    // Send a copy, so slicing again during the upload can't change what is sent.
                    uploadDir.deleteRecursively(); uploadDir.mkdirs()
                    val copy = File(uploadDir, remote)
                    gcode.copyTo(copy, overwrite = true)
                    var shown = -1
                    val r = c.upload(copy, remote, print) { sent, total ->
                        val pct = if (total > 0) (100 * sent / total).toInt() else 100
                        if (pct != shown) {
                            shown = pct
                            _state.update { it.copy(upload = pct / 100f) }
                        }
                    }
                    copy.delete()
                    when {
                        print && r.printStarted -> "Sent ${r.path}. The printer is starting it."
                        print -> "Sent ${r.path}, but the printer didn't start it. Start it from the printer's screen."
                        else -> "Sent ${r.path} to the printer."
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: MoonrakerException) {
                "Couldn't send the G-code: ${e.message}"
            } catch (e: java.io.IOException) {
                "Couldn't send the G-code: ${e.message}"
            }
            _state.update { it.copy(upload = null, uploadName = null, message = msg) }
            poll(link.baseUrl)
        }
    }

    fun pause() = control("pause") { it.pause() }
    fun resume() = control("resume") { it.resume() }
    fun cancel() = control("cancel") { it.cancel() }

    private fun control(what: String, action: (Moonraker) -> Unit) {
        val link = online() ?: return
        _state.update { it.copy(sending = true) }
        viewModelScope.launch {
            val msg = try {
                withContext(Dispatchers.IO) { action(client(link.baseUrl)) }
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: MoonrakerException) {
                "Couldn't $what the print: ${e.message}"
            }
            poll(link.baseUrl)
            _state.update { it.copy(sending = false, message = msg ?: it.message) }
        }
    }

    private companion object {
        const val KEY_ADDRESS = "address"
        const val KEY_BASE_URL = "base_url"
        const val KEY_API = "api_key"
        const val POLL_MS = 2_000L
        const val RETRY_MS = 5_000L
    }
}
