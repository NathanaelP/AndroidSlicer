#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Writes a test fixture: settings resolved by this script's Resolver with user changes on top.

The app's Kotlin resolver (engine/settings) must give the same strings for the same changes;
SettingsResolverTest compares them. Run after build_profiles.py.
"""
from __future__ import annotations

import json
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import build_profiles as bp  # noqa: E402

# Each case: preset, then user changes as Cura would store them (literal strings).
CASES = [
    ("normal", {"infill_sparse_density": "40", "material_print_temperature": "215"}),
    ("normal", {"support_enable": "True", "support_structure": "tree", "support_type": "everywhere"}),
    ("fast", {"adhesion_type": "skirt", "z_seam_type": "random", "wall_line_count": "3"}),
    ("fine", {"layer_height": "0.12", "infill_pattern": "gyroid", "material_bed_temperature": "65"}),
    ("normal", {"adhesion_type": "raft", "speed_print": "150", "retraction_amount": "1.2", "cool_fan_speed": "80"}),
    ("normal", {"adhesion_type": "none", "top_layers": "8", "infill_sparse_density": "0", "magic_spiralize": "True"}),
    # The device test that showed patchy normal supports (2026-11-30).
    ("normal", {"support_enable": "True", "support_type": "everywhere", "z_seam_type": "random"}),
    # Other materials (M9).
    ("petg:normal", {"support_enable": "True", "cool_fan_speed": "40"}),
    ("tpu:fast", {"retraction_amount": "0.8", "speed_print": "30"}),
    ("abs:fine", {"adhesion_type": "brim", "material_bed_temperature": "100"}),
    ("asa:extra_fast", {}),
]


def main() -> int:
    src = Path.home() / "mobileslicer-build" / "src"
    out = bp.REPO / "android" / "engine" / "src" / "test" / "resources" / "resolver-cases.json"
    chain, definitions = bp.load_definitions(src)
    presets = {f"{p.material}:{p.id}": p for p in bp.PRESETS}
    cases = []
    for preset_id, changes in CASES:
        preset = presets[preset_id if ":" in preset_id else f"pla:{preset_id}"]
        stack = bp.preset_stack(src, preset, chain)
        resolver = bp.Resolver(definitions, [bp.Layer("user", changes)] + stack.layers)
        values = resolver.all_values()
        bp.apply_start_slice_job(values, resolver, stack.quality_name, stack.material)
        user = {k: resolver.convert(k, v) for k, v in changes.items()}
        cases.append({
            "preset": preset.full_id,
            "user": user,
            "settings": {k: bp.to_engine_string(values[k]) for k in sorted(values)},
        })
    # Every formula's source text, for the app's own parser to match (FormulaParserTest).
    sources = []
    for key, d in definitions.items():
        for prop in ("value", "resolve", "enabled", "minimum_value", "maximum_value", "minimum_value_warning", "maximum_value_warning"):
            if isinstance(d.get(prop), str):
                sources.append([key, prop, d[prop]])
    for p in bp.PRESETS:
        for layer in bp.preset_stack(src, p, chain).layers:
            for key, raw in layer.values.items():
                if raw.startswith("=") and key in definitions:
                    sources.append([key, "layer", raw[1:]])
    sources = [list(t) + [bp.formula_json(t[2])] for t in dict.fromkeys(tuple(x) for x in sources)]
    (out.parent / "formula-sources.json").write_text(json.dumps(sources, indent=0) + "\n", encoding="utf-8")
    print(f"formula-sources.json: {len(sources)} formulas")
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(json.dumps(cases, indent=0, ensure_ascii=False) + "\n", encoding="utf-8")
    print(f"{out.name}: {len(cases)} cases")
    return 0


if __name__ == "__main__":
    sys.exit(main())
