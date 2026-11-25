"""记录实际 CAD 文件和 DXF 差异；不打开 DWG 或自动判定测试通过。"""
import argparse
from datetime import datetime, timezone
from hashlib import sha256
import json
from pathlib import Path
import re

from cad_roundtrip import inspect_pair


def file_evidence(path):
    path = Path(path).resolve(strict=True)
    if not path.is_file() or path.stat().st_size > 50 * 1024 * 1024:
        raise ValueError('证据文件不存在或超过 50 MB')
    return {'path': str(path), 'bytes': path.stat().st_size, 'sha256': sha256(path.read_bytes()).hexdigest()}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--baseline', required=True)
    parser.add_argument('--edited-dxf', required=True)
    parser.add_argument('--dwg', required=True)
    parser.add_argument('--application', required=True, help='操作人员填写的程序及版本；非自动检测')
    parser.add_argument('--operator-notes', required=True, help='操作步骤和现象；不应包含密钥')
    parser.add_argument('--output', required=True, help='新的 JSON 报告，不覆盖已有文件')
    args = parser.parse_args()
    try:
        baseline, edited, dwg = map(file_evidence, (args.baseline, args.edited_dxf, args.dwg))
        if baseline['sha256'] == edited['sha256'] and baseline['path'] == edited['path']:
            raise ValueError('编辑后 DXF 须是单独文件')
        if not re.fullmatch(r'AC\d{4}', Path(dwg['path']).read_bytes()[:6].decode('ascii', errors='replace')):
            raise ValueError('DWG 文件头不是可识别的 ACxxxx；这项检查不证明文件有效')
        if not args.application.strip() or not args.operator_notes.strip():
            raise ValueError('必须记录操作程序版本和操作步骤')
        diff = inspect_pair(baseline['path'], edited['path'])
        report = {'status':'NEEDS_HUMAN_REVIEW', 'recorded_utc':datetime.now(timezone.utc).isoformat(),
                  'application_reported_by_operator':args.application, 'operator_notes':args.operator_notes,
                  'baseline_dxf':baseline, 'edited_dxf':edited, 'dwg':dwg, 'dxf_comparison':diff,
                  'limitations':'未解析或验证 DWG；应用和操作由操作人员自报；仅比较支持的 DXF 对象；须人工检查图形、拓扑、字体和完整证据。'}
        with open(args.output,'x',encoding='utf-8') as f:
            json.dump(report,f,ensure_ascii=False,indent=2)
            f.write('\n')
        print('证据已记录；状态为 NEEDS_HUMAN_REVIEW，并非 AutoCAD/DWG 验证通过。')
    except (ValueError, OSError) as exc:
        parser.exit(1, f'无法记录证据：{exc}\n')


if __name__ == '__main__':
    main()
