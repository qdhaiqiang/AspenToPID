"""验证 DXF 审查脚本的已支持范围；不代表 AutoCAD 验收。"""
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "scripts"))
import cad_roundtrip as cad
import ezdxf


class CadComparisonTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.base = Path(self.temp.name) / "baseline.dxf"
        self.edited = Path(self.temp.name) / "edited.dxf"
        cad.create_baseline(self.base)

    def tearDown(self):
        self.temp.cleanup()

    def test_line_geometry_changes_remain_reviewable(self):
        doc = ezdxf.readfile(self.base)
        line = list(doc.modelspace().query('LWPOLYLINE[layer=="PFD-PIPING"]'))[0]
        line.set_points([(40, 37.5), (55, 45), (90, 37.5)])
        doc.saveas(self.edited)
        result = cad.inspect_pair(self.base, self.edited)
        self.assertEqual(result["status"], "needs-review")
        self.assertEqual(result["line_changes"][0]["id"], "line-01")

    def test_non_dxf_is_rejected(self):
        with self.assertRaisesRegex(ValueError, "只读取 DXF"):
            cad.read_snapshot(Path(self.temp.name) / "example.dwg")


if __name__ == "__main__":
    unittest.main()
