// SPDX-License-Identifier: AGPL-3.0-or-later
package org.mobileslicer.app.settings

import android.content.SharedPreferences
import org.json.JSONObject
import org.mobileslicer.engine.Profile
import org.mobileslicer.engine.settings.FormulaError
import org.mobileslicer.engine.settings.Py
import org.mobileslicer.engine.settings.SettingsCatalog
import org.mobileslicer.engine.settings.SettingsResolver

/**
 * The quality presets plus the user's changed settings, resolved on the device.
 * Changes apply on top of whichever preset is chosen, as in Cura, and are kept between sessions.
 */
class PrintSettings(val catalog: SettingsCatalog, private val prefs: SharedPreferences) {
    /** Materials offered: (key, name), e.g. ("petg", "Generic PETG"), in the bundle's order. */
    val materials: List<Pair<String, String>> = catalog.presets.distinctBy { it.materialId }.map { it.materialId to it.material }

    private val presetCache = HashMap<String, Profile>()

    /** The quality presets for [materialId] as they come, without changes, finest first: for the quality buttons. */
    @Synchronized
    fun presetsFor(materialId: String): List<Profile> = catalog.presets.filter { it.materialId == materialId }
        .map { p -> presetCache.getOrPut(p.id) { SettingsResolver(catalog, p).profile() } }
        .sortedBy { it.float("layer_height") ?: 0f }

    /** The preset chosen last time, or Normal PLA. */
    fun loadPresetId(): String = prefs.getString(KEY_PRESET, null)?.takeIf { id -> catalog.presets.any { it.id == id } }
        ?: (catalog.preset("normal", "pla") ?: catalog.presets.first()).id

    fun savePresetId(id: String) = prefs.edit().putString(KEY_PRESET, id).apply()

    private var cacheKey: Pair<String, Map<String, Any?>>? = null
    private var cached: Pair<SettingsResolver, Profile>? = null

    /** The resolver and flat profile for [presetId] with [changes]; throws [FormulaError] if a formula fails. */
    @Synchronized
    fun resolve(presetId: String, changes: Map<String, Any?>): Pair<SettingsResolver, Profile> {
        val key = presetId to changes
        cached?.let { if (cacheKey == key) return it }
        val r = SettingsResolver(catalog, catalog.preset(presetId), changes)
        val result = r to r.profile()
        cacheKey = key
        cached = result
        return result
    }

    fun load(): Map<String, Any?> {
        val text = prefs.getString(KEY, null) ?: return emptyMap()
        return try {
            val o = JSONObject(text)
            o.keys().asSequence().mapNotNull { k ->
                catalog.parseUserValue(k, o.get(k).toString())?.let { k to it }
            }.toMap()
        } catch (e: Exception) {
            emptyMap()
        }
    }

    fun save(changes: Map<String, Any?>) {
        val o = JSONObject()
        for ((k, v) in changes) o.put(k, if (v is Double || v is Long || v is Boolean) v else Py.str(v))
        prefs.edit().putString(KEY, o.toString()).apply()
    }

    private companion object {
        const val KEY = "changes"
        const val KEY_PRESET = "preset"
    }
}
