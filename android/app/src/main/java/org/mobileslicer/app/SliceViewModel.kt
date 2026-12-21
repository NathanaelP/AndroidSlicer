// SPDX-License-Identifier: AGPL-3.0-or-later
package org.mobileslicer.app

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.mobileslicer.app.scene.BuildVolume
import org.mobileslicer.app.scene.History
import org.mobileslicer.app.scene.Ray
import org.mobileslicer.app.scene.Scene
import org.mobileslicer.app.scene.SceneObject
import org.mobileslicer.app.scene.MeshPainter
import org.mobileslicer.app.scene.toMeshRay
import org.mobileslicer.engine.PaintMaps
import org.mobileslicer.engine.PaintExport
import org.mobileslicer.engine.Calibration
import org.mobileslicer.engine.CalibrationKind
import org.mobileslicer.engine.Calibrations
import org.mobileslicer.app.scene.arrange
import org.mobileslicer.app.scene.pickFaceNormal
import org.mobileslicer.app.scene.placeNew
import org.mobileslicer.app.scene.splitGroups
import org.mobileslicer.app.scene.splitInto
import org.mobileslicer.engine.MeshParts
import org.mobileslicer.engine.MeshRepair
import org.mobileslicer.engine.MeshSimplifier
import org.mobileslicer.engine.EngineException
import org.mobileslicer.engine.EngineRunner
import org.mobileslicer.engine.GcodePreview
import org.mobileslicer.engine.MoveType
import org.mobileslicer.engine.MeshImporter
import org.mobileslicer.engine.Profile
import org.mobileslicer.engine.SliceResult
import org.mobileslicer.engine.Transform
import org.mobileslicer.engine.settings.FormulaError
import org.mobileslicer.engine.settings.ProfileFile
import org.mobileslicer.engine.settings.UserProfile
import java.util.UUID
import org.mobileslicer.engine.settings.SettingsResolver
import org.mobileslicer.app.settings.PrintSettings
import android.content.Context
import java.io.File
import java.util.Locale

sealed interface SliceState {
    data object Idle : SliceState
    data class Running(val stagesDone: Int, val stageCount: Int, val nextStage: String?) : SliceState
    data class Done(val result: SliceResult) : SliceState
    data class Failed(val message: String, val log: String) : SliceState
}

data class UiState(
    val scene: Scene = Scene(),
    /** Set while a model is being read: file name, bytes read, total bytes if known. */
    val importing: Triple<String, Long, Long?>? = null,
    /** Text in the selected object's Scale field, in percent; kept in step with [heightMm]. */
    val scalePercent: String = "",
    /** Text in the selected object's Height field, in mm. */
    val heightMm: String = "",
    /** Waiting for a tap on the face to lay the selected object on. */
    val layFlatMode: Boolean = false,
    /** Something slow is happening (such as finding the tapped face). */
    val busy: String? = null,
    val canUndo: Boolean = false,
    val canRedo: Boolean = false,
    /** Id of the selected profile. */
    val profileId: String = "",
    /** Settings the user changed, on top of the preset: key to value, typed as the setting's type. */
    val changes: Map<String, Any?> = emptyMap(),
    /** The user's own profiles (M9), and the one in use; null means Elegoo's presets plus loose changes. */
    val userProfiles: List<UserProfile> = emptyList(),
    val activeProfile: String? = null,
    val slice: SliceState = SliceState.Idle,
    val message: String? = null,
    /** Toolpaths of the last slice, read from its G-code; null until read, or after any change. */
    val preview: GcodePreview? = null,
    /** Showing the toolpaths instead of the models. */
    val showPreview: Boolean = false,
    /** Highest layer shown (index into preview.layers). */
    val previewLayer: Int = 0,
    /** Show only that layer, not everything below it too. */
    val previewSingleLayer: Boolean = false,
    val previewHidden: Set<MoveType> = emptySet(),
    val previewTravel: Boolean = false,
    /** Painting on the selected object (M10). */
    val paintMode: Boolean = false,
    val brush: Brush = Brush.BLOCK_SUPPORT,
    /** Brush radius on the bed, mm. */
    val brushMm: Float = 2f,
    /** A calibration print on the bed (M11): its settings and post-processing apply when slicing. */
    val calibration: Calibration? = null,
)

/** What a paint stroke does (M10). */
enum class Brush(val label: String) {
    BLOCK_SUPPORT("Block support"),
    FORCE_SUPPORT("Force support"),
    AVOID_SEAM("Avoid seam"),
    PREFER_SEAM("Prefer seam"),
    ERASE("Erase"),
}

class SliceViewModel(app: Application) : AndroidViewModel(app) {
    private val runner = EngineRunner(app)
    /** Presets and the user's changes, resolved on the device (M8). */
    val settings = PrintSettings(EngineRunner.loadCatalog(app), app.getSharedPreferences("settings", Context.MODE_PRIVATE))
    private val _state = MutableStateFlow(run {
        val profiles = settings.loadProfiles()
        val active = profiles.firstOrNull { it.id == settings.loadActive() }
        val presetId = active?.presetId ?: settings.loadPresetId()
        val saved = active?.changes ?: settings.load()
        // Drop saved changes that no longer resolve (e.g. after an update).
        val changes = try { settings.resolve(presetId, saved); saved } catch (e: FormulaError) { emptyMap() }
        UiState(profileId = presetId, changes = changes, userProfiles = profiles, activeProfile = active?.id)
    })

    /**
     * Stores the preset and changes in [s]: in the active profile if there is one, otherwise as
     * the loose changes on Elegoo's presets. Returns [s] with the profile list brought up to date.
     */
    private fun persistSettings(s: UiState): UiState {
        val active = s.activeProfile ?: run {
            settings.save(s.changes)
            settings.savePresetId(s.profileId)
            return s
        }
        val list = s.userProfiles.map { if (it.id == active) it.copy(presetId = s.profileId, changes = s.changes) else it }
        settings.saveProfiles(list)
        return s.copy(userProfiles = list)
    }

    private val cleared: (UiState) -> UiState = { it.copy(slice = SliceState.Idle, preview = null, showPreview = false) }

    /** Saves the current preset and changes as a new profile named [name], and uses it. */
    fun saveAsProfile(name: String) {
        val s = _state.value
        val p = UserProfile(UUID.randomUUID().toString(), uniqueName(name.trim().ifEmpty { "My profile" }), s.profileId, s.changes)
        val list = s.userProfiles + p
        settings.saveProfiles(list)
        settings.saveActive(p.id)
        _state.update { it.copy(userProfiles = list, activeProfile = p.id, message = "Saved as \"${p.name}\".") }
    }

    /** Uses profile [id], or Elegoo's presets with the loose changes when [id] is null. */
    fun useProfile(id: String?) {
        val s = _state.value
        if (id == s.activeProfile) return
        val p = s.userProfiles.firstOrNull { it.id == id }
        val presetId = p?.presetId ?: settings.loadPresetId()
        val changes = p?.changes ?: settings.load()
        try {
            settings.resolve(presetId, changes)
        } catch (e: FormulaError) {
            _state.update { it.copy(message = "That profile doesn't work with this version of the app: ${e.message}") }
            return
        }
        settings.saveActive(p?.id)
        _state.update { cleared(it.copy(activeProfile = p?.id, profileId = presetId, changes = changes)) }
    }

    fun renameProfile(id: String, name: String) {
        val clean = name.trim().ifEmpty { return }
        val list = _state.value.userProfiles.map { if (it.id == id) it.copy(name = uniqueName(clean, except = id)) else it }
        settings.saveProfiles(list)
        _state.update { it.copy(userProfiles = list) }
    }

    fun deleteProfile(id: String) {
        if (_state.value.activeProfile == id) useProfile(null)
        val list = _state.value.userProfiles.filter { it.id != id }
        settings.saveProfiles(list)
        _state.update { it.copy(userProfiles = list) }
    }

    private fun uniqueName(name: String, except: String? = null): String {
        val taken = _state.value.userProfiles.filter { it.id != except }.map { it.name }.toSet()
        if (name !in taken) return name
        return (2..999).map { "$name ($it)" }.first { it !in taken }
    }

    fun profileFileName(id: String): String =
        (_state.value.userProfiles.firstOrNull { it.id == id }?.name ?: "profile").replace(Regex("[^A-Za-z0-9 ._-]"), "_") + ".json"

    /** Writes profile [id] to [uri] as a profile file. */
    fun exportProfile(id: String, uri: Uri) {
        val p = _state.value.userProfiles.firstOrNull { it.id == id } ?: return
        val text = ProfileFile.encode(p, settings.catalog)
        val resolver = getApplication<Application>().contentResolver
        viewModelScope.launch {
            val msg = try {
                withContext(Dispatchers.IO) {
                    resolver.openOutputStream(uri, "wt")?.use { it.write(text.toByteArray()) } ?: error("Couldn't open the destination.")
                }
                "Exported \"${p.name}\"."
            } catch (e: Exception) {
                "Couldn't export the profile: ${e.message}"
            }
            _state.update { it.copy(message = msg) }
        }
    }

    /** Reads a profile file from [uri], adds it and uses it. */
    fun importProfile(uri: Uri) {
        val resolver = getApplication<Application>().contentResolver
        viewModelScope.launch {
            try {
                val text = withContext(Dispatchers.IO) {
                    resolver.openInputStream(uri)?.use { input ->
                        // A profile is a few KB; refuse anything over 1 MB.
                        val out = java.io.ByteArrayOutputStream()
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            if (out.size() > (1 shl 20)) throw IllegalArgumentException("That file is too large to be a profile.")
                        }
                        out.toString(Charsets.UTF_8.name())
                    } ?: throw IllegalArgumentException("Couldn't open the file.")
                }
                val d = ProfileFile.decode(text, settings.catalog, UUID.randomUUID().toString())
                settings.resolve(d.profile.presetId, d.profile.changes)  // must work here
                val p = d.profile.copy(name = uniqueName(d.profile.name))
                val list = _state.value.userProfiles + p
                settings.saveProfiles(list)
                settings.saveActive(p.id)
                _state.update {
                    cleared(it.copy(
                        userProfiles = list, activeProfile = p.id, profileId = p.presetId, changes = p.changes,
                        message = "Imported \"${p.name}\"" + if (d.skipped.isEmpty()) "." else
                            ", leaving out ${d.skipped.size} setting${if (d.skipped.size == 1) "" else "s"} this app doesn't know: ${d.skipped.take(3).joinToString()}.",
                    ))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: IllegalArgumentException) {
                _state.update { it.copy(message = e.message) }
            } catch (e: FormulaError) {
                _state.update { it.copy(message = "That profile doesn't work with this version of the app: ${e.message}") }
            } catch (e: Exception) {
                _state.update { it.copy(message = "Couldn't import the profile: ${e.message}") }
            }
        }
    }

    /** The chosen preset's material key, e.g. "pla". */
    fun materialId(s: UiState = _state.value): String = settings.catalog.preset(s.profileId).materialId

    /** Quality presets for the chosen material, without changes, finest first. */
    fun qualityOptions(s: UiState = _state.value): List<Profile> = settings.presetsFor(materialId(s))

    /** Switches material, keeping the quality (layer height) chosen. */
    fun selectMaterial(materialId: String) {
        val q = settings.catalog.preset(_state.value.profileId).qualityId
        val p = settings.catalog.preset(q, materialId) ?: settings.catalog.presets.firstOrNull { it.materialId == materialId } ?: return
        selectProfile(p.id)
    }
    val state: StateFlow<UiState> = _state
    private val history = History<Scene>()
    private var sliceJob: Job? = null
    private var nextId = 1L
    private var moveInProgress = false

    private val workDir = File(app.cacheDir, "slice").apply {
        // Meshes from an earlier session aren't needed any more.
        deleteRecursively(); mkdirs()
    }

    fun profile(s: UiState = _state.value): Profile = settings.resolve(s.profileId, s.changes).second

    /** Resolves settings for the UI: values, whether each is shown, and range checks. */
    fun resolver(s: UiState = _state.value): SettingsResolver = settings.resolve(s.profileId, s.changes).first

    /**
     * Changes a setting ([value] typed as the setting's type), or puts it back to the preset's value
     * when [value] is null. A change that breaks a formula is refused with a message.
     */
    fun setSetting(key: String, value: Any?) {
        // Setting a value back to the preset's is the same as resetting it.
        val same = value != null && try {
            org.mobileslicer.engine.settings.Py.eq(value, resolver().withoutUser(key))
        } catch (e: FormulaError) {
            false
        }
        applyChanges { if (value == null || same) it - key else it + (key to value) }
    }

    fun resetSettings() = applyChanges { emptyMap() }

    private fun applyChanges(change: (Map<String, Any?>) -> Map<String, Any?>) {
        val s = _state.value
        val next = change(s.changes)
        if (next == s.changes) return
        try {
            settings.resolve(s.profileId, next)
        } catch (e: FormulaError) {
            _state.update { it.copy(message = "Couldn't use that value: ${e.message}") }
            return
        }
        _state.update { persistSettings(cleared(it.copy(changes = next))) }
    }

    /** Changed settings whose values are out of range: (key, check). Errors block slicing. */
    fun settingProblems(s: UiState = _state.value): List<Pair<String, SettingsResolver.Check>> {
        val r = resolver(s)
        return s.changes.keys.mapNotNull { k -> r.check(k)?.let { k to it } } +
            s.scene.objects.flatMap { o -> o.settings.keys.mapNotNull { k -> objectResolver(o, s).check(k)?.let { "${o.name}: $k" to it } } }
    }

    // ---------------------------------------------------------------- calibration (M11)

    /** The current value of the setting a calibration tests, to centre its suggested range on. */
    fun calibrationCurrent(kind: CalibrationKind, s: UiState = _state.value): Double = when (kind) {
        CalibrationKind.TEMPERATURE -> profile(s).float("material_print_temperature")?.toDouble() ?: 200.0
        CalibrationKind.RETRACTION -> profile(s).float("retraction_amount")?.toDouble() ?: 0.5
        CalibrationKind.FLOW -> profile(s).float("material_flow")?.toDouble() ?: 100.0
        CalibrationKind.PRESSURE_ADVANCE -> 0.0
    }

    /** Replaces the bed with calibration print [c] (undoable). */
    fun startCalibration(c: Calibration) {
        if (_state.value.importing != null) return
        viewModelScope.launch {
            _state.update { it.copy(busy = "Making the ${c.kind.title.lowercase()}…", paintMode = false) }
            try {
                val v = volume()
                val objs = withContext(Dispatchers.IO) {
                    val models = Calibrations.models(c, File(workDir, "calibration-${nextId}"))
                    models.mapIndexed { i, f ->
                        val id = nextId++
                        val name = if (c.isTower) c.kind.title else "Flow ${c.label(c.values[i])}%"
                        val info = f.inputStream().use { MeshImporter.import(it, "$name.stl", File(workDir, "mesh-$id.stl")) }
                        // Flow pieces in a row, left to right as the values rise; towers in the middle.
                        val x = v.width / 2f + (i - (models.size - 1) / 2f) * 28f
                        SceneObject(id, name, info, Transform(), x, v.depth / 2f, Calibrations.objectChanges(c, i))
                    }
                }
                history.breakMerge()
                edit { Scene(objs, null) }
                _state.update { it.copy(calibration = c, busy = null) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(busy = null, message = "Couldn't make the calibration print: ${e.message}") }
            }
        }
    }

    /** Uses the value of segment or piece [index] in the profile (or profile in use), and ends the calibration. */
    fun applyCalibration(index: Int) {
        val s = _state.value
        val c = s.calibration ?: return
        val value = c.values.getOrNull(index) ?: return
        val start = org.mobileslicer.engine.settings.Py.str(resolver(s).get("machine_start_gcode"))
        val changes = Calibrations.resultChanges(c, value, start)
        for ((k, v) in changes) setSetting(k, v)
        val what = when (c.kind) {
            CalibrationKind.TEMPERATURE -> "Print temperature set to ${c.label(value)} °C"
            CalibrationKind.RETRACTION -> "Retraction distance set to ${c.label(value)} mm"
            CalibrationKind.FLOW -> "Flow set to ${c.label(value)}%"
            CalibrationKind.PRESSURE_ADVANCE -> "Pressure advance ${c.label(value)} added to the start G-code"
        }
        _state.update { it.copy(calibration = null, message = what + (s.userProfiles.firstOrNull { p -> p.id == s.activeProfile }?.let { p -> " in \"${p.name}\"." } ?: ".")) }
    }

    fun endCalibration() = _state.update { it.copy(calibration = null, slice = SliceState.Idle, preview = null, showPreview = false) }

    // ---------------------------------------------------------------- painting (M10)

    /** Brush lookups for the mesh being painted, by mesh file; built when paint mode starts. */
    private var painter: Pair<String, MeshPainter>? = null
    private var painterJob: Job? = null
    private var strokeKey: String? = null
    private var strokeCount = 0

    fun setPaintMode(on: Boolean) {
        val o = _state.value.scene.selected
        if (!on || o == null) {
            painterJob?.cancel()
            painter = null
            _state.update { it.copy(paintMode = false, busy = if (it.busy == PAINT_BUSY) null else it.busy) }
            return
        }
        _state.update { it.copy(paintMode = true, layFlatMode = false, showPreview = false) }
        if (painter?.first == o.mesh.stl.path) return
        painter = null
        _state.update { it.copy(busy = PAINT_BUSY) }
        painterJob?.cancel()
        painterJob = viewModelScope.launch {
            try {
                val p = withContext(Dispatchers.Default) { MeshPainter.load(o.mesh.stl) }
                painter = o.mesh.stl.path to p
            } catch (e: CancellationException) {
                throw e
            } catch (e: OutOfMemoryError) {
                _state.update { it.copy(paintMode = false, message = "This model is too large to paint on this device. Simplify it first.") }
            } catch (e: Exception) {
                _state.update { it.copy(paintMode = false, message = "Couldn't get ready to paint: ${e.message}") }
            }
            _state.update { if (it.busy == PAINT_BUSY) it.copy(busy = null) else it }
        }
    }

    fun setBrush(b: Brush) = _state.update { it.copy(brush = b) }
    fun setBrushMm(mm: Float) = _state.update { it.copy(brushMm = mm.coerceIn(0.2f, 30f)) }

    /** A stroke on the selected object: [phase] 0 starts, 1 continues, 2 ends; [ray] is in bed coordinates. */
    fun paintStroke(phase: Int, ray: Ray?) {
        val s = _state.value
        val o = s.scene.selected ?: return
        val p = painter?.takeIf { it.first == o.mesh.stl.path }?.second ?: return
        if (phase == 2) { strokeKey = null; history.breakMerge(); return }
        val n = p.triangles
        if (phase == 0 || strokeKey == null) {
            // New arrays for each stroke, so Undo gets the paint as it was.
            history.breakMerge()
            strokeKey = "paint-${o.id}-${strokeCount++}"
            val old = o.paint
            val sup = old?.support?.copyOf() ?: ByteArray(n)
            val seam = old?.seam?.copyOf() ?: ByteArray(n)
            edit(strokeKey) { sc -> sc.update(o.id) { it.copy(paint = PaintMaps(sup, seam, 0)) } }
        }
        val r = ray ?: return
        val cur = _state.value.scene.selected?.paint ?: return
        val hit = p.hit(toMeshRay(r, o).origin, toMeshRay(r, o).dir) ?: return
        val radius = s.brushMm / o.transform.scale.coerceAtLeast(1e-6f)
        val sup = cur.support!!; val seam = cur.seam!!
        var changed = false
        p.within(hit.second, radius) { t ->
            when (s.brush) {
                Brush.BLOCK_SUPPORT -> if (sup[t] != PaintMaps.SUPPORT_BLOCK) { sup[t] = PaintMaps.SUPPORT_BLOCK; changed = true }
                Brush.FORCE_SUPPORT -> if (sup[t] != PaintMaps.SUPPORT_FORCE) { sup[t] = PaintMaps.SUPPORT_FORCE; changed = true }
                Brush.AVOID_SEAM -> if (seam[t] != PaintMaps.SEAM_AVOID) { seam[t] = PaintMaps.SEAM_AVOID; changed = true }
                Brush.PREFER_SEAM -> if (seam[t] != PaintMaps.SEAM_PREFER) { seam[t] = PaintMaps.SEAM_PREFER; changed = true }
                Brush.ERASE -> if (sup[t] != 0.toByte() || seam[t] != 0.toByte()) { sup[t] = 0; seam[t] = 0; changed = true }
            }
        }
        if (changed) edit(strokeKey) { sc -> sc.update(o.id) { it.copy(paint = PaintMaps(sup, seam, cur.version + 1)) } }
    }

    /** Removes all paint from the selected object (undoable). */
    fun clearPaint() {
        val o = _state.value.scene.selected ?: return
        if (o.paint == null) return
        history.breakMerge()
        edit { sc -> sc.update(o.id) { it.copy(paint = null) } }
    }

    // ---------------------------------------------------------------- per-object settings (M10)

    private val objectResolvers = object : LinkedHashMap<Any, SettingsResolver>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Any, SettingsResolver>?) = size > 16
    }

    /** Settings as [o] gets them: the print settings with the object's own changes on top. */
    fun objectResolver(o: SceneObject, s: UiState = _state.value): SettingsResolver = synchronized(objectResolvers) {
        objectResolvers.getOrPut(Triple(s.profileId, s.changes, o.settings)) {
            SettingsResolver(settings.catalog, settings.catalog.preset(s.profileId), s.changes + o.settings)
        }
    }

    /** Sets one of object [id]'s own settings, or removes it when [value] is null or matches the print settings. */
    fun setObjectSetting(id: Long, key: String, value: Any?) {
        val s = _state.value
        val o = s.scene.objects.firstOrNull { it.id == id } ?: return
        val base = try { SettingsResolver(settings.catalog, settings.catalog.preset(s.profileId), s.changes + (o.settings - key)).get(key) } catch (e: FormulaError) { null }
        val next = if (value == null || org.mobileslicer.engine.settings.Py.eq(value, base)) o.settings - key else o.settings + (key to value)
        if (next == o.settings) return
        try {
            SettingsResolver.meshOverrides(resolver(s), next)
        } catch (e: FormulaError) {
            _state.update { it.copy(message = "Couldn't use that value: ${e.message}") }
            return
        }
        history.breakMerge()
        edit { sc -> sc.update(id) { it.copy(settings = next) } }
    }

    fun volume(s: UiState = _state.value): BuildVolume = profile(s).let {
        BuildVolume(it.float("machine_width") ?: 235f, it.float("machine_depth") ?: 230f, it.float("machine_height") ?: 270f)
    }

    fun filamentDiameter(s: UiState = _state.value): Float = profile(s).float("material_diameter") ?: 1.75f

    /** Gap between arranged objects: room for both brims plus a little. */
    private fun spacing(s: UiState = _state.value): Float {
        val p = profile(s)
        val brim = if (p["adhesion_type"] == "brim") p.float("brim_width") ?: 0f else 0f
        return 2f * brim + 4f
    }

    fun selectProfile(id: String) {
        if (id == _state.value.profileId) return
        try {
            settings.resolve(id, _state.value.changes)
        } catch (e: FormulaError) {
            _state.update { it.copy(message = "Your changed settings don't work with that preset: ${e.message}") }
            return
        }
        _state.update { persistSettings(cleared(it.copy(profileId = id))) }
    }


    /** Objects outside the build volume. */
    fun outOfBounds(s: UiState = _state.value): List<SceneObject> = volume(s).let { v -> s.scene.objects.filter { !it.fits(v) } }

    // ---------------------------------------------------------------- scene changes

    /** Applies [change] to the scene as one undoable step ([mergeKey] merges repeated edits). */
    private fun edit(mergeKey: String? = null, change: (Scene) -> Scene) {
        _state.update { s ->
            val next = change(s.scene)
            if (next == s.scene) return@update s
            history.record(s.scene, mergeKey)
            withFields(s.copy(scene = next, slice = SliceState.Idle, preview = null, showPreview = false, canUndo = history.canUndo, canRedo = history.canRedo))
        }
    }

    /** Refreshes the Scale and Height fields from the selected object. */
    private fun withFields(s: UiState, keepScaleText: Boolean = false, keepHeightText: Boolean = false): UiState {
        val o = s.scene.selected ?: return s.copy(scalePercent = "", heightMm = "", layFlatMode = false)
        return s.copy(
            scalePercent = if (keepScaleText) s.scalePercent else fmt(o.transform.scale * 100f, 2),
            heightMm = if (keepHeightText) s.heightMm else fmt(o.bounds.sizeZ, 1),
        )
    }

    fun undo() = _state.update { s ->
        val prev = history.undo(s.scene) ?: return@update s
        withFields(s.copy(scene = prev, slice = SliceState.Idle, preview = null, showPreview = false, layFlatMode = false, canUndo = history.canUndo, canRedo = history.canRedo))
    }

    fun redo() = _state.update { s ->
        val next = history.redo(s.scene) ?: return@update s
        withFields(s.copy(scene = next, slice = SliceState.Idle, preview = null, showPreview = false, layFlatMode = false, canUndo = history.canUndo, canRedo = history.canRedo))
    }

    fun select(id: Long?) {
        if (_state.value.paintMode && id != _state.value.scene.selectedId) setPaintMode(false)
        selectInner(id)
    }

    private fun selectInner(id: Long?) = _state.update { s ->
        if (s.scene.selectedId == id) s
        else withFields(s.copy(scene = s.scene.copy(selectedId = id), layFlatMode = false))
    }

    /** Live move from a drag; the whole drag is one undo step. */
    fun moveBy(id: Long, dx: Float, dy: Float) {
        if (!moveInProgress) { history.breakMerge(); moveInProgress = true }
        edit("move-$id") { it.update(id) { o -> o.copy(x = o.x + dx, y = o.y + dy) } }
    }

    fun moveEnd() { moveInProgress = false; history.breakMerge() }

    fun setScalePercent(text: String) {
        val id = _state.value.scene.selectedId ?: return
        val factor = parse(text)?.div(100f)
        if (factor == null || factor <= 0f || factor > 1000f) { _state.update { it.copy(scalePercent = text) }; return }
        edit("scale-$id") { it.update(id) { o -> o.copy(transform = o.transform.copy(scale = factor)) } }
        _state.update { withFields(it.copy(scalePercent = text), keepScaleText = true) }
    }

    /** Sets the scale so the selected object is [text] millimetres tall. */
    fun setHeightMm(text: String) {
        val o = _state.value.scene.selected ?: return
        val target = parse(text)
        val height = o.bounds.sizeZ
        if (target == null || target <= 0f || height <= 0f) { _state.update { it.copy(heightMm = text) }; return }
        val factor = o.transform.scale * target / height
        if (factor > 1000f) { _state.update { it.copy(heightMm = text) }; return }
        edit("scale-${o.id}") { it.update(o.id) { x -> x.copy(transform = x.transform.copy(scale = factor)) } }
        _state.update { withFields(it.copy(heightMm = text), keepHeightText = true) }
    }

    /** Scales the selected object to fill at most 90% of the build volume in its tightest direction. */
    fun fitToBed() {
        val o = _state.value.scene.selected ?: return
        val v = volume()
        val b = o.localBounds
        val factor = minOf(v.width / b.sizeX, v.depth / b.sizeY, v.height / b.sizeZ) * 0.9f
        if (!factor.isFinite() || factor <= 0f) return
        history.breakMerge()
        edit { s -> s.update(o.id) { x -> x.copy(transform = x.transform.copy(scale = x.transform.scale * factor), x = v.width / 2f, y = v.depth / 2f) } }
    }

    /** Turns the selected object by [degrees] around an axis ("X", "Y" or "Z"). */
    fun rotate(axis: String, degrees: Float) {
        val id = _state.value.scene.selectedId ?: return
        val r = when (axis) {
            "X" -> Transform.rotationX(degrees)
            "Y" -> Transform.rotationY(degrees)
            else -> Transform.rotationZ(degrees)
        }
        history.breakMerge()
        edit { it.update(id) { o -> o.copy(transform = o.transform.thenRotate(r)) } }
    }

    fun resetRotation() {
        val id = _state.value.scene.selectedId ?: return
        history.breakMerge()
        edit { it.update(id) { o -> o.copy(transform = o.transform.copy(rotation = Transform.IDENTITY)) } }
    }

    fun setLayFlatMode(on: Boolean) = _state.update { it.copy(layFlatMode = on && it.scene.selected != null) }

    /** Lays object [id] on the face under [ray]. Reads the mesh to find the face, off the main thread. */
    fun layFlatAt(id: Long, ray: Ray) {
        val obj = _state.value.scene.objects.firstOrNull { it.id == id } ?: return
        _state.update { it.copy(busy = "Finding the face…", layFlatMode = false) }
        viewModelScope.launch {
            val normal = withContext(Dispatchers.Default) { pickFaceNormal(ray, obj) }
            _state.update { it.copy(busy = null) }
            if (normal == null) {
                _state.update { it.copy(message = "No face there. Tap Lay flat and try again.") }
                return@launch
            }
            // The face's direction after the object's current rotation, turned to point down.
            val n = FloatArray(3).also { Transform(obj.transform.rotation).apply(normal.x, normal.y, normal.z, it) }
            history.breakMerge()
            edit { s -> s.copy(selectedId = id).update(id) { o -> o.copy(transform = o.transform.thenRotate(Transform.pointingDown(n[0], n[1], n[2]))) } }
        }
    }

    fun duplicateSelected() {
        val o = _state.value.scene.selected ?: return
        val copy = o.copy(id = nextId++, name = o.name)
        history.breakMerge()
        edit { s -> Scene(placeNew(s.objects, copy, volume(), spacing()), copy.id) }
    }

    fun deleteSelected() {
        val id = _state.value.scene.selectedId ?: return
        history.breakMerge()
        edit { s -> Scene(s.objects.filter { it.id != id }, null) }
    }

    /**
     * Splits the selected object into one object per group of touching parts,
     * as one undoable step. Pieces stay where they were over the bed and drop
     * onto it.
     */
    fun splitSelected() {
        val o = _state.value.scene.selected ?: return
        if (_state.value.busy != null) return
        _state.update { it.copy(busy = "Splitting…", layFlatMode = false) }
        viewModelScope.launch {
            val pieces = try {
                val groups = withContext(Dispatchers.Default) { o.splitGroups() }
                if (groups.size < 2) emptyList()
                else {
                    val ids = groups.map { nextId++ }
                    withContext(Dispatchers.IO) {
                        o.splitInto(groups.mapIndexed { i, g -> MeshParts.extract(o.mesh, g, File(workDir, "mesh-${ids[i]}.stl")) }, ids)
                    }
                }
            } catch (e: Exception) {
                _state.update { it.copy(busy = null, message = "Couldn't split ${o.name}: ${e.message}") }
                return@launch
            }
            _state.update { it.copy(busy = null) }
            if (pieces.isEmpty()) {
                _state.update { it.copy(message = "All of ${o.name}'s parts touch each other, so it stays one object.") }
                return@launch
            }
            history.breakMerge()
            edit { s ->
                val at = s.objects.indexOfFirst { it.id == o.id }
                if (at < 0) return@edit s
                val objects = s.objects.subList(0, at) + pieces + s.objects.subList(at + 1, s.objects.size)
                Scene(objects, pieces.first().id)
            }
            val overlap = _state.value.scene.overlapping().any { (a, b) -> a in pieces || b in pieces }
            _state.update {
                it.copy(message = "Split into ${pieces.size} objects." + if (overlap) " Some overlap: tap Arrange to space them out." else "")
            }
        }
    }

    /**
     * Closes the selected object's holes (see MeshRepair.fillHoles) and checks
     * the mesh again. One undoable step; the object keeps its place.
     */
    fun fillHolesSelected() {
        val o = _state.value.scene.selected ?: return
        if (_state.value.busy != null || o.mesh.health.holes.isEmpty()) return
        _state.update { it.copy(busy = "Filling holes…", layFlatMode = false) }
        val file = File(workDir, "mesh-${o.id}-filled-${nextId++}.stl")
        viewModelScope.launch {
            val fixed = try {
                withContext(Dispatchers.IO) { MeshRepair.fillHoles(o.mesh, file) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(busy = null, message = "Couldn't fill the holes: ${e.message}") }
                return@launch
            }
            val before = o.mesh.health.holes.size
            history.breakMerge()
            // New triangles, new order: paint (one value per triangle) no longer lines up.
            edit { s -> s.update(o.id) { x -> x.copy(mesh = fixed, paint = null) } }
            val left = fixed.health
            _state.update {
                it.copy(
                    busy = null,
                    message = "Filled ${if (before == 1) "1 hole" else "$before holes"} with ${"%,d".format(fixed.triangles - o.mesh.triangles)} triangles." +
                        if (left.closed) " The mesh is now closed." else " Some open edges are left.",
                )
            }
        }
    }

    /**
     * Simplifies the selected object's mesh so its surface moves by at most about
     * [toleranceMm] at its current size. One undoable step.
     */
    fun simplifySelected(toleranceMm: Float) {
        val o = _state.value.scene.selected ?: return
        if (_state.value.busy != null) return
        _state.update { it.copy(busy = "Simplifying…", layFlatMode = false) }
        val file = File(workDir, "mesh-${o.id}-simplified-${nextId++}.stl")
        viewModelScope.launch {
            val result = try {
                withContext(Dispatchers.IO) { MeshSimplifier.simplify(o.mesh, toleranceMm / o.transform.scale, file) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(busy = null, message = "Couldn't simplify: ${e.message}") }
                return@launch
            }
            if (result.mesh.triangles >= o.mesh.triangles) {
                file.delete()
                _state.update { it.copy(busy = null, message = "Already as simple as that tolerance allows.") }
                return@launch
            }
            history.breakMerge()
            edit { s -> s.update(o.id) { x -> x.copy(mesh = result.mesh, paint = null) } }
            _state.update {
                it.copy(
                    busy = null,
                    message = "Simplified from %,d to %,d triangles; the surface moved by at most %s mm."
                        .format(o.mesh.triangles, result.mesh.triangles, fmt(result.error * o.transform.scale, 3)),
                )
            }
        }
    }

    /** Scales the selected object by [factor], for a file in other units (cm, inches, m). */
    fun scaleUnits(factor: Float) {
        val id = _state.value.scene.selectedId ?: return
        history.breakMerge()
        edit { it.update(id) { o -> o.copy(transform = o.transform.copy(scale = factor)) } }
    }

    fun arrangeAll() {
        val s = _state.value
        val placed = arrange(s.scene.objects, volume(s), spacing(s))
        if (placed == null) {
            _state.update { it.copy(message = "These objects don't all fit on the bed. Scale some down or remove one.") }
            return
        }
        history.breakMerge()
        edit { it.copy(objects = placed) }
    }

    // ---------------------------------------------------------------- import

    fun importModel(uri: Uri) {
        if (_state.value.importing != null) return
        val resolver = getApplication<Application>().contentResolver
        viewModelScope.launch {
            val (name, size) = withContext(Dispatchers.IO) {
                resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
                    ?.use { c ->
                        if (c.moveToFirst()) {
                            val n = c.getString(0) ?: "model"
                            val sz = if (c.isNull(1)) null else c.getLong(1)
                            n to sz
                        } else null
                    } ?: ("model" to null)
            }
            _state.update { it.copy(importing = Triple(name, 0L, size), message = null) }
            try {
                val id = nextId++
                val info = withContext(Dispatchers.IO) {
                    val input = resolver.openInputStream(uri) ?: error("Couldn't open the file.")
                    input.use {
                        MeshImporter.import(
                            it, name, File(workDir, "mesh-$id.stl"),
                            progress = { read -> _state.update { s -> s.copy(importing = Triple(name, read, size)) } },
                            onAnalysing = { _state.update { s -> s.copy(busy = "Finding separate parts…") } },
                            onSimplifying = { n ->
                                _state.update { s -> s.copy(busy = "Simplifying %,d triangles…".format(n)) }
                            },
                        )
                    }
                }
                _state.update {
                    it.copy(
                        importing = null, busy = null,
                        message = if (info.simplifiedFrom > 0)
                            "$name had %,d triangles, more than this device handles comfortably, so it was simplified to %,d."
                                .format(info.simplifiedFrom, info.triangles)
                        else null,
                    )
                }
                history.breakMerge()
                val obj = SceneObject(id, name, info, Transform(), 0f, 0f)
                edit { s -> Scene(placeNew(s.objects, obj, volume(), spacing()), id) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(importing = null, busy = null, message = "Couldn't read $name: ${e.message}") }
            } catch (e: OutOfMemoryError) {
                _state.update {
                    it.copy(importing = null, busy = null, message = "$name is too large to open on this device. Simplify it in your sculpting app and export again.")
                }
            }
        }
    }

    // ---------------------------------------------------------------- slicing

    fun slice() {
        val s = _state.value
        if (s.scene.objects.isEmpty() || s.slice is SliceState.Running || outOfBounds(s).isNotEmpty()) return
        if (settingProblems(s).any { it.second.error }) return
        // A calibration job adds its own settings on top (M11).
        val cal = s.calibration
        val jobProfile: Profile
        val placed = try {
            val global = if (cal == null) resolver(s)
            else SettingsResolver(settings.catalog, settings.catalog.preset(s.profileId), s.changes + Calibrations.jobChanges(cal))
            jobProfile = if (cal == null) profile(s) else global.profile()
            s.scene.objects.map { it to it.toPlaced(SettingsResolver.meshOverrides(global, it.settings)) }
        } catch (e: FormulaError) {
            _state.update { it.copy(message = "An object's own settings don't work: ${e.message}") }
            return
        }
        val stages = runner.stages
        _state.update { it.copy(slice = SliceState.Running(0, stages.size, stages.first()), message = null, layFlatMode = false) }
        sliceJob = viewModelScope.launch {
            try {
                // Painted objects: seam textures and support blocker/enforcer meshes (M10).
                val paintDir = File(workDir, "paint")
                val objects = withContext(Dispatchers.IO) {
                    paintDir.deleteRecursively()
                    placed.map { (o, p) ->
                        val paint = o.paint
                        if (paint == null || paint.isEmpty) p else {
                            val b = o.localBounds
                            PaintExport.prepare(p, paint, paintDir, "o${o.id}", o.transform.scale,
                                floatArrayOf(b.minX, b.minY, b.minZ, b.maxX, b.maxY, b.maxZ))
                        }
                    }
                }
                val out = File(workDir, "output.gcode")
                val result = runner.slice(objects, jobProfile, out) { done ->
                    _state.update { it.copy(slice = SliceState.Running(done, stages.size, stages.getOrNull(done))) }
                }
                if (cal != null) withContext(Dispatchers.IO) {
                    Calibrations.postProcess(result.gcode, cal,
                        jobProfile.float("layer_height_0")?.toDouble() ?: 0.2, jobProfile.float("layer_height")?.toDouble() ?: 0.2)
                }
                _state.update { it.copy(slice = SliceState.Done(result)) }
                loadPreview(result.gcode)
            } catch (e: CancellationException) {
                _state.update { it.copy(slice = SliceState.Idle) }
                throw e
            } catch (e: EngineException) {
                _state.update { it.copy(slice = SliceState.Failed(e.message ?: "Slicing failed.", e.logTail)) }
            } catch (e: Exception) {
                _state.update { it.copy(slice = SliceState.Failed("Slicing failed: ${e.message}", "")) }
            }
        }
    }

    /** Reads the toolpaths for the preview, off the main thread, and shows them. */
    private suspend fun loadPreview(gcode: File) {
        val d = filamentDiameter()
        val p = try {
            withContext(Dispatchers.IO) { GcodePreview.read(gcode, d) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _state.update { it.copy(message = "Couldn't read the toolpaths for the preview: ${e.message}") }
            return
        } catch (e: OutOfMemoryError) {
            _state.update { it.copy(message = "This job is too large to preview on this device.") }
            return
        }
        _state.update {
            // Only if nothing changed while reading.
            if ((it.slice as? SliceState.Done)?.result?.gcode != gcode) it
            else it.copy(preview = p, showPreview = true, previewLayer = p.layers.lastIndex.coerceAtLeast(0), previewSingleLayer = false)
        }
    }

    fun setShowPreview(on: Boolean) = _state.update { it.copy(showPreview = on && it.preview != null, layFlatMode = false) }

    fun setPreviewLayer(layer: Int) = _state.update { s ->
        val last = s.preview?.layers?.lastIndex ?: return@update s
        s.copy(previewLayer = layer.coerceIn(0, maxOf(last, 0)))
    }

    fun stepPreviewLayer(delta: Int) = setPreviewLayer(_state.value.previewLayer + delta)

    fun setPreviewSingleLayer(on: Boolean) = _state.update { it.copy(previewSingleLayer = on) }

    fun togglePreviewType(t: MoveType) = _state.update {
        it.copy(previewHidden = if (t in it.previewHidden) it.previewHidden - t else it.previewHidden + t)
    }

    fun setPreviewTravel(on: Boolean) = _state.update { it.copy(previewTravel = on) }

    fun cancelSlice() {
        sliceJob?.cancel()
    }

    fun suggestedGcodeName(): String {
        val objs = _state.value.scene.objects
        val base = objs.firstOrNull()?.name?.substringBeforeLast('.') ?: "model"
        return (if (objs.size > 1) "$base-and-${objs.size - 1}-more" else base) + ".gcode"
    }

    fun saveGcode(uri: Uri) {
        val result = (_state.value.slice as? SliceState.Done)?.result ?: return
        val resolver = getApplication<Application>().contentResolver
        viewModelScope.launch {
            val msg = try {
                withContext(Dispatchers.IO) {
                    resolver.openOutputStream(uri, "wt")?.use { out ->
                        result.gcode.inputStream().use { it.copyTo(out, 1 shl 16) }
                    } ?: error("Couldn't open the destination.")
                }
                "G-code saved."
            } catch (e: Exception) {
                "Couldn't save the G-code: ${e.message}"
            }
            _state.update { it.copy(message = msg) }
        }
    }

    fun clearMessage() = _state.update { it.copy(message = null) }

    private fun parse(text: String) = text.replace(',', '.').trim().toFloatOrNull()
    private fun fmt(v: Float, decimals: Int) = String.format(Locale.ROOT, "%.${decimals}f", v).trimEnd('0').trimEnd('.')

    private companion object {
        const val PAINT_BUSY = "Getting ready to paint…"
    }
}
