"""使用 ezdxf 进行受控 DXF 模型往返实验；不代表 AutoCAD 或 DWG 验收。"""
from collections import Counter
from pathlib import Path
import argparse
import json

import ezdxf

ROOT = Path("artifacts/cad-poc")
APPID = "ASPEN_PID_P0"


def create_baseline(path):
    """创建含稳定属性和连接关系的最小流程图。"""
    doc = ezdxf.new("R2010", setup=True)
    doc.appids.new(APPID)
    doc.layers.new("PFD-EQUIPMENT", dxfattribs={"color": 3})
    doc.layers.new("PFD-PIPING", dxfattribs={"color": 7})
    block = doc.blocks.new("P0_EQUIPMENT")
    block.add_lwpolyline([(0, 0), (30, 0), (30, 15), (0, 15)], close=True)
    block.add_attdef("OID", insert=(1, 2), height=2)
    block.add_attdef("TAG", insert=(1, 8), height=2)
    model = doc.modelspace()
    for oid, tag, xy in [("equipment-column-01", "T-101", (10, 30)),
                         ("equipment-pump-01", "P-101", (90, 30)),
                         ("equipment-exchanger-01", "E-101", (170, 30))]:
        insert = model.add_blockref("P0_EQUIPMENT", xy, dxfattribs={"layer": "PFD-EQUIPMENT"})
        insert.add_auto_attribs({"OID": oid, "TAG": tag})
    line = model.add_lwpolyline([(40, 37.5), (90, 37.5)], dxfattribs={"layer": "PFD-PIPING"})
    line.set_xdata(APPID, [(1000, "line-01"), (1000, "equipment-column-01"), (1000, "equipment-pump-01")])
    doc.saveas(path)


def read_snapshot(path):
    """读取受控块；缺失或重复标识、非受控图元不能静默同步。"""
    if Path(path).suffix.lower() != ".dxf":
        raise ValueError("此工具只读取 DXF；请保留原 DWG 并在 AutoCAD 中另存为 DXF 后对比。")
    doc = ezdxf.readfile(path)
    objects, problems = [], []
    for entity in doc.modelspace().query('INSERT[layer=="PFD-EQUIPMENT"]'):
        oid = entity.get_attrib_text("OID", default="")
        tag = entity.get_attrib_text("TAG", default="")
        if entity.dxf.name != "P0_EQUIPMENT" or not oid:
            problems.append("unsupported or missing object ID")
        objects.append({"id": oid, "tag": tag, "x": entity.dxf.insert.x, "y": entity.dxf.insert.y,
                        "rotation": entity.dxf.rotation, "xscale": entity.dxf.xscale, "yscale": entity.dxf.yscale})
    for entity in doc.modelspace().query('*'):
        if entity.dxf.layer == "PFD-EQUIPMENT" and entity.dxftype() != "INSERT":
            problems.append("unsupported exploded or manually drawn equipment geometry")
    for oid, count in Counter(x["id"] for x in objects).items():
        if oid and count > 1:
            problems.append(f"duplicate object ID: {oid}")
    lines = []
    for entity in doc.modelspace():
        if entity.dxf.layer == "PFD-PIPING" and entity.dxftype() != "LWPOLYLINE":
            problems.append(f"unsupported pipe entity: {entity.dxftype()}")
    for entity in doc.modelspace().query('LWPOLYLINE[layer=="PFD-PIPING"]'):
        try:
            data = [value for code, value in entity.get_xdata(APPID) if code == 1000]
        except ezdxf.DXFValueError:
            data = []
        if len(data) != 3:
            problems.append("unsupported pipe metadata")
            continue
        lines.append({"id": data[0], "from": data[1], "to": data[2],
                      "points": [[float(x), float(y)] for x, y in entity.get_points("xy")]})
    for oid, count in Counter(x["id"] for x in lines).items():
        if count > 1:
            problems.append(f"duplicate line ID: {oid}")
    return {"objects": objects, "lines": lines, "problems": problems}


def main():
    """生成基线、模拟外部编辑并回读；执行可识别与重复标识负例。"""
    ROOT.mkdir(parents=True, exist_ok=True)
    baseline = ROOT / "baseline.dxf"
    edited = ROOT / "simulated-edit.dxf"
    duplicate = ROOT / "duplicate-id.dxf"
    exploded = ROOT / "exploded-block.dxf"
    create_baseline(baseline)
    before = read_snapshot(baseline)
    doc = ezdxf.readfile(baseline)
    first = list(doc.modelspace().query('INSERT[layer=="PFD-EQUIPMENT"]'))[0]
    first.dxf.insert = (20, 40, 0)
    first.get_attrib("TAG").dxf.text = "T-102"
    doc.saveas(edited)
    after = read_snapshot(edited)
    assert not before["problems"] and not after["problems"]
    assert after["objects"][0]["id"] == before["objects"][0]["id"]
    assert after["objects"][0]["tag"] == "T-102"
    assert after["objects"][0]["x"] == 20
    assert after["lines"] == before["lines"]
    doc = ezdxf.readfile(edited)
    duplicate_insert = doc.modelspace().add_blockref("P0_EQUIPMENT", (220, 30), dxfattribs={"layer": "PFD-EQUIPMENT"})
    duplicate_insert.add_auto_attribs({"OID": "equipment-column-01", "TAG": "T-103"})
    doc.saveas(duplicate)
    duplicate_result = read_snapshot(duplicate)
    assert any("duplicate object ID" in p for p in duplicate_result["problems"])
    doc = ezdxf.readfile(edited)
    first = list(doc.modelspace().query('INSERT[layer=="PFD-EQUIPMENT"]'))[0]
    first.explode()
    doc.saveas(exploded)
    exploded_result = inspect_pair(baseline, exploded)
    assert exploded_result["status"] == "needs-review"
    assert any(c["id"] == "equipment-column-01" and c["after"] is None for c in exploded_result["changes"])
    result = {"baseline": before, "edited": after, "duplicate_test": duplicate_result,
              "exploded_test": exploded_result,
              "limitations": ["本实验通过 ezdxf 模拟修改，未使用 AutoCAD", "未测试 DWG", "未验证连线重连及跨图操作"]}
    (ROOT / "result.json").write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding="utf-8")
    print("PASS: DXF 属性和位置回读；重复 ID 与基线对象缺失已检测。未验证 AutoCAD/DWG。")


def inspect_pair(baseline, edited):
    """输出候选差异；未校验拓扑，因此不自动应用工程修改。"""
    before, after = read_snapshot(baseline), read_snapshot(edited)
    if before["problems"] or after["problems"]:
        return {"status": "needs-review", "problems": before["problems"] + after["problems"], "changes": []}
    old = {item["id"]: item for item in before["objects"]}
    new = {item["id"]: item for item in after["objects"]}
    changes = [{"id": oid, "before": old.get(oid), "after": new.get(oid)}
               for oid in sorted(old.keys() | new.keys()) if old.get(oid) != new.get(oid)]
    old_lines = {item["id"]: item for item in before["lines"]}
    new_lines = {item["id"]: item for item in after["lines"]}
    line_changes = [{"id": oid, "before": old_lines.get(oid), "after": new_lines.get(oid)}
                    for oid in sorted(old_lines.keys() | new_lines.keys()) if old_lines.get(oid) != new_lines.get(oid)]
    return {"status": "needs-review", "changes": changes, "line_changes": line_changes,
            "limitations": ["仅比较受控对象和带标识的管线；并不证明几何连接正确", "管线拓扑、外部引用和三方合并尚未验证"]}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--compare", nargs=2, metavar=("BASELINE_DXF", "EDITED_DXF"))
    args = parser.parse_args()
    if args.compare:
        print(json.dumps(inspect_pair(*args.compare), ensure_ascii=False, indent=2))
    else:
        main()
