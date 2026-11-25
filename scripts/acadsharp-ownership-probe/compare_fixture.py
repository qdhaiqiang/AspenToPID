"""Compare a fixed synthetic fixture after removing only specified DXF defaults.

This experiment does not change the production round-trip checker.
"""
import json
import sys
import tempfile
from collections import Counter
from pathlib import Path

import ezdxf

if len(sys.argv) != 2:
    raise SystemExit("usage: compare_fixture.py converted-roundtrip.dxf")
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import dxf_exchange

root = Path(__file__).resolve().parents[2]
fixture = root / "artifacts/cad-compatibility/acadsharp-3.8.35-20261120"
snapshot = json.loads((fixture / "snapshot.json").read_text(encoding="utf-8"))
source = Path(sys.argv[1])

def inspect(raw):
    result = dxf_exchange.inspect(snapshot, "b441dde8-2c2e-457c-a4a3-944af29d3283", 2, raw)
    return {"blocked": result["blocked"], "issues": dict(Counter(item["type"] for item in result["items"]))}

before = inspect(source.read_bytes())
doc = ezdxf.readfile(source)
for name in ("P0_UNIT_RECT", "P0_UNIT_ELLIPSE", "P0_BOUNDARY"):
    for entity in doc.blocks[name]:
        for key, default in {"color": 256, "elevation": 0, "thickness": 0, "style": "Standard",
                             "align_point": (0, 0, 0), "extrusion": (0, 0, 1), "valign": 0}.items():
            if entity.dxf.is_supported(key) and entity.dxf.hasattr(key) and entity.dxf.get(key) == default:
                entity.dxf.discard(key)
with tempfile.TemporaryDirectory(prefix="aspen-dwg-compare-") as directory:
    normalized = Path(directory) / "experiment-only.dxf"
    doc.saveas(normalized)
    after = inspect(normalized.read_bytes())
print(json.dumps({"raw": before, "fixture_default_normalized": after}, ensure_ascii=False))
