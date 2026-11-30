// SPDX-License-Identifier: AGPL-3.0-or-later
package org.mobileslicer.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mobileslicer.app.ui.listedSettings
import org.mobileslicer.engine.settings.SettingsCatalog
import java.io.File

class AllSettingsTest {
    private val catalog = SettingsCatalog.parse(File("../engine/src/main/assets/settings/elegoo_neptune_4pro.json").readText())

    @Test fun listsEditableSettingsOnly() {
        val listed = listedSettings(catalog)
        val keys = listed.map { it.key }.toSet()
        // The printer's own settings, the second extruder and command-line settings stay out.
        assertFalse("machine_width" in keys)
        assertFalse("machine_start_gcode" in keys)
        assertFalse("mesh_rotation_matrix" in keys)
        assertFalse(listed.any { it.category == "dual" })
        // Everyday settings are there, and every listed type has an editor.
        for (k in listOf("retraction_amount", "ironing_enabled", "retraction_hop_enabled", "support_infill_rate", "support_wall_count", "z_seam_type", "speed_print"))
            assertTrue(k, k in keys)
        assertTrue(listed.all { it.type in setOf("float", "int", "bool", "enum") })
        // Every enum has options to choose from.
        assertTrue(listed.filter { it.type == "enum" }.all { it.options.isNotEmpty() })
        println("${listed.size} settings listed")
        assertTrue(listed.size in 400..650)
        assertEquals(listed.size, keys.size)
    }
}
