#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-or-later
# M9 exit test on a desktop: a profile duplicated, edited (settings and start/end G-code),
# exported and imported on "another device" (UserProfileTest), then sliced with the desktop
# engine and checked in the G-code.
set -euo pipefail
REPO="$(cd "$(dirname "$0")/.." && pwd)"
OUT="${1:-$REPO/android/engine/build/m9-exit}"
mkdir -p "$OUT"
(cd "$REPO/android" && ./gradlew -q :engine:testDebugUnitTest --tests '*UserProfileTest*')
P="$REPO/android/engine/build/m9-exit-profile.json"
python3 "$REPO/profiles/slice_desktop.py" "$P" /root/ce-5.13.0/tests/integration/resources/cube.stl "$OUT/cube.gcode" --scale 3 > "$OUT/slice.txt"
G="$OUT/cube.gcode"
fail=0
check() { if eval "$2"; then echo "PASS  $1"; else echo "FAIL  $1"; fail=1; fi; }
check "edited start G-code, placeholder filled in"  'grep -q "^M117 Printing Generic PETG at 220.0 C" "$G"'
check "edited end G-code"                           'grep -q "^M300 S440 P200 ; beep" "$G"'
check "PETG temperatures (M109 S215)"               'grep -q "^M109 S215" "$G"'
loops=$(awk '/^;LAYER:60$/{on=1} /^;LAYER:61$/{on=0} on' "$G" | awk '/^;TYPE:WALL-INNER/{w=1;next} /^;TYPE:/{w=0} w && /^G0 /{n++} END{print n+0}')
check "4 walls (3 inner loops on layer 60, found $loops)" '[ "$loops" -ge 3 ]'
echo
python3 "$REPO/profiles/check_gcode.py" "$P" "$G" | tail -1
exit $fail
