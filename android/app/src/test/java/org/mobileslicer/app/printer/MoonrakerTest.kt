// SPDX-License-Identifier: AGPL-3.0-or-later
package org.mobileslicer.app.printer

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.InetSocketAddress
import java.net.URLDecoder

/** A fake Moonraker speaking the documented HTTP API, enough to check the client end to end. */
class FakeMoonraker : AutoCloseable {
    val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    val port get() = server.address.port
    val requests = mutableListOf<String>()

    var klippyState = "ready"
    var printState = "standby"
    var printFile = ""
    var apiKey: String? = null
    var oldUploadReply = false
    var uploaded: ByteArray? = null
    var uploadFields = mutableMapOf<String, String>()
    var uploadName: String? = null

    init {
        server.createContext("/") { ex -> handle(ex) }
        server.start()
    }

    override fun close() = server.stop(0)

    private fun handle(ex: HttpExchange) {
        val path = ex.requestURI.rawPath
        val query = ex.requestURI.rawQuery ?: ""
        requests += "${ex.requestMethod} $path" + if (query.isNotEmpty()) "?$query" else ""
        val key = apiKey
        if (key != null && ex.requestHeaders.getFirst("X-Api-Key") != key) {
            return reply(ex, 401, """{"error": {"code": 401, "message": "Unauthorized"}}""")
        }
        when {
            path == "/server/info" -> reply(ex, 200, """{"result": {"klippy_connected": ${klippyState != "disconnected"},
                "klippy_state": "$klippyState", "moonraker_version": "v0.8.0-fake", "api_version_string": "1.4.0"}}""")
            path == "/printer/info" -> reply(ex, 200, """{"result": {"state": "$klippyState", "state_message": "Printer is ready\n",
                "hostname": "neptune", "software_version": "v0.12.0-fake"}}""")
            path == "/printer/objects/query" -> {
                if (klippyState != "ready") return reply(ex, 503, """{"error": {"code": 503, "message": "Klippy Host not connected"}}""")
                reply(ex, 200, """{"result": {"eventtime": 1.0, "status": {
                    "webhooks": {"state": "ready", "state_message": "Printer is ready"},
                    "extruder": {"temperature": 209.6, "target": 210.0},
                    "heater_bed": {"temperature": 59.9, "target": 60.0},
                    "print_stats": {"state": "$printState", "filename": "$printFile", "print_duration": 120.5,
                        "total_duration": 300.0, "message": ""},
                    "virtual_sdcard": {"progress": 0.25}}}}""")
            }
            path == "/printer/gcode/help" -> reply(ex, 200, """{"result": {"SET_PRESSURE_ADVANCE": "Set pressure advance parameters",
                "TUNING_TOWER": "Tool to adjust a parameter at each Z height", "G1": ""}}""")
            path == "/server/files/metadata" -> {
                val name = URLDecoder.decode(query.substringAfter("filename="), "UTF-8")
                if (name == printFile) reply(ex, 200, """{"result": {"filename": "$name", "estimated_time": 448}}""")
                else reply(ex, 404, """{"error": {"code": 404, "message": "Metadata not available for <$name>"}}""")
            }
            path == "/server/files/upload" && ex.requestMethod == "POST" -> upload(ex)
            path == "/printer/print/start" && ex.requestMethod == "POST" -> {
                printFile = URLDecoder.decode(query.substringAfter("filename="), "UTF-8")
                printState = "printing"
                reply(ex, 200, """{"result": "ok"}""")
            }
            path in setOf("/printer/print/pause", "/printer/print/resume", "/printer/print/cancel") && ex.requestMethod == "POST" -> {
                printState = when (path.substringAfterLast('/')) { "pause" -> "paused"; "resume" -> "printing"; else -> "cancelled" }
                reply(ex, 200, """{"result": "ok"}""")
            }
            else -> reply(ex, 404, """{"error": {"code": 404, "message": "Not Found"}}""")
        }
    }

    private fun upload(ex: HttpExchange) {
        val boundary = ex.requestHeaders.getFirst("Content-Type").substringAfter("boundary=")
        val body = ex.requestBody.readBytes()
        // Split the multipart body on the boundary (ISO-8859-1 keeps bytes 1:1).
        val text = String(body, Charsets.ISO_8859_1)
        for (part in text.split("--$boundary").drop(1)) {
            if (part.startsWith("--")) break
            val headers = part.substringBefore("\r\n\r\n")
            val content = part.substringAfter("\r\n\r\n").removeSuffix("\r\n")
            val name = Regex("name=\"([^\"]+)\"").find(headers)!!.groupValues[1]
            if (name == "file") {
                uploadName = Regex("filename=\"([^\"]+)\"").find(headers)!!.groupValues[1]
                uploaded = content.toByteArray(Charsets.ISO_8859_1)
            } else uploadFields[name] = content
        }
        // Moonraker won't overwrite the file being printed.
        if (uploadName == printFile && printState in setOf("printing", "paused")) {
            return reply(ex, 403, """{"error": {"code": 403, "message": "File is loaded, upload not permitted"}}""")
        }
        val print = uploadFields["print"] == "true"
        if (print) { printState = "printing"; printFile = uploadName!! }
        if (oldUploadReply) reply(ex, 201, """{"result": "$uploadName"}""")
        else reply(ex, 201, """{"item": {"path": "$uploadName", "root": "gcodes"}, "print_started": $print,
            "print_queued": false, "action": "create_file"}""")
    }

    private fun reply(ex: HttpExchange, code: Int, json: String) {
        val bytes = json.toByteArray()
        ex.responseHeaders.add("Content-Type", "application/json")
        ex.sendResponseHeaders(code, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }
}

class MoonrakerTest {
    private lateinit var fake: FakeMoonraker
    private lateinit var client: Moonraker

    @Before fun setUp() {
        fake = FakeMoonraker()
        client = Moonraker("http://127.0.0.1:${fake.port}")
    }

    @After fun tearDown() = fake.close()

    @Test fun parsesAddresses() {
        assertEquals(PrinterAddress("192.168.1.50"), PrinterAddress.parse(" 192.168.1.50 "))
        assertEquals(listOf("http://192.168.1.50:7125", "http://192.168.1.50"), PrinterAddress.parse("192.168.1.50")!!.candidates())
        assertEquals(PrinterAddress("192.168.1.50", 7125), PrinterAddress.parse("192.168.1.50:7125"))
        assertEquals(PrinterAddress("neptune.local", 80), PrinterAddress.parse("http://neptune.local:80/#/"))
        assertEquals(listOf("https://printer:7125", "https://printer"), PrinterAddress.parse("https://printer/fluidd")!!.candidates())
        assertEquals(PrinterAddress("fe80::1", 7125), PrinterAddress.parse("[fe80::1]:7125"))
        assertEquals("http://[fe80::1]:7125", PrinterAddress.parse("[fe80::1]:7125")!!.candidates().single())
        for (bad in listOf("", "   ", "ftp://x", "a b", "host:0", "host:99999", "host:x", "1:2:3", "[fe80::1")) {
            assertNull(bad, PrinterAddress.parse(bad))
        }
    }

    @Test fun readsServerAndPrinterInfo() {
        val s = client.serverInfo()
        assertTrue(s.klippyConnected)
        assertEquals("ready", s.klippyState)
        val p = client.printerInfo()
        assertEquals("neptune", p.hostname)
        assertEquals("Printer is ready", p.stateMessage)
    }

    @Test fun readsStatus() {
        fake.printState = "printing"; fake.printFile = "bust.gcode"
        val st = client.status()
        assertTrue(st.ready)
        assertTrue(st.busy)
        assertEquals("bust.gcode", st.filename)
        assertEquals(0.25f, st.progress, 1e-6f)
        assertEquals(120.5f, st.printDuration, 1e-3f)
        assertEquals(209.6f, st.nozzle!!.temperature, 1e-3f)
        assertEquals(60f, st.bed!!.target, 1e-3f)
        assertEquals(448f, client.estimatedTime("bust.gcode"))
        assertNull(client.estimatedTime("other.gcode"))
    }

    @Test fun statusWhenKlipperIsNotReady() {
        fake.klippyState = "startup"
        val st = client.status()
        assertEquals("startup", st.klippyState)
        assertFalse(st.ready)
        assertNull(st.nozzle)
        fake.klippyState = "disconnected"
        assertEquals("disconnected", client.status().klippyState)
    }

    @Test fun uploadsAndStarts() {
        val gcode = File.createTempFile("job", ".gcode")
        try {
            // Binary-safe: every byte value, more than one 64 KB chunk.
            val data = ByteArray(200_000) { (it * 31).toByte() }
            gcode.writeBytes(data)
            var last = 0L to 0L
            val r = client.upload(gcode, "My bust (v2).gcode", print = true) { sent, total -> last = sent to total }
            assertEquals("My bust _v2_.gcode", fake.uploadName)
            assertTrue(data.contentEquals(fake.uploaded))
            assertEquals("gcodes", fake.uploadFields["root"])
            assertEquals("true", fake.uploadFields["print"])
            assertEquals(data.size.toLong() to data.size.toLong(), last)
            assertEquals("My bust _v2_.gcode", r.path)
            assertTrue(r.printStarted)
            assertTrue(client.status().busy)
        } finally {
            gcode.delete()
        }
    }

    @Test fun uploadOnlyWithAnOlderMoonraker() {
        fake.oldUploadReply = true
        val gcode = File.createTempFile("job", ".gcode").apply { writeText("G28\n") }
        try {
            val r = client.upload(gcode, "cube", print = false)
            assertEquals("cube.gcode", r.path)
            assertFalse(r.printStarted)
            assertEquals("false", fake.uploadFields["print"])
            assertEquals("standby", client.status().state)
            client.startPrint("cube.gcode")
            assertEquals("POST /printer/print/start?filename=cube.gcode", fake.requests.last())
        } finally {
            gcode.delete()
        }
    }

    @Test fun wontReplaceTheFileBeingPrinted() {
        fake.printState = "printing"; fake.printFile = "bust.gcode"
        val gcode = File.createTempFile("job", ".gcode").apply { writeText("G28\n") }
        try {
            client.upload(gcode, "bust.gcode", print = false); fail()
        } catch (e: MoonrakerException) {
            assertEquals(403, e.code)
            assertTrue(e.message!!.contains("won't replace it"))
        } finally {
            gcode.delete()
        }
    }

    @Test fun pausesResumesCancels() {
        fake.printState = "printing"
        client.pause(); assertEquals("paused", client.status().state)
        client.resume(); assertEquals("printing", client.status().state)
        client.cancel(); assertEquals("cancelled", client.status().state)
        assertTrue(fake.requests.containsAll(listOf("POST /printer/print/pause", "POST /printer/print/resume", "POST /printer/print/cancel")))
    }

    @Test fun apiKey() {
        fake.apiKey = "secret"
        try {
            client.serverInfo(); fail()
        } catch (e: MoonrakerException) {
            assertEquals(401, e.code)
            assertTrue(e.message!!.contains("API key"))
        }
        try {
            client.status(); fail()  // not mistaken for "Klipper not ready"
        } catch (e: MoonrakerException) {
            assertEquals(401, e.code)
        }
        assertTrue(Moonraker(client.baseUrl, apiKey = "secret").serverInfo().klippyConnected)
    }

    @Test fun unreachableAndNotMoonraker() {
        val closed = fake.port
        fake.close()
        try {
            Moonraker("http://127.0.0.1:$closed", connectTimeoutMs = 1000).serverInfo(); fail()
        } catch (e: MoonrakerException) {
            assertEquals(0, e.code)
            assertTrue(e.message!!.startsWith("Couldn't reach the printer"))
        }
        val web = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        web.createContext("/") { ex ->
            val b = "<html>router</html>".toByteArray(); ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) }
        }
        web.start()
        try {
            Moonraker("http://127.0.0.1:${web.address.port}").serverInfo(); fail()
        } catch (e: MoonrakerException) {
            assertTrue(e.message!!.contains("doesn't look like a Moonraker"))
        } finally {
            web.stop(0)
        }
        fake = FakeMoonraker()  // for tearDown
    }

    @Test fun listsGcodeCommands() {
        val help = client.gcodeHelp()
        assertTrue("SET_PRESSURE_ADVANCE" in help)
        assertFalse("SET_RETRACTION" in help)
    }

    @Test fun fileNames() {
        assertEquals("Antwon_Close_Up.gcode", Moonraker.safeFileName("Antwon_Close_Up.gcode"))
        assertEquals("a_b.gcode", Moonraker.safeFileName("a/b"))
        assertEquals("model.gcode", Moonraker.safeFileName("..."))
        assertEquals("x%20y.gcode", Moonraker.enc("x y.gcode"))
    }
}
