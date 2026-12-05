// SPDX-License-Identifier: AGPL-3.0-or-later
package org.mobileslicer.engine.settings

import org.json.JSONArray
import org.json.JSONObject
import org.mobileslicer.engine.Profile
import java.util.Locale

/** One setting's definition, from Cura's definition files. */
class SettingDef(
    val key: String,
    val label: String,
    /** float, int, bool, enum, str, [int], extruder, optional_extruder, polygon, polygons. */
    val type: String,
    val category: String,
    /** Nesting under its category: 0 for a top-level setting. */
    val depth: Int,
    val description: String,
    val unit: String,
    /** Enum choices: (value, label). */
    val options: List<Pair<String, String>>,
    val default: Any?,
    val value: Node?,
    val resolve: Node?,
    val enabled: Node?,
    val min: Node?,
    val max: Node?,
    val minWarn: Node?,
    val maxWarn: Node?,
    val perMesh: Boolean,
)

sealed interface LayerValue {
    class Formula(val node: Node) : LayerValue
    class Literal(val value: Any?) : LayerValue
}

class SettingsLayer(val name: String, val values: Map<String, LayerValue>)

class PresetDef(
    val id: String,
    /** Quality key (fine, normal, fast, extra_fast) and material key (pla, petg, abs, tpu, asa). */
    val qualityId: String,
    val materialId: String,
    val quality: String,
    val material: String,
    val materialDensity: Double,
    /** Highest priority first. */
    val layers: List<SettingsLayer>,
    val gcodeTokens: Map<String, Any?>,
)

class Category(val key: String, val label: String)

/** Everything needed to resolve settings on the device: built by profiles/build_profiles.py. */
class SettingsCatalog(
    val machine: String,
    val categories: List<Category>,
    /** In Cura's tree order. */
    val settings: Map<String, SettingDef>,
    val presets: List<PresetDef>,
    val gcodeExpressions: Map<String, Node>,
) {
    operator fun get(key: String): SettingDef? = settings[key]

    fun preset(id: String): PresetDef = presets.firstOrNull { it.id == id } ?: presets.first()

    /** The preset for [qualityId] in [materialId], if there is one. */
    fun preset(qualityId: String, materialId: String): PresetDef? =
        presets.firstOrNull { it.qualityId == qualityId && it.materialId == materialId }

    /**
     * Reads a value typed by the user for [key] as the setting's type, or null if it isn't one.
     * Numbers accept a comma as the decimal separator.
     */
    fun parseUserValue(key: String, text: String): Any? {
        val def = settings[key] ?: return null
        val t = text.trim()
        return when (def.type) {
            "float" -> t.replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() }
            "int" -> t.toLongOrNull() ?: t.replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() && it == Math.floor(it) }?.toLong()
            "bool" -> when (t.lowercase(Locale.ROOT)) { "true", "yes", "on", "1" -> true; "false", "no", "off", "0" -> false; else -> null }
            "enum" -> t.takeIf { v -> def.options.any { it.first == v } }
            "str" -> text
            else -> null  // lists and extruder choices aren't editable
        }
    }

    companion object {
        fun parse(text: String): SettingsCatalog {
            val o = JSONObject(text)
            val categories = o.getJSONArray("categories").let { a ->
                List(a.length()) { a.getJSONObject(it).let { c -> Category(c.getString("key"), c.getString("label")) } }
            }
            val settings = LinkedHashMap<String, SettingDef>()
            val arr = o.getJSONArray("settings")
            for (i in 0 until arr.length()) {
                val s = arr.getJSONObject(i)
                fun node(name: String) = if (s.has(name)) Node.parse(s.get(name)) else null
                val options = s.optJSONArray("options")?.let { a ->
                    List(a.length()) { a.getJSONArray(it).let { p -> p.getString(0) to p.getString(1) } }
                }.orEmpty()
                val key = s.getString("key")
                settings[key] = SettingDef(
                    key = key,
                    label = s.optString("label", key),
                    type = s.optString("type", "str"),
                    category = s.optString("category", ""),
                    depth = s.optInt("depth", 0),
                    description = s.optString("description", ""),
                    unit = s.optString("unit", ""),
                    options = options,
                    default = if (s.has("default")) Node.jsonValue(s.get("default")) else null,
                    value = node("value"),
                    resolve = node("resolve"),
                    enabled = node("enabled"),
                    min = node("min"),
                    max = node("max"),
                    minWarn = node("min_warn"),
                    maxWarn = node("max_warn"),
                    perMesh = s.optBoolean("per_mesh", false),
                )
            }
            val presets = o.getJSONArray("presets").let { a ->
                List(a.length()) { i ->
                    val p = a.getJSONObject(i)
                    val layers = p.getJSONArray("layers").let { la ->
                        List(la.length()) { j ->
                            val l = la.getJSONObject(j)
                            val values = l.getJSONObject("values")
                            SettingsLayer(l.getString("name"), values.keys().asSequence().associateWith { k ->
                                val v = values.getJSONObject(k)
                                if (v.has("f")) LayerValue.Formula(Node.parse(v.get("f"))) else LayerValue.Literal(Node.jsonValue(v.opt("v")))
                            })
                        }
                    }
                    val tokens = p.optJSONObject("gcode_tokens") ?: JSONObject()
                    PresetDef(
                        id = p.getString("id"),
                        qualityId = p.optString("quality_id", p.getString("id")),
                        materialId = p.optString("material_id", "pla"),
                        quality = p.getString("quality"),
                        material = p.optString("material", ""),
                        materialDensity = p.optDouble("material_density", 1.24),
                        layers = layers,
                        gcodeTokens = tokens.keys().asSequence().associateWith { Node.jsonValue(tokens.get(it)) },
                    )
                }
            }
            val exprs = o.optJSONObject("gcode_expressions") ?: JSONObject()
            return SettingsCatalog(
                machine = o.optString("machine", ""),
                categories = categories,
                settings = settings,
                presets = presets,
                gcodeExpressions = exprs.keys().asSequence().associateWith { Node.parse(exprs.get(it)) },
            )
        }
    }
}

/**
 * Resolves every setting the way Cura's frontend does, as profiles/build_profiles.py does on a desktop:
 * the user's changes on top, then the preset's layers (quality, material, variant), then each
 * definition's formula or default. Values are computed on demand and cached.
 */
class SettingsResolver(
    val catalog: SettingsCatalog,
    val preset: PresetDef,
    /** The user's changes, typed as the settings' types (see [SettingsCatalog.parseUserValue]). */
    val user: Map<String, Any?> = emptyMap(),
) {
    private val layers: List<SettingsLayer> =
        listOf(SettingsLayer("user", user.mapValues { LayerValue.Literal(it.value) })) + preset.layers
    private val cache = HashMap<String, Any?>()
    private val parsedExpressions = HashMap<String, Node>()
    private val inProgress = HashSet<String>()
    private val extra = HashMap<String, Any?>()

    private val evaluator = Evaluator(::get, mapOf(
        // One extruder: every per-extruder query answers with this extruder's value.
        "extruderValue" to PyFn { args, _ -> get(Py.str(args[1])) },
        "extruderValues" to PyFn { args, _ -> listOf(get(Py.str(args[0]))) },
        "resolveOrValue" to PyFn { args, _ -> resolveOrValue(Py.str(args[0])) },
        "defaultExtruderPosition" to PyFn { _, _ -> "0" },
        "anyExtruderWithMaterial" to PyFn { _, _ -> "0" },
        "anyExtruderNrWithOrDefault" to PyFn { _, _ -> "0" },
    ))

    fun get(key: String): Any? {
        if (key in extra) return extra[key]
        if (key in cache) return cache[key]
        val def = catalog[key] ?: throw FormulaError("unknown setting: $key")
        if (!inProgress.add(key)) throw FormulaError("circular formula through $key")
        try {
            val v = compute(def)
            cache[key] = v
            return v
        } finally {
            inProgress.remove(key)
        }
    }

    private fun compute(def: SettingDef): Any? {
        for (layer in layers) {
            when (val v = layer.values[def.key]) {
                is LayerValue.Formula -> return evaluator.evaluate(v.node)
                is LayerValue.Literal -> return v.value
                null -> {}
            }
        }
        return def.value?.let { evaluator.evaluate(it) } ?: def.default
    }

    /** What the setting would be without the user's change. */
    fun withoutUser(key: String): Any? = SettingsResolver(catalog, preset, user - key).get(key)

    fun resolveOrValue(key: String): Any? {
        val def = catalog[key]
        if (def?.resolve != null && layers.none { key in it.values }) return evaluator.evaluate(def.resolve)
        return get(key)
    }

    fun evaluate(node: Node): Any? = evaluator.evaluate(node)

    /** Is [key] shown in Cura (its "enabled" formula)? Settings without one always are. */
    fun enabled(key: String): Boolean = catalog[key]?.enabled?.let {
        try { Py.truthy(evaluate(it)) } catch (e: FormulaError) { true }
    } ?: true

    /** A problem with [key]'s value: an error past min/max, or a warning past the warning limits. */
    fun check(key: String): Check? {
        val def = catalog[key] ?: return null
        if (def.type != "float" && def.type != "int") return null
        val v = try { Py.asDouble(get(key)) } catch (e: FormulaError) { return null }
        fun limit(n: Node?) = n?.let { try { Py.asDouble(evaluate(it)) } catch (e: FormulaError) { null } }
        limit(def.min)?.let { if (v < it) return Check(true, "below the minimum of ${Py.g(it)}") }
        limit(def.max)?.let { if (v > it) return Check(true, "above the maximum of ${Py.g(it)}") }
        limit(def.minWarn)?.let { if (v < it) return Check(false, "below the usual minimum of ${Py.g(it)}") }
        limit(def.maxWarn)?.let { if (v > it) return Check(false, "above the usual maximum of ${Py.g(it)}") }
        return null
    }

    class Check(val error: Boolean, val message: String)

    fun allValues(): LinkedHashMap<String, Any?> {
        val out = LinkedHashMap<String, Any?>()
        for (key in catalog.settings.keys) out[key] = get(key)
        return out
    }

    /**
     * The flat profile the engine gets: every setting as Python's str(value), after Cura's
     * pre-slice steps (heating commands and start/end G-code placeholders).
     */
    fun profile(): Profile {
        val values = allValues()
        applyStartSliceJob(values)
        val layerHeight = Py.asDouble(values["layer_height"])
        return Profile(
            id = preset.id,
            name = "${preset.quality} · ${Py.g(layerHeight)} mm",
            quality = preset.quality,
            machine = Py.str(values["machine_name"]),
            material = preset.material,
            materialDensity = preset.materialDensity,
            settings = values.keys.sorted().associateWithTo(LinkedHashMap()) { Py.str(values[it]) },
        )
    }

    // ------------------------------------------------------------------ Cura's StartSliceJob

    private fun applyStartSliceJob(values: MutableMap<String, Any?>) {
        val start = Regex(";.+?(\n|$)").replace(Py.str(values["machine_start_gcode"]), "\n")
        if (Py.truthy(values["material_bed_temp_prepend"])) {
            val bed = listOf("material_bed_temperature", "material_bed_temperature_layer_0")
            values["material_bed_temp_prepend"] = Regex("\\{(${bed.joinToString("|")})(,\\s?\\w+)?\\}").find(start) == null
        }
        if (Py.truthy(values["material_print_temp_prepend"])) {
            val hot = listOf(
                "material_print_temperature", "material_print_temperature_layer_0", "default_material_print_temperature",
                "material_initial_print_temperature", "material_final_print_temperature",
                "material_standby_temperature", "print_temperature",
            )
            values["material_print_temp_prepend"] = Regex("\\{(${hot.joinToString("|")})(,\\s?\\w+)?\\}").find(start) == null
        }
        extra.putAll(preset.gcodeTokens)
        extra["print_bed_temperature"] = values["material_bed_temperature"]
        extra["print_temperature"] = values["material_print_temperature"]
        extra["travel_speed"] = values["speed_travel"]
        values["machine_start_gcode"] = expandGcode(Py.str(values["machine_start_gcode"]))
        values["machine_end_gcode"] = expandGcode(Py.str(values["machine_end_gcode"]))
    }

    /** Fills in {expression} placeholders, including {if}/{elif}/{else}/{endif}, like Cura's GcodeStartEndFormatter. */
    fun expandGcode(text: String): String {
        val out = StringBuilder()
        var state = "outside"  // outside | true | false | done
        var pos = 0
        for (m in TOKEN.findAll(text)) {
            if (state == "outside" || state == "true") out.append(text, pos, m.range.first)
            pos = m.range.last + 1
            val cond = m.groups[1]?.value
            val expr = m.groups[2]?.value ?: ""
            val eol = m.groups[4]?.value ?: ""
            if (expr in POST_SLICE) { out.append("{").append(expr).append("}"); continue }
            when (cond) {
                null -> if (state == "outside" || state == "true") out.append(Py.str(gcodeExpression(expr))).append(eol)
                "if" -> {
                    if (state != "outside") throw FormulaError("nested conditions in G-code are not supported")
                    state = if (Py.truthy(gcodeExpression(expr))) "true" else "false"
                }
                "elif" -> state = when (state) {
                    "true" -> "done"
                    "false" -> if (Py.truthy(gcodeExpression(expr))) "true" else "false"
                    else -> state
                }
                "else" -> state = when (state) { "true" -> "done"; "false" -> "true"; else -> state }
                "endif" -> state = "outside"
            }
        }
        if (state == "outside" || state == "true") out.append(text, pos, text.length)
        return out.toString()
    }

    private fun gcodeExpression(expr: String): Any? {
        catalog.gcodeExpressions[expr]?.let { return evaluate(it) }
        // Placeholders the desktop script didn't see (edited G-code) are parsed here.
        return evaluate(parsedExpressions.getOrPut(expr) { FormulaParser.parse(expr) })
    }

    companion object {
        /**
         * Engine settings for one object with its own changes [objectChanges] (M10), as Cura sends
         * them: the object is resolved in its own stack (global changes, then the object's), and
         * every per-object setting whose value differs from [global]'s is sent. So settings that
         * follow a changed one (infill line distance after infill density) follow per object too.
         */
        fun meshOverrides(global: SettingsResolver, objectChanges: Map<String, Any?>): Map<String, String> {
            if (objectChanges.isEmpty()) return emptyMap()
            val local = SettingsResolver(global.catalog, global.preset, global.user + objectChanges)
            val out = LinkedHashMap<String, String>()
            for (d in global.catalog.settings.values) {
                if (!d.perMesh) continue
                val v = Py.str(local.get(d.key))
                if (v != Py.str(global.get(d.key))) out[d.key] = v
            }
            return out
        }

        private val TOKEN = Regex("\\{(if|else|elif|endif)?\\s*([^{}]*?)\\s*(?:,\\s*([^{}]*))?\\s*\\}(\\n?)")
        private val POST_SLICE = setOf("filament_cost", "print_time", "filament_amount", "filament_weight", "jobname")
    }
}
