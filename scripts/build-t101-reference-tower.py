#!/usr/bin/env python3
"""Create an independent batch-reference book with a frozen tower candidate.

The source is an unverified DXF conversion of the customer's reference DWG.
Nothing here changes the continuous simulation model or existing saved books.
"""
import argparse
import hashlib
import json
import math
from pathlib import Path

import ezdxf


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def build(book_path, dxf_path):
    if sha(book_path) != 'bedaa4c0837d895731f6890f9180ce31d7f7287f50db7e3c6d8903131f50aa7e':
        raise ValueError('参考图册来源不匹配')
    if sha(dxf_path) != 'bd5c15d2ddef29c696264a10fea7423dc526dcee1dff26673f43528175bff8f4':
        raise ValueError('参考图块转换副本不匹配')
    book = json.loads(book_path.read_text(encoding='utf-8'))
    sheet = book['book']['sheets'][0]
    snapshot = sheet['snapshot']
    if (len(book['book']['sheets']) != 1 or sheet['kind'] != 'pfd'
            or snapshot['case']['provenance']['source_reference'] !=
            'sha256:70e660a6398b56d5f035f0ad50c4f993fc2c45bdd1e6ffb7031ef9b36a29d484'):
        raise ValueError('不是已核对的间歇参考图')
    doc = ezdxf.readfile(dxf_path)
    block = doc.blocks['PID_COLUMN_T101_REVG']
    if len(block) != 52:
        raise ValueError('塔图块实体数变化')

    # Fit the referenced geometry inside the existing 144 x 470 node.
    # Keep the original shell as one closed path for the port-intersection
    # algorithm. The long CAD centreline is omitted: it is a drafting aid,
    # and would otherwise be indistinguishable from a connected pipe.
    def point(x, y):
        return [round(72 + float(x) * 1.16, 3), round(35 + (345 - float(y)) * 1.16, 3)]

    shell = [point(-16.5, 345), point(16.5, 345), point(16.5, 105),
             point(44, 85), point(44, 44)]
    shell.extend(point(44 * math.cos(math.radians(angle)),
                       44 + 44 * math.sin(math.radians(angle)))
                 for angle in range(345, 179, -15))
    shell.extend([point(-44, 85), point(-16.5, 105), point(-16.5, 345)])
    ignored = {'C3', 'C4', 'C5', 'C6', 'C7', 'C8', 'C9', 'CA', 'CB'}
    paths = [shell]
    for entity in block:
        if entity.dxf.handle in ignored:
            continue
        if entity.dxftype() == 'LINE':
            paths.append([point(entity.dxf.start.x, entity.dxf.start.y),
                          point(entity.dxf.end.x, entity.dxf.end.y)])
        elif entity.dxftype() == 'LWPOLYLINE':
            points = [point(x, y) for x, y, *_ in entity.get_points()]
            if entity.closed:
                points.append(points[0])
            paths.append(points)
        else:
            raise ValueError('存在未处理图元')
    if len(paths) != 44 or any(not 0 <= x <= 144 or not 0 <= y <= 470 for path in paths for x, y in path):
        raise ValueError('塔图例范围或实体数不符合预期')

    symbol_id = snapshot['mapping']['distillation-column']
    matches = [symbol for symbol in snapshot['symbols'] if symbol['id'] == symbol_id]
    if len(matches) != 1 or matches[0]['shape'] != 'pfd-column-profile':
        raise ValueError('参考塔图例绑定不匹配')
    symbol = matches[0]
    symbol['name'] = '客户间歇参考塔（图形待核对）'
    symbol['source'] = '客户 T-101 间歇参考图转换副本 PID_COLUMN_T101_REVG；图形与端口待核对'
    symbol['catalog'] = {'asset_version': 't101-reference-tower-v1', 'drawing_scope': '仅客户间歇参考图',
                         'license': '客户提供；项目使用及分发范围待核对',
                         'cad_block': 'PID_COLUMN_T101_REVG；DWG 转换副本',
                         'ports': '图面引线由当前程序绘制，实际接管待核对', 'review_status': 'unreviewed'}
    symbol['geometry_snapshot'] = {
        'schema_version': 'pfd-symbol-v1', 'shape': 'pfd-column-profile',
        'definition': {'label': '客户间歇参考塔（待核对）', 'height': 470,
                       'left': 52.86, 'right': 91.14, 'portMinY': 35, 'portMaxY': 405,
                       'paths': paths}}
    # A measured auto-label placement sometimes put S-127 over C-101 when the
    # page was opened. Fix this one reference label above its own route.
    snapshot['label_offsets']['stream:S-127'] = {'distance': 0.5, 'offset': 130}
    sheet['description'] += ' 塔参考图形取自 T-101 图块转换副本，省略中心线，图形及接管待核对；S-127 名称位置单独固定。'
    return book


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('book', type=Path)
    parser.add_argument('dxf', type=Path)
    parser.add_argument('output', type=Path)
    args = parser.parse_args()
    result = build(args.book, args.dxf)
    with args.output.open('x', encoding='utf-8') as out:
        json.dump(result, out, ensure_ascii=False, indent=2)
        out.write('\n')
    print('已生成独立间歇参考图册；原图块转换和端口尚需核对。')


if __name__ == '__main__':
    main()
