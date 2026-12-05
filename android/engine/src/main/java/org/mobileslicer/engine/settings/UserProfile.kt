// SPDX-License-Identifier: AGPL-3.0-or-later
package org.mobileslicer.engine.settings

import org.json.JSONException
import org.json.JSONObject

/** A profile the user made: a named preset (quality and material) plus their changed settings. */
data class UserProfile(
    val id: String,
    val name: String,
    val presetId: String,
    /** Changed settings, typed as each setting's type (see [SettingsCatalog.parseUserValue]). */
    val changes: Map<String, Any?>,
)

/**
 * The profile file format, for export and import between devices (M9).
 *
 * ```
 * { "format": "mobileslicer-profile", "version": 1, "machine": "elegoo_neptune_4pro",
 *   "name": "PETG strong", "quality": "normal", "material": "petg",
 *   "changes": { "wall_line_count": 4, "machine_start_gcode": "..." } }
 * ```
 * Values are plain JSON numbers, booleans and strings. A profile only stores what the user
 * changed, so it follows updates to Cura's or Elegoo's base settings, as Cura's own do.
 */
object ProfileFile {
    const val FORMAT = "mobileslicer-profile"
    const val VERSION = 1

    fun encode(p: UserProfile, catalog: SettingsCatalog, withId: Boolean = false): String {
        val preset = catalog.preset(p.presetId)
        val changes = JSONObject()
        for ((k, v) in p.changes.toSortedMap()) changes.put(k, if (v is Long || v is Double || v is Boolean || v is String) v else Py.str(v))
        val o = JSONObject()
            .put("format", FORMAT)
            .put("version", VERSION)
            .put("machine", catalog.machine)
            .put("name", p.name)
            .put("quality", preset.qualityId)
            .put("material", preset.materialId)
            .put("changes", changes)
        if (withId) o.put("id", p.id)
        return o.toString(2)
    }

    /** What was read, and the changes left out because this app doesn't know or can't edit them. */
    class Decoded(val profile: UserProfile, val skipped: List<String>)

    /** Reads a profile file; throws [IllegalArgumentException] with a message for the user if it can't be used. */
    fun decode(text: String, catalog: SettingsCatalog, newId: String, keepId: Boolean = false): Decoded {
        val o = try {
            JSONObject(text)
        } catch (e: JSONException) {
            throw IllegalArgumentException("This isn't a MobileSlicer profile (it isn't JSON).")
        }
        if (o.optString("format") != FORMAT) throw IllegalArgumentException("This isn't a MobileSlicer profile.")
        if (o.optInt("version", 0) > VERSION) throw IllegalArgumentException("This profile is from a newer MobileSlicer. Update the app to read it.")
        val machine = o.optString("machine")
        if (machine != catalog.machine) throw IllegalArgumentException("This profile is for another printer ($machine).")
        val preset = catalog.preset(o.optString("quality"), o.optString("material"))
            ?: throw IllegalArgumentException("This profile's quality or material (${o.optString("quality")}, ${o.optString("material")}) isn't available.")
        val raw = o.optJSONObject("changes") ?: JSONObject()
        val changes = LinkedHashMap<String, Any?>()
        val skipped = ArrayList<String>()
        for (k in raw.keys().asSequence().sorted()) {
            val v = catalog.parseUserValue(k, raw.get(k).toString())
            if (v == null) skipped += k else changes[k] = v
        }
        val name = o.optString("name").trim().ifEmpty { "Imported profile" }.take(60)
        // An imported profile gets a new id; the app's own store keeps its ids.
        val id = if (keepId) o.optString("id").ifEmpty { newId } else newId
        return Decoded(UserProfile(id, name, preset.id, changes), skipped)
    }
}
