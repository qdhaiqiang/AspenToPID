"""准备 AutoCAD 无插件往返人工试验包；不启动、模拟或声称运行 AutoCAD。"""
from datetime import datetime, timezone
from hashlib import sha256
from pathlib import Path
import json
import shutil

from cad_roundtrip import create_baseline


def main():
    """创建独立目录和每项试验的 DXF 副本，保留不可变基线。"""
    root = Path("artifacts/autocad-tests") / datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%S%fZ")
    root.mkdir(parents=True, exist_ok=False)
    baseline = root / "baseline.dxf"
    create_baseline(baseline)
    tests = [
        ("01-open-save", "原样打开并保存"),
        ("02-move", "移动 T-101，不主动修改其他对象"),
        ("03-tag", "修改 T-101 图块 TAG 属性为 T-102"),
        ("04-copy", "复制 T-101，观察重复 OID"),
        ("05-explode", "分解 T-101 图块"),
        ("06-line-edit", "修改受控管线折点或断开连接"),
        ("07-dwg-roundtrip", "另存 DWG，关闭重开，再另存 DXF")
    ]
    for name, _ in tests:
        shutil.copyfile(baseline, root / f"{name}.dxf")
    manifest = {
        "status": "NOT_RUN", "generated_utc": datetime.now(timezone.utc).isoformat(),
        "baseline_sha256": sha256(baseline.read_bytes()).hexdigest(),
        "autocad_version": None, "operating_system": None, "dwg_format_version": None,
        "tests": [{"id": name, "instructions": text, "input": f"{name}.dxf", "status": "NOT_RUN"} for name, text in tests]
    }
    (root / "manifest.json").write_text(json.dumps(manifest, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"已准备 {len(tests)} 项 AutoCAD 待执行试验：{root}")
    print("所有状态均为 NOT_RUN；DWG 生成和真实 AutoCAD 测试均未执行。")


if __name__ == "__main__":
    main()
