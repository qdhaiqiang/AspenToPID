"""Extract explicit DXF INSERT/ATTRIB handle associations for the isolated probe."""
import json
import sys
from pathlib import Path
import ezdxf

if len(sys.argv) != 3:
    raise SystemExit("usage: owners.py input.dxf new-owners.json")
target = Path(sys.argv[2])
doc = ezdxf.readfile(sys.argv[1])
insertions = list(doc.modelspace().query("INSERT"))
if any(not i.dxf.handle or any(not a.dxf.handle or a.dxf.owner != i.dxf.handle for a in i.attribs) for i in insertions):
    raise SystemExit("missing or inconsistent explicit handles")
mapping = {i.dxf.handle: [a.dxf.handle for a in i.attribs] for i in insertions}
handles = [a for group in mapping.values() for a in group]
if len(mapping) != len(insertions) or len(handles) != len(set(handles)):
    raise SystemExit("duplicate insert or attribute handle")
with target.open("x", encoding="utf-8") as output:
    json.dump(mapping, output, ensure_ascii=False, indent=2)
