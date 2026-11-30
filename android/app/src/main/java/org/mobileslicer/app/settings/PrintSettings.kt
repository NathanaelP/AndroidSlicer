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
    /** Each preset as it comes, without changes: for the quality buttons. */
    val presetProfiles: List<Profile> = catalog.presets.map { SettingsResolver(catalog, it).profile() }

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
    }
}
