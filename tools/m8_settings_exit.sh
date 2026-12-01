#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-or-later
# M8 exit test on a desktop: change settings the app's way (SettingsResolverTest writes the
# resolved profile), slice an overhanging model with the desktop CuraEngine, and check that
# each change shows up in the G-code.
set -euo pipefail
REPO="$(cd "$(dirname "$0")/.." && pwd)"
OUT="${1:-$REPO/android/engine/build/m8-exit}"
mkdir -p "$OUT"
(cd "$REPO/android" && ./gradlew -q :engine:testDebugUnitTest --tests '*SettingsResolverTest.writesTheExitTestProfile*')
PROFILE="$REPO/android/engine/build/m8-exit-profile.json"

# A "T": a 10 mm column with a 40 mm slab on top, so the slab's ends need support.
python3 - "$OUT/tee.stl" <<'PY'
import struct, sys
def box(x0, y0, z0, x1, y1, z1):
    v = [(x, y, z) for x in (x0, x1) for y in (y0, y1) for z in (z0, z1)]
    q = [(0, 1, 3, 2), (4, 6, 7, 5), (0, 4, 5, 1), (2, 3, 7, 6), (0, 2, 6, 4), (1, 5, 7, 3)]
    tris = []
    for a, b, c, d in q:
        tris += [(v[a], v[b], v[c]), (v[a], v[c], v[d])]
    return tris
tris = box(-5, -5, 0, 5, 5, 20) + box(-20, -5, 20, 20, 5, 25)
with open(sys.argv[1], "wb") as f:
    f.write(b"\0" * 80 + struct.pack("<I", len(tris)))
    for t in tris:
        f.write(struct.pack("<3f", 0, 0, 0))
        for p in t: f.write(struct.pack("<3f", *p))
        f.write(b"\0\0")
PY

python3 "$REPO/profiles/slice_desktop.py" "$PROFILE" "$OUT/tee.stl" "$OUT/tee.gcode" > "$OUT/slice.txt"
G="$OUT/tee.gcode"
fail=0
check() { if eval "$2"; then echo "PASS  $1"; else echo "FAIL  $1"; fail=1; fi; }
check "layer height 0.25 mm"            'grep -q "^;Layer height: 0.25$" "$G"'
check "nozzle 215 °C after layer 0"      'grep -q "^M104 S215" "$G"'
check "bed 65 °C"                        'grep -Eq "^M(140|190) S65" "$G" || grep -q "M190 S65" "$G"'
check "support printed"                  'grep -q "^;TYPE:SUPPORT" "$G"'
# Adhesion none: no brim around the model. Cura still gives the support its own small brim
# (support_brim_enable), typed SKIRT too, so check nothing of that type surrounds the column
# (X 112.5-122.5 on the bed); the support only sits under the slab's two ends.
around=$(awk '/^;TYPE:SKIRT/{on=1;next} /^;TYPE:/{on=0} on && /^G1 .*E/' "$G" | grep -o "X[0-9.]*" | awk '{x=substr($1,2)+0; if (x > 113 && x < 122) n++} END{print n+0}')
check "no brim around the model (adhesion none; $around skirt-type moves by the column)" '[ "$around" -eq 0 ]'
# 4 walls: on a mid-column layer, the inner-wall block has 3 closed loops (4 walls minus the outer one).
loops=$(awk '/^;LAYER:40$/{on=1} /^;LAYER:41$/{on=0} on' "$G" | awk '/^;TYPE:WALL-INNER/{w=1;next} /^;TYPE:/{w=0} w && /^G0 /{n++} END{print n+0}')
check "4 walls (3 inner loops on layer 40, found $loops)" '[ "$loops" -ge 3 ]'
echo
python3 "$REPO/profiles/check_gcode.py" "$PROFILE" "$G" | tail -1

# Part 2: settings from the full list, on two separate pillars so every layer has a
# retraction and a travel between them.
echo
python3 - "$OUT/pillars.stl" <<'PY'
import struct, sys
def box(x0, y0, z0, x1, y1, z1):
    v = [(x, y, z) for x in (x0, x1) for y in (y0, y1) for z in (z0, z1)]
    q = [(0, 1, 3, 2), (4, 6, 7, 5), (0, 4, 5, 1), (2, 3, 7, 6), (0, 2, 6, 4), (1, 5, 7, 3)]
    t = []
    for a, b, c, d in q: t += [(v[a], v[b], v[c]), (v[a], v[c], v[d])]
    return t
tris = box(-20, -5, 0, -10, 5, 15) + box(10, -5, 0, 20, 5, 15)
with open(sys.argv[1], "wb") as f:
    f.write(b"\0" * 80 + struct.pack("<I", len(tris)))
    for t in tris:
        f.write(struct.pack("<3f", 0, 0, 0))
        for p in t: f.write(struct.pack("<3f", *p))
        f.write(b"\0\0")
PY
P2="$REPO/android/engine/build/m8-exit-profile-2.json"
python3 "$REPO/profiles/slice_desktop.py" "$P2" "$OUT/pillars.stl" "$OUT/pillars.gcode" > "$OUT/slice2.txt"
G="$OUT/pillars.gcode"
# Retraction 1.0 mm: in absolute E, a retract is a move with only E, 1.0 below the previous E.
retracts=$(awk '/^;LAYER:10$/{on=1} /^;LAYER:11$/{on=0} on' "$G" | python3 -c '
import re, sys
e = 0.0; out = set()
for line in sys.stdin:
    m = re.search(r"E([-\d.]+)", line)
    if not m or not line.startswith(("G0", "G1")): continue
    v = float(m.group(1))
    if "X" not in line and "Y" not in line and v < e: out.add(round(e - v, 3))
    e = v
print(" ".join(map(str, sorted(out))))')
check "retraction 1.0 mm (found: $retracts)"  '[ "$retracts" = "1.0" ]'
# Z hop 0.4 mm: travel moves rise 0.4 above the layer (layer 10 is at Z 1.65 with 0.15 mm layers).
check "z hop 0.4 mm on travel"               'awk "/^;LAYER:10\$/{on=1} /^;LAYER:11\$/{on=0} on" "$G" | grep -q "Z2.05"'
check "fan 70% (M106 S178.5)"                 'grep -q "^M106 S178.5" "$G"'
# Ironing: on the top layer, skin-typed passes extruding about 10% of normal (ironing_flow).
ironing=$(python3 - "$G" <<'PY'
import math, re, sys
lines = open(sys.argv[1]).read().split("\n")
x = y = e = 0.0; typ = None; low = 0
for l in lines:
    if l.startswith(";TYPE:"): typ = l[6:]
    if not l.startswith(("G0", "G1")): continue
    m = dict((k, float(v)) for k, v in re.findall(r"([XYE])([-\d.]+)", l))
    nx, ny = m.get("X", x), m.get("Y", y)
    if "E" in m:
        d = math.hypot(nx - x, ny - y)
        if typ == "SKIN" and m["E"] > e and d > 1 and (m["E"] - e) / d < 0.004: low += 1
        e = m["E"]
    x, y = nx, ny
print(low)
PY
)
check "ironing passes on top ($ironing low-flow skin moves)" '[ "$ironing" -gt 20 ]'
echo
python3 "$REPO/profiles/check_gcode.py" "$P2" "$G" | tail -1
exit $fail
