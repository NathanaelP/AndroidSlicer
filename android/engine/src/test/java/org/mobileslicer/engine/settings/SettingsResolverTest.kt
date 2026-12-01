// SPDX-License-Identifier: AGPL-3.0-or-later
package org.mobileslicer.engine.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mobileslicer.engine.Profile
import java.io.File

class SettingsResolverTest {
    private val catalog = SettingsCatalog.parse(File("src/main/assets/settings/elegoo_neptune_4pro.json").readText())
    private val flat = File("src/main/assets/profiles").listFiles { f -> f.extension == "json" }!!
        .map { Profile.parseJson(it.readText()) }

    /** With no changes, the app must produce exactly the profiles the desktop script built. */
    @Test fun reproducesTheDesktopProfiles() {
        assertEquals(3, catalog.presets.size)
        for (expected in flat) {
            val got = SettingsResolver(catalog, catalog.preset(expected.id)).profile()
            assertEquals(expected.id, got.id)
            assertEquals(expected.name, got.name)
            assertEquals(expected.machine, got.machine)
            assertEquals(expected.material, got.material)
            assertEquals(expected.materialDensity, got.materialDensity, 0.0)
            assertEquals(expected.settings.keys, got.settings.keys)
            val diff = expected.settings.filter { (k, v) -> got.settings[k] != v }
                .map { (k, v) -> "$k: desktop '$v', app '${got.settings[k]}'" }
            assertTrue("${expected.id}: ${diff.size} differ\n" + diff.take(20).joinToString("\n"), diff.isEmpty())
        }
    }

    @Test fun aChangeFlowsIntoDependentSettings() {
        val normal = catalog.presets.first { it.quality == "Normal" }
        val base = SettingsResolver(catalog, normal).profile()
        val r = SettingsResolver(catalog, normal, mapOf("infill_sparse_density" to 25.0, "material_print_temperature" to 215.0))
        val p = r.profile()
        assertEquals("25.0", p["infill_sparse_density"])
        // Grid infill's line distance scales with 1 / density (15% in the preset).
        assertEquals(base.float("infill_line_distance")!! * 15 / 25, p.float("infill_line_distance")!!, 1e-4f)
        // Formulas reading the print temperature follow it, and the start G-code too.
        assertEquals("215.0", p["cool_min_temperature"])
        assertTrue(p["machine_start_gcode"]!!.lines().any { it.startsWith("M109 S215") })
        assertNotEquals(base["infill_line_distance"], p["infill_line_distance"])
        assertEquals(15.0, Py.asDouble(r.withoutUser("infill_sparse_density")), 0.0)
    }

    /** Changes resolved by the desktop script (profiles/make_resolver_fixture.py) must match the app's. */
    @Test fun matchesTheDesktopResolverWithChanges() {
        val cases = org.json.JSONArray(File("src/test/resources/resolver-cases.json").readText())
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val u = c.getJSONObject("user")
            val user = u.keys().asSequence().associateWith { Node.jsonValue(u.get(it)) }
            val got = SettingsResolver(catalog, catalog.preset(c.getString("preset")), user).profile().settings
            val want = c.getJSONObject("settings")
            val diff = want.keys().asSequence().filter { got[it] != want.getString(it) }
                .map { "$it: desktop '${want.getString(it)}', app '${got[it]}'" }.toList()
            assertTrue("case $i $user: ${diff.size} differ\n" + diff.take(20).joinToString("\n"), diff.isEmpty())
            assertEquals(want.length(), got.size)
        }
    }

    @Test fun enabledAndChecks() {
        val normal = catalog.presets.first { it.quality == "Normal" }
        assertFalse(SettingsResolver(catalog, normal).enabled("support_type"))
        assertTrue(SettingsResolver(catalog, normal, mapOf("support_enable" to true)).enabled("support_type"))
        val hot = SettingsResolver(catalog, normal, mapOf("material_print_temperature" to 400.0)).check("material_print_temperature")
        assertTrue(hot != null)
        assertEquals(null, SettingsResolver(catalog, normal).check("material_print_temperature"))
        val neg = SettingsResolver(catalog, normal, mapOf("infill_sparse_density" to -5.0)).check("infill_sparse_density")
        assertTrue(neg!!.error)
    }

    @Test fun fastEnough() {
        val t0 = System.nanoTime()
        val c = SettingsCatalog.parse(File("src/main/assets/settings/elegoo_neptune_4pro.json").readText())
        val t1 = System.nanoTime()
        repeat(20) { SettingsResolver(c, c.presets[it % 3], mapOf("infill_sparse_density" to it.toDouble())).profile() }
        val t2 = System.nanoTime()
        println("catalog parse ${(t1 - t0) / 1_000_000} ms, resolve ${(t2 - t1) / 20 / 1_000_000.0} ms each")
    }

    /**
     * M8 exit test, first half: five changes resolved the app's way, written out for
     * tools/m8_settings_exit.sh to slice with the desktop engine and check in the G-code.
     */
    @Test fun writesTheExitTestProfile() {
        val changes = mapOf(
            "layer_height" to 0.25,
            "material_print_temperature" to 215.0,
            "material_bed_temperature" to 65.0,
            "support_enable" to true,
            "adhesion_type" to "none",
            "wall_line_count" to 4L,
        )
        val p = SettingsResolver(catalog, catalog.presets.first { it.quality == "Normal" }, changes).profile()
        val o = org.json.JSONObject()
            .put("id", p.id).put("name", p.name).put("quality", p.quality).put("machine", p.machine)
            .put("material", p.material).put("material_density", p.materialDensity)
            .put("changes", org.json.JSONObject(changes.mapValues { Py.str(it.value) }))
            .put("settings", org.json.JSONObject(p.settings))
        File("build").mkdirs()
        File("build/m8-exit-profile.json").writeText(o.toString(1))
        // Part 2: settings only the full list offers.
        val more = mapOf(
            "retraction_amount" to 1.0,
            "retraction_hop_enabled" to true,
            "retraction_hop" to 0.4,
            "cool_fan_speed" to 70.0,
            "ironing_enabled" to true,
        )
        val p2 = SettingsResolver(catalog, catalog.presets.first { it.quality == "Normal" }, more).profile()
        File("build/m8-exit-profile-2.json").writeText(
            org.json.JSONObject().put("id", p2.id).put("name", p2.name).put("quality", p2.quality).put("machine", p2.machine)
                .put("material", p2.material).put("material_density", p2.materialDensity)
                .put("changes", org.json.JSONObject(more.mapValues { Py.str(it.value) }))
                .put("settings", org.json.JSONObject(p2.settings)).toString(1)
        )
    }

    /** The full settings list evaluates every setting's enabled and limit formulas; none may fail. */
    @Test fun everyEnabledAndLimitFormulaEvaluates() {
        val failures = mutableListOf<String>()
        for (preset in catalog.presets) {
            for (changes in listOf(emptyMap(), mapOf("support_enable" to true, "adhesion_type" to "raft", "magic_spiralize" to true))) {
                val r = SettingsResolver(catalog, preset, changes)
                for (d in catalog.settings.values) {
                    for ((what, node) in listOf("enabled" to d.enabled, "min" to d.min, "max" to d.max, "min_warn" to d.minWarn, "max_warn" to d.maxWarn)) {
                        if (node == null) continue
                        try { r.evaluate(node) } catch (e: FormulaError) { failures += "${preset.id} ${d.key}.$what: ${e.message}" }
                    }
                }
            }
        }
        assertTrue(failures.size.toString() + "\n" + failures.distinct().take(30).joinToString("\n"), failures.isEmpty())
    }

    @Test fun parsesUserValues() {
        assertEquals(12.5, catalog.parseUserValue("infill_sparse_density", "12,5"))
        assertEquals(3L, catalog.parseUserValue("wall_line_count", "3"))
        assertEquals(null, catalog.parseUserValue("wall_line_count", "3.5"))
        assertEquals(true, catalog.parseUserValue("support_enable", "true"))
        assertEquals("random", catalog.parseUserValue("z_seam_type", "random"))
        assertEquals(null, catalog.parseUserValue("z_seam_type", "nowhere"))
    }

    /** Python's repr(float), checked against values printed by Python itself. */
    @Test fun floatReprMatchesPython() {
        val cases = mapOf(
        "0.1" to 0.1,
        "0.15" to 0.15,
        "0.2" to 0.2,
        "1e-05" to 1e-05,
        "0.0001" to 0.0001,
        "1e+16" to 1e+16,
        "1.5e+16" to 1.5e+16,
        "123456789012345.6" to 123456789012345.6,
        "0.3333333333333333" to 0.3333333333333333,
        "0.6666666666666666" to 0.6666666666666666,
        "100.0" to 100.0,
        "0.42" to 0.42,
        "0.30000000000000004" to 0.30000000000000004,
        "0.00030000000000000003" to 0.00030000000000000003,
        "5e-324" to 5e-324,
        "1.7976931348623157e+308" to 1.7976931348623157e+308,
        "-0.0" to -0.0,
        "-2.5" to -2.5,
        "45.0" to 45.0,
        "0.8999999999999999" to 0.8999999999999999,
        "9999999999999998.0" to 9999999999999998.0,
        "1e+22" to 1e+22,
        "0.000123" to 0.000123,
        "-352.3344703336753" to -352.3344703336753,
        "-698.3016521509962" to -698.3016521509962,
        "301.8689460797075" to 301.8689460797075,
        "-855.1274266649145" to -855.1274266649145,
        "71.76400861337834" to 71.76400861337834,
        "-268.622166174829" to -268.622166174829,
        "-884.0021504505864" to -884.0021504505864,
        "14.871466378840523" to 14.871466378840523,
        "-925.0086831160303" to -925.0086831160303,
        "-132.70863267522827" to -132.70863267522827,
        "-860.2891528507621" to -860.2891528507621,
        "-818.5739733122699" to -818.5739733122699,
        "-150.96162171497213" to -150.96162171497213,
        "653.7042493440761" to 653.7042493440761,
        "-752.3960777007088" to -752.3960777007088,
        "223238964607.01453" to 223238964607.01453,
        "5.829969044604073e-08" to 5.829969044604073e-08,
        "5771.029486174986" to 5771.029486174986,
        "0.0049589313389771465" to 0.0049589313389771465,
        "4.6582680617756275e+17" to 4.6582680617756275e+17,
        "13317.48164416051" to 13317.48164416051,
        "1.4425508335743754e-06" to 1.4425508335743754e-06,
        "570913689.6467344" to 570913689.6467344,
        "0.0008161263591200314" to 0.0008161263591200314,
        "1030557124.4359136" to 1030557124.4359136,
        "638.913468926184" to 638.913468926184,
        "9743057599473.338" to 9743057599473.338,
        "6.2788974973323135e-09" to 6.2788974973323135e-09,
        "6190095.931735539" to 6190095.931735539,
        "68039.99731817859" to 68039.99731817859,
        )
        for ((text, v) in cases) assertEquals(text, Py.floatRepr(v))
        assertEquals("[1, 2.0, 'a', (3,), None, True]", Py.repr(listOf(1L, 2.0, "a", PyTuple(listOf(3L)), null, true)))
        assertEquals("\"it's\"", Py.repr("it's"))
    }

    @Test fun pythonSemantics() {
        fun ev(tree: String) = Evaluator({ throw FormulaError(it) }, emptyMap()).evaluate(Node.parse(org.json.JSONArray(tree)))
        assertEquals(2.5, ev("""["bin", "/", ["c", 5], ["c", 2]]"""))
        assertEquals(-3L, ev("""["bin", "//", ["c", -5], ["c", 2]]"""))
        assertEquals(1L, ev("""["bin", "%", ["c", -5], ["c", 3]]"""))
        assertEquals(0.5, ev("""["bin", "**", ["c", 2], ["c", -1]]"""))
        assertEquals(8L, ev("""["bin", "**", ["c", 2], ["c", 3]]"""))
        assertEquals(2L, ev("""["call", ["n", "round"], [["c", 2.5]], {}]"""))
        assertEquals(2.67, ev("""["call", ["n", "round"], [["c", 2.675], ["c", 2]], {}]"""))
        assertEquals(3L, ev("""["call", ["math", "ceil"], [["c", 2.1]], {}]"""))
        assertEquals(true, ev("""["cmp", ["c", 1], ["==", "<"], [["c", 1.0], ["c", 2]]]"""))
        assertEquals(0L, ev("""["and", [["c", 3], ["c", 0], ["c", 5]]]"""))
        assertEquals("brim", ev("""["call", ["n", "min"], [["list", [["c", "skirt"], ["c", "brim"]]]], {"key": ["index", ["tuple", [["c", "raft"], ["c", "brim"], ["c", "skirt"], ["c", "none"]]]]}]"""))
        assertEquals(listOf(2L, 6L), ev("""["comp", ["bin", "*", ["n", "x"], ["c", 2]], [["x", ["list", [["c", 1], ["c", 2], ["c", 3]]], [["cmp", ["n", "x"], ["!="], [["c", 2]]]]]]]""").let { (it as List<*>).take(2) })
    }
}
