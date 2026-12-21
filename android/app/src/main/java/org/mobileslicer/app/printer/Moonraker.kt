// SPDX-License-Identifier: AGPL-3.0-or-later
package org.mobileslicer.app.printer

import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

/** A failed Moonraker request: [code] is the HTTP status, or 0 when the printer couldn't be reached. */
class MoonrakerException(message: String, val code: Int = 0, cause: Throwable? = null) : IOException(message, cause)

/** Where the printer is, as typed: a host or IP, with an optional scheme and port. */
data class PrinterAddress(val host: String, val port: Int? = null, val https: Boolean = false) {
    /** Base URLs to try, in order: Moonraker's own port first, then the web interface's (Fluidd proxies the API). */
    fun candidates(): List<String> {
        val scheme = if (https) "https" else "http"
        val h = if (':' in host) "[$host]" else host
        return if (port != null) listOf("$scheme://$h:$port")
        else listOf("$scheme://$h:$MOONRAKER_PORT", "$scheme://$h")
    }

    companion object {
        const val MOONRAKER_PORT = 7125

        /** Parses "192.168.1.50", "192.168.1.50:7125", "http://neptune.local/" and the like; null if it isn't an address. */
        fun parse(text: String): PrinterAddress? {
            var t = text.trim()
            if (t.isEmpty()) return null
            var https = false
            val scheme = t.substringBefore("://", "")
            if (scheme.isNotEmpty()) {
                when (scheme.lowercase(Locale.ROOT)) {
                    "http" -> {}
                    "https" -> https = true
                    else -> return null
                }
                t = t.substringAfter("://")
            }
            t = t.substringBefore('/').substringBefore('?').substringBefore('#')
            val host: String
            var portText: String? = null
            if (t.startsWith("[")) {  // [IPv6]:port
                val end = t.indexOf(']')
                if (end < 0) return null
                host = t.substring(1, end)
                val rest = t.substring(end + 1)
                if (rest.isNotEmpty()) {
                    if (!rest.startsWith(":")) return null
                    portText = rest.substring(1)
                }
                if (!host.all { it.isLetterOrDigit() || it == ':' || it == '.' } || host.isEmpty()) return null
            } else {
                if (t.count { it == ':' } > 1) return null
                host = t.substringBefore(':')
                if (':' in t) portText = t.substringAfter(':')
                if (host.isEmpty() || !host.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '.' || it == '-' || it == '_' }) return null
            }
            val port = portText?.let { p -> p.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null }
            return PrinterAddress(host, port, https)
        }
    }
}

/** Moonraker's own view: is Klipper connected, and in what state. */
data class ServerInfo(val klippyConnected: Boolean, val klippyState: String, val moonrakerVersion: String)

data class PrinterInfo(val state: String, val stateMessage: String, val hostname: String, val klipperVersion: String)

data class Heater(val temperature: Float, val target: Float)

/** One poll of the printer. [state] is print_stats.state: standby, printing, paused, complete, cancelled or error. */
data class PrinterStatus(
    /** Klipper's state: ready, startup, shutdown, error (or disconnected). */
    val klippyState: String,
    val klippyMessage: String = "",
    val state: String = "",
    val filename: String = "",
    /** Share of the file printed, 0–1, by position in the file. */
    val progress: Float = 0f,
    /** Seconds spent printing (pauses excluded). */
    val printDuration: Float = 0f,
    val totalDuration: Float = 0f,
    val message: String = "",
    val nozzle: Heater? = null,
    val bed: Heater? = null,
) {
    val ready get() = klippyState == "ready"
    /** A job is running or paused, so starting another would be refused. */
    val busy get() = state == "printing" || state == "paused"
}

data class UploadResult(val path: String, val printStarted: Boolean)

/**
 * A small client for Moonraker's HTTP API (the API behind Fluidd and Mainsail).
 * [open] makes the connection, so the app can send it over the Wi-Fi network and tests can use a plain one.
 */
class Moonraker(
    val baseUrl: String,
    private val apiKey: String? = null,
    private val open: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
    private val connectTimeoutMs: Int = 5_000,
    private val readTimeoutMs: Int = 10_000,
) {
    fun serverInfo(): ServerInfo {
        val r = get("/server/info").result()
        return ServerInfo(
            klippyConnected = r.optBoolean("klippy_connected", false),
            klippyState = r.optString("klippy_state", "disconnected"),
            moonrakerVersion = r.optString("moonraker_version", ""),
        )
    }

    fun printerInfo(): PrinterInfo {
        val r = get("/printer/info").result()
        return PrinterInfo(
            state = r.optString("state", ""),
            stateMessage = r.optString("state_message", "").trim(),
            hostname = r.optString("hostname", ""),
            klipperVersion = r.optString("software_version", ""),
        )
    }

    /** Temperatures and job progress. When Klipper isn't ready, only [PrinterStatus.klippyState] is filled in. */
    fun status(): PrinterStatus {
        val query = "webhooks=state,state_message&extruder=temperature,target&heater_bed=temperature,target" +
            "&print_stats=state,filename,print_duration,total_duration,message&virtual_sdcard=progress"
        val status = try {
            get("/printer/objects/query?$query").result().getJSONObject("status")
        } catch (e: MoonrakerException) {
            // Moonraker answers but Klipper isn't connected (starting up, firmware restart, shut down).
            if (e.code == 0 || e.code == 401) throw e
            val info = serverInfo()
            return PrinterStatus(klippyState = if (info.klippyConnected) info.klippyState else "disconnected")
        } catch (e: JSONException) {
            throw MoonrakerException("The printer sent a reply MobileSlicer doesn't understand.", cause = e)
        }
        val web = status.optJSONObject("webhooks")
        val stats = status.optJSONObject("print_stats")
        return PrinterStatus(
            klippyState = web?.optString("state", "ready") ?: "ready",
            klippyMessage = web?.optString("state_message", "")?.trim() ?: "",
            state = stats?.optString("state", "") ?: "",
            filename = stats?.optString("filename", "") ?: "",
            progress = status.optJSONObject("virtual_sdcard")?.optDouble("progress", 0.0)?.toFloat() ?: 0f,
            printDuration = stats?.optDouble("print_duration", 0.0)?.toFloat() ?: 0f,
            totalDuration = stats?.optDouble("total_duration", 0.0)?.toFloat() ?: 0f,
            message = stats?.optString("message", "") ?: "",
            nozzle = status.optJSONObject("extruder")?.heater(),
            bed = status.optJSONObject("heater_bed")?.heater(),
        )
    }

    /** The G-code commands Klipper offers on this printer (name to help text), for checking before a print that needs one. */
    fun gcodeHelp(): Map<String, String> {
        val r = get("/printer/gcode/help").result()
        return r.keys().asSequence().associate { it.uppercase(Locale.ROOT) to r.optString(it, "") }
    }

    /** The slicer's time estimate Moonraker read from the file's header, in seconds. */
    fun estimatedTime(filename: String): Float? = try {
        get("/server/files/metadata?filename=${enc(filename)}").result().optDouble("estimated_time", Double.NaN)
            .takeIf { !it.isNaN() }?.toFloat()
    } catch (e: MoonrakerException) {
        if (e.code == 0) throw e
        null
    }

    /**
     * Uploads [file] to the printer's G-code folder as [name], and starts printing it when [print] is set
     * (Moonraker refuses to start if a job is already running). [onProgress] gets bytes sent and the total.
     */
    fun upload(file: File, name: String, print: Boolean, onProgress: (Long, Long) -> Unit = { _, _ -> }): UploadResult {
        val boundary = "----MobileSlicer" + System.nanoTime().toString(16)
        val safeName = safeFileName(name)
        val head = buildString {
            for ((k, v) in listOf("root" to "gcodes", "print" to if (print) "true" else "false")) {
                append("--$boundary\r\nContent-Disposition: form-data; name=\"$k\"\r\n\r\n$v\r\n")
            }
            append("--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"$safeName\"\r\n")
            append("Content-Type: application/octet-stream\r\n\r\n")
        }.toByteArray(Charsets.UTF_8)
        val tail = "\r\n--$boundary--\r\n".toByteArray(Charsets.UTF_8)
        val size = file.length()
        val total = head.size + size + tail.size

        val c = connect("/server/files/upload", "POST")
        // Moonraker parses metadata after the upload; give a large file time.
        c.readTimeout = maxOf(readTimeoutMs, 120_000)
        c.doOutput = true
        c.setFixedLengthStreamingMode(total)
        c.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        val json = exchange(c) {
            c.outputStream.use { out ->
                out.write(head)
                var sent = 0L
                onProgress(0, size)
                file.inputStream().use { input ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        sent += n
                        onProgress(sent, size)
                    }
                }
                out.write(tail)
            }
        }
        // Newer Moonraker: {"item": {"path": ...}, "print_started": true}; older: {"result": "name.gcode"}.
        val item = json.optJSONObject("item") ?: json.optJSONObject("result")?.optJSONObject("item")
        val path = item?.optString("path") ?: json.optString("result", safeName)
        val started = json.optBoolean("print_started", json.optJSONObject("result")?.optBoolean("print_started", print) ?: print)
        return UploadResult(path.ifEmpty { safeName }, started)
    }

    fun startPrint(filename: String) { post("/printer/print/start?filename=${enc(filename)}") }
    fun pause() { post("/printer/print/pause") }
    fun resume() { post("/printer/print/resume") }
    fun cancel() { post("/printer/print/cancel") }

    // ------------------------------------------------------------------ plumbing

    private fun get(path: String): JSONObject = connect(path, "GET").let { c -> exchange(c) {} }
    private fun post(path: String): JSONObject = connect(path, "POST").let { c ->
        c.doOutput = true
        c.setFixedLengthStreamingMode(0)
        exchange(c) { c.outputStream.close() }
    }

    private fun connect(path: String, method: String): HttpURLConnection {
        val c = try {
            open(URL(baseUrl.trimEnd('/') + path))
        } catch (e: MoonrakerException) {
            throw e
        } catch (e: IOException) {
            throw unreachable(e)
        }
        c.requestMethod = method
        c.connectTimeout = connectTimeoutMs
        c.readTimeout = readTimeoutMs
        c.useCaches = false
        c.instanceFollowRedirects = false
        c.setRequestProperty("Accept", "application/json")
        if (!apiKey.isNullOrBlank()) c.setRequestProperty("X-Api-Key", apiKey.trim())
        return c
    }

    /** Runs [send], then reads the JSON reply; turns HTTP and network errors into [MoonrakerException]. */
    private fun exchange(c: HttpURLConnection, send: () -> Unit): JSONObject {
        try {
            send()
            val code = c.responseCode
            val body = (if (code >= 400) c.errorStream else c.inputStream)?.use { it.readBytes().toString(Charsets.UTF_8) } ?: ""
            if (code >= 400) throw httpError(code, body)
            return try {
                JSONObject(body)
            } catch (e: JSONException) {
                throw MoonrakerException("This doesn't look like a Moonraker printer (it didn't answer in JSON).", code, e)
            }
        } catch (e: MoonrakerException) {
            throw e
        } catch (e: IOException) {
            throw unreachable(e)
        } finally {
            c.disconnect()
        }
    }

    private fun httpError(code: Int, body: String): MoonrakerException {
        val detail = try {
            JSONObject(body).optJSONObject("error")?.optString("message")?.trim()
        } catch (e: JSONException) {
            null
        }
        val text = when (code) {
            401 -> "The printer asks for an API key (Moonraker refused the request)."
            // Moonraker won't replace or delete the file it is printing.
            403 -> if (detail != null && ("loaded" in detail || "in use" in detail))
                "The printer is using a file with this name right now, so it won't replace it. Wait for the print to finish, or cancel it."
            else detail?.takeIf { it.isNotEmpty() } ?: "The printer refused the request."
            404 -> detail?.takeIf { it.isNotEmpty() } ?: "The printer doesn't know this request (not found)."
            else -> detail?.takeIf { it.isNotEmpty() } ?: "The printer answered with error $code."
        }
        return MoonrakerException(text, code)
    }

    private fun unreachable(e: IOException) =
        MoonrakerException("Couldn't reach the printer at $baseUrl: ${e.message ?: e.javaClass.simpleName}", 0, e)

    private fun JSONObject.result(): JSONObject = optJSONObject("result")
        ?: throw MoonrakerException("This doesn't look like a Moonraker printer (no result in its reply).")

    private fun JSONObject.heater() = Heater(optDouble("temperature", 0.0).toFloat(), optDouble("target", 0.0).toFloat())

    companion object {
        fun enc(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

        /** A name Moonraker and the printer's screen will both accept. */
        fun safeFileName(name: String): String {
            val base = name.trim().replace(Regex("[^A-Za-z0-9._ -]"), "_").trim().trimStart('.')
            val withExt = if (base.lowercase(Locale.ROOT).endsWith(".gcode")) base else "$base.gcode"
            return if (withExt == ".gcode" || withExt.isBlank()) "model.gcode" else withExt
        }
    }
}
