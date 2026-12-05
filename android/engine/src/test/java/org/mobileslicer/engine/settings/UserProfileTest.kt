// SPDX-License-Identifier: AGPL-3.0-or-later
package org.mobileslicer.engine.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

class UserProfileTest {
    private val bundle = File("src/main/assets/settings/elegoo_neptune_4pro.json")

    /**
     * M9 exit test, in code: duplicate a preset into a profile, edit it (settings and start/end
     * G-code with a new placeholder), export it, and import it on "another device" (a separately
     * loaded catalog). Both must give the engine exactly the same settings. Also writes the result
     * for tools/m9_profile_exit.sh to slice.
     */
    @Test fun duplicateEditExportImport() {
        val deviceA = SettingsCatalog.parse(bundle.readText())
        val base = deviceA.preset("normal", "petg")!!
        val elegooStart = Py.str(SettingsResolver(deviceA, base).get("machine_start_gcode"))
        val elegooEnd = Py.str(SettingsResolver(deviceA, base).get("machine_end_gcode"))
        val profile = UserProfile(
            id = "a1", name = "PETG strong", presetId = base.id,
            changes = mapOf(
                "wall_line_count" to 4L,
                "infill_sparse_density" to 25.0,
                "machine_start_gcode" to "$elegooStart\nM117 Printing {material_name} at {material_print_temperature + 5} C",
                "machine_end_gcode" to "$elegooEnd\nM300 S440 P200 ; beep",
            ),
        )
        val file = ProfileFile.encode(profile, deviceA)
        assertTrue(file.contains("\"format\": \"mobileslicer-profile\""))
        assertTrue(file.contains("\"material\": \"petg\""))

        val deviceB = SettingsCatalog.parse(bundle.readText())
        val imported = ProfileFile.decode(file, deviceB, "b1")
        assertEquals(emptyList<String>(), imported.skipped)
        val p = imported.profile
        assertEquals("PETG strong", p.name)
        assertEquals("b1", p.id)
        assertEquals(profile.presetId, p.presetId)
        assertEquals(profile.changes, p.changes)

        val a = SettingsResolver(deviceA, deviceA.preset(profile.presetId), profile.changes).profile()
        val b = SettingsResolver(deviceB, deviceB.preset(p.presetId), p.changes).profile()
        assertEquals(a.settings, b.settings)
        // The new placeholder is worked out: Generic PETG prints at 215 C.
        assertTrue(b["machine_start_gcode"]!!, b["machine_start_gcode"]!!.endsWith("M117 Printing Generic PETG at 220.0 C"))
        assertTrue(b["machine_end_gcode"]!!.endsWith("M300 S440 P200 ; beep"))
        assertEquals("4", b["wall_line_count"])

        File("build").mkdirs()
        File("build/m9-exit-profile.json").writeText(
            org.json.JSONObject().put("id", b.id).put("name", b.name).put("settings", org.json.JSONObject(b.settings)).toString(1)
        )
    }

    @Test fun refusesWhatItCantUse() {
        val c = SettingsCatalog.parse(bundle.readText())
        fun fails(text: String, words: String) {
            try { ProfileFile.decode(text, c, "x"); fail(text) } catch (e: IllegalArgumentException) { assertTrue(e.message!!, e.message!!.contains(words)) }
        }
        fails("not json", "isn't JSON")
        fails("""{"format": "cura"}""", "isn't a MobileSlicer profile")
        fails("""{"format": "mobileslicer-profile", "version": 9, "machine": "elegoo_neptune_4pro"}""", "newer MobileSlicer")
        fails("""{"format": "mobileslicer-profile", "version": 1, "machine": "prusa_mk4", "quality": "normal", "material": "pla"}""", "another printer")
        fails("""{"format": "mobileslicer-profile", "version": 1, "machine": "elegoo_neptune_4pro", "quality": "ultra", "material": "pla"}""", "isn't available")
        // Unknown or invalid settings are left out, and said so.
        val d = ProfileFile.decode(
            """{"format": "mobileslicer-profile", "version": 1, "machine": "elegoo_neptune_4pro", "name": "x", "quality": "fast", "material": "tpu",
               "changes": {"wall_line_count": 3, "no_such_setting": 1, "z_seam_type": "nowhere", "support_enable": true}}""", c, "x")
        assertEquals(listOf("no_such_setting", "z_seam_type"), d.skipped)
        assertEquals(mapOf("support_enable" to true, "wall_line_count" to 3L), d.profile.changes)
        assertEquals("elegoo_neptune_4pro-tpu-fast", d.profile.presetId)
    }

    @Test fun badPlaceholderIsRefused() {
        val c = SettingsCatalog.parse(bundle.readText())
        try {
            SettingsResolver(c, c.preset("normal", "pla")!!, mapOf("machine_start_gcode" to "M104 S{no_such_setting}")).profile(); fail()
        } catch (e: FormulaError) {
            assertTrue(e.message!!.contains("no_such_setting"))
        }
    }
}
