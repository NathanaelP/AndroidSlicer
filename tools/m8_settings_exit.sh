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
python3 "$REPO/profiles/check_gcode.py" "$PROFILE" "$G" | tail -3
exit $fail
