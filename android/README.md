# MobileSlicer Android app

The app itself: Kotlin and Jetpack Compose, with CuraEngine running as a separate process.

## Modules

| Module | What it does |
| --- | --- |
| `engine` | The core, with no UI. `MeshImporter` turns STL (ASCII or binary) and OBJ into a clean binary STL. `EngineRunner` runs CuraEngine and reports progress. `Profile` loads the JSON profiles built by [`profiles/build_profiles.py`](../profiles/README.md). It also holds the engine binaries and Cura's setting definitions, which `prepare-engine.sh` copies in. |
| `app` | The Compose UI: open models, place them, slice, save the G-code. `viewport/` holds the 3D view (M3); `scene/` holds the objects, arranging, undo and picking (M4). |

## M1 scope

One screen:

1. **Open model:** any STL or OBJ, through Android's file picker. It's converted on import, so a Nomad Sculpt OBJ with vertex colours works. The screen shows the triangle count and the size as exported.
2. **Placement:** scale, height in millimetres, or **Fit to bed** and **Stand upright** for models exported with Y up. The engine centres the model on the bed and drops it to the plate. The size is checked against the profile's build volume (235 × 230 × 270 mm).
3. **Slice:** with one of the Fine, Normal or Fast PLA presets (M2), built from Cura's Neptune 4 Pro profile. The screen shows progress through the engine's six stages, and you can cancel.
4. **Save G-code:** anywhere, through the file picker. The screen shows print time, layers and filament.

After slicing, `GcodePostProcessor` writes the real print time, filament length and model bounds into the G-code header (the engine leaves placeholders in command-line mode, and printer software reads them). It also checks that no nozzle temperature mid-print falls more than 30 °C below the print temperature. If one does, the app refuses to save the file.

Since M2 the profiles come from Cura's own Elegoo Neptune 4 Pro definitions, with Elegoo's start and end G-code. M1 used a placeholder profile.

## Print settings (M8, part 1)

- **Settings are worked out on the device.** Until now the app shipped three flat profiles that `profiles/build_profiles.py` resolved on a desktop. Changing one setting needs the same work done again: in Cura, infill line distance follows infill density, and the Neptune profile even switches from grid to lines infill above 35%. So the build script now also writes `assets/settings/elegoo_neptune_4pro.json` (362 KB): every setting's definition, its formulas and limits, and each preset's layers.
  - The formulas are shipped already parsed, as small JSON trees, so the app never parses Python. `engine/settings` interprets them with Python's rules (integer and float division, banker's rounding, `str()` of floats), because the engine receives each value as the text Python would have produced.
  - `SettingsResolver` stacks the user's changes on top of the preset's layers, then the definitions, and repeats Cura's pre-slice steps (heating flags, `{placeholders}` in the start and end G-code). A full resolve takes about 10 ms on a desktop.
  - **Checked against the desktop:** with no changes, the app's result equals all three desktop profiles exactly, all 736 settings as text. With changes, it equals the desktop script's result in 6 cases (`profiles/make_resolver_fixture.py`: infill and temperature, tree support, skirt with random seam, 0.12 mm layers with gyroid infill, raft with other speeds, spiralize).
- **Print settings card** (replaces the Profile card): quality preset, infill density (slider in 5% steps, with the pattern Cura picks), walls, supports (on/off, normal or tree, touching the bed or everywhere), bed adhesion, seam position (back, shortest, random, sharpest corner), nozzle and bed temperatures.
  - A changed setting is marked with a dot and bold label, and has **Reset to …** showing the preset's value. **Reset all** clears every change.
  - Changes apply on top of whichever quality preset is chosen, as in Cura, and are kept between sessions.
  - Values past Cura's warning limits get a note; values past its hard limits block slicing until fixed.
  - Any change clears the slice and preview, like a model change.
- **Exit test on a desktop, part 1** (`tools/m8_settings_exit.sh`): the app's resolver applies layer height 0.25 mm, nozzle 215 °C, bed 65 °C, supports on, adhesion none and 4 walls. The script slices a T-shaped model with the desktop engine and finds each change in the G-code; the G-code also passes all 21 profile checks.

## Calibration prints (M11)

- **Calibrate card** (below Printer): four tests, each set up with a bottom (or first) value and a step, put on the bed in place of the current models (Undo brings them back), sliced and printed like any job. Afterwards, **Use this** next to the best segment puts its value in the print settings, or the profile in use.
  - **Temperature tower**: per 8 mm segment a plate, two pillars and a 14 mm bridge; six temperatures, hottest at the bottom (10 above to 15 below the current one by default). The app sets `M104` at each segment's first layer (layer 1 for the bottom one, so the first layer keeps its usual temperature) and rewrites the engine's own mid-print temperature commands. Result: `material_print_temperature`.
  - **Retraction test**: two 6 mm pillars 24 mm apart, a narrow ring marking each segment; 0.2 to 1.2 mm. The job uses relative extrusion, so each segment's retracts and the matching primes are rewritten to its distance; the end G-code's own retracts are left alone. Result: `retraction_amount`.
  - **Flow test**: five 18 × 18 × 3 mm squares, 90 to 110%, each with its own `material_flow` (a per-object setting, visible in each square's card). Result: `material_flow`, which Cura's wall, skin and infill flows follow.
  - **Pressure advance tower**: a 40 mm square tower, one wall, no infill or top, outer wall at 100 mm/s, `SET_PRESSURE_ADVANCE ADVANCE=` 0 to 0.1 every 5 mm. Pressure advance isn't a Cura setting, so the result goes into the start G-code as `SET_PRESSURE_ADVANCE ADVANCE=…`, replacing an earlier one.
- **Klipper command check**: when the app connects to the printer it reads Moonraker's `/printer/gcode/help`, and the pressure-advance test says whether the printer lists `SET_PRESSURE_ADVANCE`. The other three use only plain G-code (temperature and extrusion moves).
- Each test's settings for that print only (skirt instead of brim, and the ones above) are added at slice time and shown on the card; they don't change your print settings.
- **Exit test on a desktop** (`CalibrationTest`, desktop engine through the app's command line): each segment of the temperature tower runs at exactly its temperature; every retract in each retraction segment uses its distance and the end G-code is untouched; filament per flow square rises with its flow (the 110% square uses 1.19 times the 90% one's, skirt shared); the pressure advance tower has one wall and the six `SET_PRESSURE_ADVANCE` values in order; and every pick maps back to a profile that resolves, with followers (cooling minimum temperature, wall flows) following.

## Painting support and seams (M10, part 2)

- **Paint** in the Selected card turns on paint mode for that object. Brushes: **Block support** (red), **Force support** (blue), **Avoid seam** (yellow), **Prefer seam** (green) and **Erase**, with a brush size from 0.2 to 30 mm (on the bed). **Done painting** leaves paint mode; **Clear paint** removes it all.
  - With an S Pen the pen paints and fingers move the view as usual. With fingers only, one finger paints, two fingers orbit and pinch-zoom, three fingers pan. Taps don't select and models can't be dragged while painting.
  - Each stroke is one Undo step. Paint stays with the object, and Duplicate copies it; Simplify, Fill holes and Split clear it, since they change the triangles.
- **How it works:** paint is one value per mesh triangle per layer (support, seam). The brush (`MeshPainter`) bins the mesh's triangles in a uniform grid when paint mode starts (about 76 MB for a 1.7-million-triangle sculpt, freed when paint mode ends), walks a ray through the grid to find the triangle under the pen, and marks the triangles whose centres are within the brush radius. The view tints painted triangles through a per-vertex paint value (one byte per corner).
- **To the engine** (`PaintExport`): CuraEngine 5.13 reads painted seam areas from `<mesh>.png` and `<mesh>.uv` next to the STL: a grayscale PNG whose "Description" maps the `seam` feature to bits, and per-corner UVs; each triangle gets its own pixel. Painted support has no engine feature, so painted triangles become thin closed prisms sent as an `anti_overhang_mesh` (blocker) or a `support_mesh` with drop-down (enforcer), as Cura's support blockers are, with `meshfix_union_all` so overlapping prisms merge. Each is placed with the exact offset the engine gives its object (it centres a mesh on its own bounds).
- **Exit test** (`PaintTest`, desktop engine, through the app's export and command line): on a T whose slab needs support at both ends, a blocker painted under the left end removes all support there and leaves the right end's; with support off, an enforcer adds support only on the left; both still land correctly with the model turned 90° and scaled 150%; on a cylinder, avoid-seam paint on the left half moves the seam off it on all 133 layers.
- The brush is tested against testing every triangle (300 random rays, and brush lookups), and from below the T's slab marks only the underside squares in reach. The model shader change leaves the 19 existing viewport test scenes pixel-identical.

## Per-object settings (M10, part 1)

- **Settings for this object**, at the bottom of the Selected card: any of the 287 settings Cura allows per object (walls, top/bottom, infill, speed, support and more), for the selected object only, on top of the print settings.
  - Quick picks for the usual ones (infill density, walls, top and bottom layers, infill pattern, support) and a search over the rest. Each uses the same editor as All settings, with the changed marker, **Reset to …** (the print settings' value) and range notes; **Use the print settings for everything** clears them all.
  - The objects list shows how many settings an object has of its own. Duplicate and Split keep them, and they're part of the scene, so Undo and Redo cover them.
- **How they reach the engine** (`SettingsResolver.meshOverrides`): as Cura does it, the object is resolved in its own stack (print settings, then the object's changes) and every per-object setting whose value differs from the print settings is sent after that object's `-l`. So settings that follow a changed one follow per object too: 40% infill on one object also switches it to lines infill at 1.175 mm spacing on this printer, while the others keep grid.
- **Exit test** (`PerObjectTest`, with the desktop engine): two pillars sliced through the app's own command line, the left with 4 walls and 40% infill. On a mid layer the left one has 3 inner wall loops and 3.5 times the infill of the right one, which keeps the print settings' 2 walls.

## Your own profiles and G-code (M9, part 2)

- **Profiles card** (above Print settings): **Elegoo presets** plus each profile you made, as chips.
  - A profile is a name, a quality and material, and your changed settings. **Save as profile** keeps the current changes under a name; with a profile in use the button is **Duplicate**. **Rename**, **Delete** (asks first) and **Export** act on the profile in use; **Import** reads a profile file.
  - While a profile is in use, every change (settings, material, quality, G-code) is saved to it. Choosing **Elegoo presets** goes back to the presets with the loose changes you had there.
  - Profiles are kept on the device between sessions.
- **Profile files** (`ProfileFile`): small JSON files, e.g. `PETG strong.json`, with the format name and version, the printer, the quality and material keys, and only the changed settings, as plain JSON values. Like Cura's own profiles they store only changes, so they follow updates to the base settings. Import checks the format, version and printer, gives the profile a new id and a unique name, leaves out settings this app doesn't know (and says which), and refuses a profile that doesn't resolve.
- **Start and end G-code card**: both are editable, in a monospace field, with **Apply**, **Undo edits** and **Reset to Elegoo's**. Placeholders in braces are filled in when slicing, as Cura does: any setting, simple sums like `{machine_depth - 5}`, and `{if …}`/`{else}` blocks. A placeholder that can't be worked out is refused when you apply it, with the reason.
  - That needs a parser on the device: `FormulaParser` reads the Python expressions Cura uses into the same trees the desktop script ships. It gives Python's own parse tree for all 2,087 formulas in Cura's definitions and Elegoo's quality files (the 3 with list comprehensions aren't accepted, and G-code doesn't need them).
- **Exit test** (`tools/m9_profile_exit.sh`, `UserProfileTest`): a PETG Normal profile is duplicated and edited (4 walls, 25% infill, a start G-code line `M117 Printing {material_name} at {material_print_temperature + 5} C` and an end G-code beep), exported, and imported on "another device" (a separately loaded settings bundle). Both give the engine exactly the same 736 settings. Sliced on the desktop engine, the G-code has `M117 Printing Generic PETG at 220.0 C`, the beep at the end, PETG temperatures and 4 walls, and passes all 21 profile checks.

## Materials (M9, part 1)

- **Five materials:** Generic PLA, PETG, ABS, TPU 95A and ASA (1.75 mm, from Ultimaker's `fdm_materials` at the pinned 5.13.0), each with Elegoo's own Neptune 4 tuning for it. For example, PETG gets a 6 mm brim and the regular fan at half speed.
- **Four qualities per material:** Fine 0.10 mm, Normal 0.15 mm, Fast 0.20 mm and the new Extra Fast 0.30 mm, the layer heights Elegoo tunes for every material. That makes 20 presets in the settings bundle (389 KB).
- **Print settings card:** material chips above the quality chips. Switching material keeps the quality; switching quality keeps the material; both are remembered between sessions. Your changed settings stay on top, as in Cura. If you changed a temperature, the card notes that it applies to every material until reset.
- Everything that follows the material now does: temperatures in the start G-code, the safety check's minimum nozzle temperature, the filament weight estimate (each material's density) and the material name in the slice card.
- **Checks:**
  - The app's resolver reproduces all 20 desktop profiles exactly, all 736 settings each, and matches the desktop resolver in 4 more cases with changes on PETG, TPU, ABS and ASA (11 in all).
  - Each of the 20 profiles slices a 60 mm cube on the desktop engine and passes all 21 G-code checks. The fan check now accepts anything between Cura's regular and maximum fan speeds, as Cura varies it with layer time.
- The flat per-preset profiles moved out of the app to `profiles/flat/`: the app has resolved settings from the bundle since M8, and the flat files are only for desktop tools and tests.

## Print settings (M8, part 2): every setting

- **All settings card**, below Print settings: the 549 settings Cura lists that the app can edit (numbers, on/off, choices), in Cura's categories and order, with sub-settings indented.
  - Left out: the printer's own settings (bed size, start and end G-code: those come with M9), the second extruder, the engine's command-line settings, UltiMaker print reporting, list-valued settings, and the 37 settings Cura never shows.
  - Categories open one at a time. A category shows how many of its settings you changed.
  - Settings Cura hides in the current situation (their "enabled" formula is false, such as support settings while support is off) are hidden too, unless you changed them; then they say "Not used with the current settings".
  - **Search** matches the label, the internal name and Cura's description, with label matches first, and shows each match's category. **Changed only** lists just your changes.
  - Tap a setting's name for Cura's description. Numbers apply on Done or when the field loses focus; choices use a menu; on/off is a switch. Values show to six significant digits.
  - Changes share the same store as the simple card: the same markers, per-setting **Reset to …**, **Reset all**, range notes, and slicing blocked by hard-limit errors. Setting a value back to the preset's value clears the change.
- Every "enabled" and limit formula is evaluated in a test for all presets, with and without supports, raft and spiralize, and none fails. The app also treats a failing one as shown, so it can't crash the list.
- **Exit test, part 2** (`tools/m8_settings_exit.sh`): retraction 1.0 mm, Z hop 0.4 mm, fan 70% and ironing, set the app's way, sliced on two pillars and each found in the G-code. The ironing check counts low-flow passes on the top: 240 with ironing, 0 without. The G-code passes all 21 profile checks (the fan check now accepts the fan reaching its speed a layer early, as Cura does).

## Printing over Wi-Fi (M7)

- **Moonraker client** (`printer/Moonraker.kt`): plain `HttpURLConnection` and `org.json`, no new libraries. It reads `/server/info`, `/printer/info` and one `/printer/objects/query` per poll (Klipper state, nozzle and bed temperatures, `print_stats`, `virtual_sdcard` progress). It uploads with `POST /server/files/upload` (multipart, `root=gcodes`, `print=true` to start) and sends pause, resume and cancel. It reads the job's slicer estimate from `/server/files/metadata`.
  - The upload streams the file in 64 KB chunks with a fixed length, so a large job never sits in memory, and reports progress.
  - It handles both upload replies: newer Moonraker's `{"item": …, "print_started": …}` and older versions' `{"result": "<name>"}`.
  - It sends an `X-Api-Key` header when the printer asks for a key (HTTP 401).
  - Moonraker refuses to replace the file that is printing (HTTP 403); the app says so in plain words.
- **Address:** type the printer's IP, optionally with a port or `http://`. Without a port the app tries Moonraker's port 7125, then port 80, where Fluidd's web server passes the API through. The address that worked is saved and reconnected on the next launch.
- **Wi-Fi with no internet:** a printer on a travel router or its own hotspot gives Android a Wi-Fi network without internet, and Android then keeps mobile data as the default route. `LocalNetwork` opens every printer connection on the Wi-Fi network itself (Ethernet next, for a USB adapter), so requests to 192.168.x.x never go out over mobile data. Nothing else about the device's routing changes.
- **Plain HTTP:** Moonraker serves HTTP with no certificate on the local network, so the app allows cleartext traffic (`res/xml/network_security_config.xml`). It only connects to the address you enter.
- **Printer card:**
  - While the app is on screen it polls every 2 s (every 5 s after a failure, showing the last known status): Klipper state, temperatures, job name, progress, time printing and the slicer's estimate.
  - **Print** asks first ("make sure the bed is clear"), checks that Klipper is ready and no job is running, then uploads a copy of the G-code and starts it. **Upload only** sends it for later.
  - **Pause**, **Resume** and **Cancel print** (cancel asks first).
  - Polling stops when the app goes to the background.
- **Tested on a desktop** against a fake Moonraker in `MoonrakerTest` (11 tests: status, upload byte for byte with progress, start, controls, API key, unreachable and non-Moonraker hosts, the file-in-use refusal). The request and reply formats were checked against Moonraker's source. It hasn't talked to a real printer yet; that's the device test.
- **Android 17:** apps targeting API 37 will need the new local-network permission. MobileSlicer targets API 36, so it doesn't yet; this needs handling when the target goes up.

## G-code preview (M6)

- **Toolpaths from the G-code itself:** after slicing, `GcodePreview` reads the saved file, the same file you print. It's a byte-level parser with no allocation per line. It follows G0/G1 with absolute or relative positioning and extrusion, G92 resets, and Cura's `;LAYER:`, `;TYPE:` and `;TIME_ELAPSED:` comments.
  - The purge line before the first layer and the end G-code after the last layer's time stamp are left out.
  - Each extrusion's width comes from its filament: volume ÷ length ÷ layer height, the rectangle Cura plans with.
  - Filament counts only new extrusion, not the push back after a retraction.
  - On a desktop, your 11.7 MB, 862-layer job from the M5 test reads in 0.3 s, giving 336,628 beads and 42,447 travel moves. That's 10 MB of draw data, outside the Java heap.
- **Drawing:** each bead is one instance of a small diamond-section tube, 32 bytes per move on the GPU. One instanced draw call covers every visible layer: the layer limit is a vertex-attribute offset, since OpenGL ES 3.0 has no base instance. The tubes use the same lighting as the models. Colours follow the usual slicer convention: red outer wall, green inner walls, yellow top and bottom, orange infill, cyan support, teal skirt and brim. Layers below the selected one are a little darker. Travel moves are blue lines.
- **Controls:**
  - A layer slider over the view, with − and + buttons, showing layer, Z and "printed by" time from the engine's per-layer estimate.
  - A Preview card to switch between models and toolpaths, turn each move type and travel on or off (with each type's share of the path), and show only the selected layer.
  - The preview opens by itself after slicing. Any change to the scene or the profile clears it, as it clears the slice.
- The slice card's print time and filament figures are the engine's estimates, as before.
- **Faster drawing for big jobs** (0.9.1, after the rover body test: 743,307 moves, 26 MB of G-code, laggy on the tablet):
  - Each move's bead is drawn from its 8 distinct corners through an index list, instead of 24 separate vertices. The lighting was already worked out per pixel, so the picture is identical (all 8 preview test scenes match pixel for pixel), with about a third of the vertex work.
  - The renderer regroups the moves by type and layer when it uploads them (`PreviewBatches`), so each type is one draw over its own layers. Inner walls below the top layer shown are skipped while the outer wall and skin are drawn: the outer wall covers their sides and the layers above cover their tops. Renders with and without the skip differ in under 0.03% of pixels (edge noise), seen from above, from below and cut at mid-height. Infill is still drawn on every layer, because it shows through the gaps in a mid-height layer's sparse infill.
  - On the rover body this draws 476,000 beads instead of 743,000, and runs the vertex shader about 3.8 million times per frame instead of 17.8 million.

## Mesh health (M5): floating parts and splitting

- **Parts on import:** `MeshParts` finds a mesh's connected parts, meaning triangles joined through shared corners (corners are matched by exact coordinates, which is how exporters write shared vertices). It then rewrites the mesh with each part's triangles together, largest part first, recording each part's exact bounds and its own sample points.
  - A single-part mesh, the usual case, is just renamed with no rewrite.
  - A "triangle soup" with more than 10,000 parts is treated as one part.
  - On a desktop, importing 2 million triangles takes about 2–3 s in all.
  - Sample points now also cover the surface of large triangles, spaced 1/100 of the model's size, so flat faces of simple models count too.
- **Floating parts:** a part floats when, after the object's rotation and scale, its lowest point is more than 0.3 mm above the bed, and no part that reaches lower has surface inside its box. So an eye pushed into a head, a hat sitting on one, or an arm sticking out of a body counts as attached, while a loose piece above the model doesn't. This works from sample points, so it's an estimate.
- **Shown:** floating parts are drawn in purple. The objects list, the selected object's card and the slice card all say how high they start. Slicing is still allowed, since supports (M8/M10) are what make such parts printable.
- **Split into parts:** the selected object's card has a **Split into parts** button when its mesh has more than one part. Parts whose surfaces come within 0.3 mm of each other (at the object's scale) stay together, so an articulated figure stays one object while a loose figure becomes its own. `MeshParts.touchingGroups` buckets the sample points on a grid and joins parts with points that close, so the real reach is 0.3 mm plus about 1% of the model's size. `MeshParts.extract` copies each group's triangle ranges and sample points into a mesh file of its own.
  - Each new object keeps the scale and rotation and stays where it was over the bed, then rests on the bed like any object. A floating piece drops down. If pieces end up overlapping, the app says so and **Arrange** spaces them out.
  - Splitting is one undo step. When every part touches another, the app says the object stays as it is.

## Mesh health (M5): holes and broken edges

- **Edge check on import:** while finding parts, the importer has every triangle's welded corner ids. It sorts the triangles' edges (24 bytes per triangle, freed afterwards) and counts how each edge is used. A clean, closed part has every edge shared by exactly two triangles running it opposite ways. Per part, the check counts:
  - **open edges** (one triangle), traced into **hole** outlines where they close into rims;
  - **non-manifold edges** (three or more triangles: doubled or overlapping faces);
  - **flipped edges** (two triangles running the same way: a face inside out);
  - **flat triangles** (two corners in one place).
  - It's skipped above 8 million triangles. Rims aren't traced beyond 200,000 open edges, or for parts of fewer than 4 triangles. A mesh averaging under 4 triangles per part is treated as a triangle soup: one part, not separate objects.
  - Importing 2 million triangles still takes about 1–1.4 s on a desktop with the check included.
- **Shown:** hole rims are drawn as green lines over everything, so holes on the far side show too. The selected object's card has a **Mesh check** section and the objects list a short note. A clean mesh says "closed, no problems found".
- **Fill holes** (`MeshRepair.fillHoles`) closes every traced hole with a fan of triangles from the middle of its rim, running the opposite way to the triangles beside it so it faces outwards. It then checks the mesh again, and is one undo step. It suits the flat, roughly round openings exporters leave; an odd-shaped hole is closed, though not neatly.
- **Leftover open edges:** an object with open edges gets CuraEngine's `meshfix_extensive_stitching` for that object only. Non-manifold and flipped edges are reported but left to the engine, which slices them fine (see below).
- **Nothing to print:** when the engine finds no closed outline in any layer, the app says so and points to Fill holes, instead of offering empty G-code.

### Exit test, broken half (desktop)

`tools/broken_meshes.py` writes seven broken meshes plus a clean control: two holes cut in a sphere, a box with a missing wall, 10% of faces flipped, every face doubled plus two cubes touching along an edge, flat and non-finite triangles, a triangle soup with no shared corners, and all of these at once. `BrokenMeshesTest` imports them as the app does and fills their holes. `tools/slice_broken.sh` slices every result with the desktop engine and the Normal profile.

```
python3 tools/broken_meshes.py engine/build/broken
./gradlew :engine:testDebugUnitTest --tests '*BrokenMeshesTest*'
tools/slice_broken.sh
```

All of them slice without crashing. The only empty result is the box with a missing wall: no layer has a closed outline, even with stitching. After Fill holes it slices to 100 layers. In the app, that case now gives the message above. Filling the cut sphere's holes gives it a closed top and side again (81,698 extrusion moves, against 69,386 open).

## Mesh health (M5): dense meshes and units

- **Native simplifier:** `libmeshsimplify.so` is meshoptimizer 1.2's simplifier plus a small JNI wrapper, `engine/jni/meshsimplify.cpp`. It reads a binary STL, welds it, simplifies it and writes the result, all in native memory, so dense sculpts never touch the Java heap. Hole rims are locked, so Fill holes still works afterwards. Triangles left back to back are dropped: same-facing duplicates keep one, and opposite pairs cancel. The surface error is in absolute units, and the app works it out from a distance in mm at the object's current scale.
- **Simplified on import:** meshes over 6 million triangles are thinned to 3 million before anything else reads them. The surface may move by at most 0.2% of the model's diagonal, and in practice by far less. The app says how many triangles the file had, and the object's card says how far the surface moved.
- **Simplify button:** offered from 200,000 triangles, with tolerances of 0.01, 0.02 or 0.05 mm at the object's size. It's one undo step.
- **Units:** a model under 5 mm across, still at 100%, gets one-tap guesses of centimetres, inches or metres. A guess is offered only when the result is at least 10 mm and fits the build volume.
- **Running out of memory** while reading a file now gives a message instead of crashing the app.

### Exit test, dense half (desktop)

| | Triangles | Time | Peak memory | Result |
| --- | --- | --- | --- | --- |
| A 12-million-triangle bumpy sculpt (600 MB STL), imported the app's way with a 512 MB Java heap | 12,000,100 → 2,998,586 | 15 s | native simplifier 1.37 GB (measured on the command-line build) | Closed; surface moved at most 0.0095 mm |
| Sliced as imported (3 million) | | 29 s | engine 0.86 GB | 576 layers, 3 h 34 min, 64,863 mm³ |
| Sliced at the original 12 million | | 62 s | engine 2.8 GB | 576 layers, 3 h 34 min, 64,868 mm³ |

The two G-code files print the same, to within 13 s and 5 mm³ of filament, but the engine needs about a third of the memory for the simplified mesh. Both pass 20 of 21 checks against the Normal profile. The one miss is the fan check: this test blob rests on a point, so its first layer takes almost no time to print, and the engine's minimum-layer-time cooling runs the fan at about 20% on it, as desktop Cura does. Models with a real base pass it. Simplifying a 2-million-triangle version of the same shape stays clean at 0.001 and 0.005 mm. At about 0.01 mm a few edges (3 here, 34 on the 12-million-triangle mesh) end up shared by more than two faces, which the mesh check reports and the engine slices fine.

## Several objects (M4)

- **Objects:**
  - **Add model** imports another STL or OBJ. It goes in the middle of the bed, or everything is re-arranged if the middle is taken.
  - Tap an object (in the view or the list) to select it. Drag it in the view to move it: it follows your finger across the bed.
  - **Arrange** lays everything out in rows, largest first. Objects are spaced for their brims (2 × `brim_width` + 4 mm) and the whole layout is centred.
- **Selected object:**
  - Scale or height, and **Fit to bed**.
  - Rotate 90° around X, Y or Z, or 45° around Z. X 90° stands up a model exported with Y up.
  - **Lay flat…**, then tap the face that should rest on the bed.
  - Reset rotation, **Duplicate** and **Delete**.
- **Always on the bed:** objects are dropped onto the bed automatically, like Cura's "drop down to build plate".
- **Warnings:**
  - Objects outside the build volume turn red, and slicing waits until they're back.
  - Overlapping objects get a warning, since they'd print fused together.
- **Undo/Redo:** in the top bar. A drag, or typing into one field, is one step.
- **Slicing:** all objects go to the engine together. Each gets its own `mesh_rotation_matrix` (rotation and scale) and is loaded with `-l`. It's then centred, dropped and moved with `center_object` and `mesh_position_x/y` (see `EngineRunner.buildCommand`).
- **Bounds after rotation:**
  - Exact for 90° turns, from the import bounds.
  - For other angles the importer keeps a sample of the mesh's vertices: one per cell of a grid 1/400 of the model's size (about 200,000 points for a 2-million-triangle sculpt, adding about 0.7 s to the import on a desktop).
  - The engine always drops objects onto the bed exactly; the samples only affect what the app draws.
- **Lay flat:** reads the object's mesh file and finds the tapped face with a ray-triangle test, then rotates that face to point straight down.

Desktop check: `tools/check_placement.py PROFILE OUT_DIR` slices the three-object layout written by `ViewportScenesTest` and checks each object's extent in the G-code against where the app draws it. Run the unit tests first.

## 3D viewport (M3)

An OpenGL ES 3.0 view of the bed (235 × 230 mm, 10 mm grid with heavier lines every 50 mm), the build-volume outline and the model.

- **Gestures:** one finger orbits, two fingers pan and pinch to zoom, and a double tap or **Fit view** frames the model. Each newly opened model is framed automatically. The camera stays at least 1 mm above the bed: the bed is opaque, so a view from underneath shows nothing.
- **Placement:** the model is drawn exactly where CuraEngine will put it, using `modelMatrix()`. That is the same scale and stand-upright transform the engine receives, then centred on the bed and resting on it. It turns red when it doesn't fit the build volume.
- **The bed** sits 0.2 mm below Z = 0 (`BED_Z`), so a model resting on Z = 0 never fights it for depth. An earlier version pushed the bed back with a polygon offset instead, which let the model's contact patches show through the bed from below.
- **Rendering:**
  - The model is uploaded once, streamed in chunks from the importer's STL. Only positions are stored (36 bytes per triangle, about 72 MB for 2 million triangles).
  - The fragment shader computes flat-shading normals from screen-space derivatives.
  - Lighting is a key light from the upper left plus a headlight. It's two-sided, so meshes with flipped faces still read well.
  - The view draws only when something changes, with 4× multisampling where the device offers it.
- **Layout:** on screens at least 840 dp wide (a tablet in landscape) the viewport fills the left and the controls sit in a panel on the right. On a phone the viewport is on top, with the controls below.
- **Exit-test readout:** the corner shows the triangle count, the frame rate while the view is moving, and how long the model took to load.

Desktop checks, since a device isn't available in the build environment:
- `tools/check_shaders.py` compiles the shaders embedded in the Kotlin source with Khronos `glslangValidator`.
- `ViewportScenesTest` writes the matrices the app computes for a few scenes. `tools/render_preview.py` then draws them with the same shaders in WebGL2, through headless Chromium on SwiftShader. Run the unit tests first, then: `NODE_PATH=$(npm root -g) python3 android/tools/render_preview.py OUT_DIR`.

## Building

Build the engine first (see [`engine/README.md`](../engine/README.md)), then:

```sh
export ANDROID_NDK_HOME=/path/to/android-ndk-r29
android/prepare-engine.sh                 # copies the engine and definitions in
echo "sdk.dir=/path/to/android/sdk" > android/local.properties
cd android
./gradlew :engine:testDebugUnitTest       # importer tests, on the desktop JVM
./gradlew :app:assembleRelease            # app/build/outputs/apk/release/app-release.apk
```

Release builds are shrunk with R8 and signed with the local debug key, for sideloading.

To time the importer on a large file: `MOBILESLICER_LARGE_MESH=/path/to/mesh.obj ./gradlew :engine:testDebugUnitTest --tests '*LargeFile*' -i`.

## Desktop checks done for M1

| Check | Result |
| --- | --- |
| Importer unit tests (OBJ with colours, exponents, quads, negative indices and CRLF; ASCII and binary STL; bad input) | 8 of 8 pass |
| OBJ cube converted by the importer vs the original STL cube | Identical G-code toolpaths |
| Stand upright and scale on a 10 × 40 × 10 mm box | 50 layers as is, 200 upright, 100 upright at 50% |
| 2-million-triangle sphere OBJ with vertex colours (74 MB) | Import 1.2 s; slice 3.5 s; engine peak memory 417 MB (desktop) |
| G-code post-processor unit tests (header fill-in, unsafe temperature detection) | 3 of 3 pass |
| Test cube at 15%, 50%, 100% and 300% scale after the `cool_min_temperature` fix | Nozzle 215 °C on layer 0, 210 °C after, off only at the end, at every size |

## Found on the first device test

The first Nomad export (about 3 mm tall, since Nomad doesn't export in millimetres) produced G-code that switched the nozzle heater off on layer 0. The cause was `cool_min_temperature`: when a layer prints faster than the minimum layer time, the engine lowers the nozzle temperature towards this value. Cura's formula sets it to the print temperature, but the definitions' fallback is 0 °C. Small models have only short layers, so the nozzle was turned down towards 0. The profile now sets it, and the temperature check above catches this kind of fault if another setting causes it. Resolving settings properly is M2's job.

## Device results

| Date | Device | Model | Result |
| --- | --- | --- | --- |
| 2026-11-24 | Samsung Galaxy S25 Ultra, Android 17 | Nomad Sculpt export ("Senhor Leite"), scaled to 28.3 mm tall | **M1 exit test passed.** Sliced end to end on the device in 2.4 s: 142 layers, 14 min 9 s, 0.69 m of filament. The G-code was checked: header filled in, safe temperatures throughout, centred on the bed, extrusion on every layer. |
| 2026-11-25 | Samsung Galaxy S25 Ultra, Android 17 | Nomad Sculpt teddy bear, 4,498,610 triangles, scaled to 64.6 mm | **M3 exit test passed.** Loaded in 0.4 s and stayed at 98–114 fps while orbiting, panning and zooming. Two fixes came out of the test: the model's base showed through the bed when seen from below, and **Fit to bed** was squeezed on a phone. |
| 2026-11-25 | Samsung Galaxy Tab S8+, landscape | Same 4.5-million-triangle teddy bear, version 0.3.1 | Sits flat on the bed with the fixes in place. About 55 fps while moving, and still smooth to use. First run of the tablet layout, with the viewport beside the settings panel. |
| 2026-11-25 | Samsung Galaxy Tab S8+, landscape | Three Nomad Sculpt exports (2,057,182 triangles in total): one laid flat, one rotated, arranged | **M4 exit test passed.** Three objects sliced together on the tablet in 7.7 s: 532 layers, 3 h 21 min, 30.35 m of PLA. The viewport stayed at 121 fps. The G-code passes all 21 checks against the Normal profile. **Found:** one export held a second, tiny figure far from the main one, a leftover object in the Nomad scene. It would print in mid-air, starting 74 mm above the bed. Detecting floating parts is planned for M5 (mesh health). |
| 2026-11-25 | Samsung Galaxy Tab S8+, landscape | Version 0.5.0: "Jesus and Us" (two figures made of many parts, one figure loose) plus a carabiner and a jug, 7,454,422 triangles in all | **Floating parts passed.** Lying down, the loose figure and parts of the large figure that lift off the bed (such as the torso, 0.32 mm up) showed in purple: "8 separate parts start 0.32–113.2 mm above the bed". Stood up with X 90°, the loose figure reached the bed and only 2 parts were left, starting 51.5 mm up. About 36 fps with 7.4 million triangles. The G-code (861 layers, 1 h 56 min, 8.96 m) passes all 21 checks against the Normal profile. |
| 2026-11-29 | Samsung Galaxy Tab S8+, Neptune 4 Pro | Version 0.6.2: Nomad Sculpt bust, 15 mm tall, 75 layers | **M6 exit test passed.** Printed in 7–8 min against an estimate of 7 min 28 s (heating not counted). The print matched the preview. The end-of-print string from the stock 0.2 mm lift led to the 2 mm lift in 0.6.2. |
| 2026-11-30 | Samsung Galaxy Tab S8+, Neptune 4 Pro on a travel router | Version 0.7.0: 10 mm cube, 50 layers, estimate 4 min 45 s | **M7 exit test passed.** Connected, sent and started over Wi-Fi with no flash drive or PC. Pause and resume worked. The card read about 5 min printing; with the pause, about 6 min end to end (stopwatch 6 min 5 s). |
