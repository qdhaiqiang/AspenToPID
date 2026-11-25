"""P0 受控 DXF 交换：文件本身不是可靠的工程拓扑，不支持 DWG。"""
import base64
import copy
import hashlib
from io import StringIO
import json
import math
from pathlib import Path
import subprocess
import sys

import ezdxf
from ezdxf.lldxf.tagwriter import TagCollector

APP = 'ASPEN_PID_P0'
ROOT = Path(__file__).resolve().parent.parent
MAX_BYTES = 2 * 1024 * 1024
TOL = 1e-6
GEOMETRY_FIDELITY = {
    'web_route': 'not-guaranteed',
    'saved_vertices': 'used-as-control-points',
    'message': 'DXF 路线和标注可能不同于网页；手工折点之间可能为斜线，须逐条核对。',
}
ENGINEERING_SYMBOLS = json.loads((ROOT / 'src/cljs/aspen_to_pid/frontend/pfd-symbols.js').read_text().removeprefix('module.exports = ').strip().removesuffix(';'))


def layout(snapshot):
    result = subprocess.run(['node', str(ROOT / 'scripts/dxf_layout.cjs')],
                            input=json.dumps(snapshot, ensure_ascii=False), text=True,
                            capture_output=True, timeout=20, check=True, cwd=ROOT)
    return json.loads(result.stdout)


def point(value):
    return (float(value['x']), -float(value['y']))


def label_anchor(points, distance, offset):
    """Project a saved label position onto the exported CAD polyline (not the X6 route)."""
    segments = [(a, b, math.hypot(b[0] - a[0], b[1] - a[1])) for a, b in zip(points, points[1:])]
    segments = [segment for segment in segments if segment[2] > 1e-9]
    if not segments:
        return points[0]
    target = sum(length for _, _, length in segments) * distance
    for a, b, length in segments:
        if target <= length:
            x = a[0] + (b[0] - a[0]) * target / length
            y = a[1] + (b[1] - a[1]) * target / length
            return (x - (b[1] - a[1]) * offset / length, y + (b[0] - a[0]) * offset / length)
        target -= length
    return segments[-1][1]


def require_supported_topology(snapshot):
    """Reject branch or unknown models until CAD identity mapping and round-trip exist."""
    pid = snapshot.get('pid') if isinstance(snapshot, dict) else None
    if isinstance(pid, dict) and any(item.get('pfd_anchor') and item.get('status') != 'rejected'
                                     for item in pid.get('items', []) if isinstance(item, dict)):
        raise ValueError('DXF 暂不支持包含管线绑定阀门、仪表及控制关系的图纸，无法导出不完整图纸')
    case = snapshot.get('case') if isinstance(snapshot, dict) else None
    if not isinstance(case, dict) or case.get('schema_version') not in ('0.1.0', '0.2.0') or 'junctions' in case:
        raise ValueError('DXF 暂不支持支路连接点或未知工艺模型版本')
    streams = case.get('streams')
    if not isinstance(streams, list) or not streams:
        raise ValueError('DXF 工艺物流列表无效')
    for stream in streams:
        if not isinstance(stream, dict) or 'from' not in stream or 'to' not in stream:
            raise ValueError('DXF 工艺物流端点无效')
        for side in ('from', 'to'):
            endpoint = stream.get(side)
            if endpoint is not None and (not isinstance(endpoint, dict) or set(endpoint) != {'unit_id', 'port_id'}):
                raise ValueError('DXF 暂不支持支路连接点或未知物流端点')


def build(snapshot, drawing_id, version):
    require_supported_topology(snapshot)
    if any(s['shape'] in ('path', 'customer-vector') for s in snapshot['symbols'] if s['id'] in snapshot['mapping'].values()):
        raise ValueError('自定义路径或客户矢量图例尚不能可靠导出 DXF')
    graph = layout(snapshot)
    doc = ezdxf.new('R2010', setup=True)
    doc.appids.new(APP)
    for name, color in [('PFD-EQUIPMENT', 3), ('PFD-BOUNDARY', 8), ('PFD-PIPING', 7), ('PFD-LABEL', 7), ('PFD-META', 8)]:
        doc.layers.new(name, dxfattribs={'color': color})
    for name, ellipse in [('P0_UNIT_RECT', False), ('P0_UNIT_ELLIPSE', True), ('P0_BOUNDARY', False)]:
        block = doc.blocks.new(name)
        width, height = (124, 52) if name == 'P0_BOUNDARY' else (144, 74)
        if ellipse:
            block.add_ellipse((width / 2, -height / 2), major_axis=(width / 2, 0), ratio=height / width)
        else:
            block.add_lwpolyline([(0, 0), (width, 0), (width, -height), (0, -height)], close=True)
        block.add_attdef('OID', insert=(3, -10), height=5, dxfattribs={'invisible': 1})
        block.add_attdef('NAME', insert=(5, -height / 2), height=8)
    # 每个设备的参考图块包含该设备实际端口数量对应的引线。
    units = {unit['id']: unit for unit in snapshot['case']['units']}
    for index, node in enumerate(graph['nodes']):
        shape = node['data'].get('engineeringShape')
        if not shape:
            continue
        node['dxf_block'] = f'PFD_UNIT_{index}'
        symbol, unit = node['data'].get('engineeringGeometry') or ENGINEERING_SYMBOLS[shape], units[node['data']['entityId']]
        block = doc.blocks.new(node['dxf_block'])
        for path in symbol['paths']:
            block.add_lwpolyline([(x, -y) for x, y in path])
        for port in node['data']['portPositions']:
            block.add_lwpolyline([(x, -y) for x, y in port['lead']])
        block.add_attdef('OID', insert=(3, -10), height=5, dxfattribs={'invisible': 1})
        block.add_attdef('TAG', insert=(82 if any(p['side'] == 'top' for p in node['data']['portPositions']) else 34, -14), height=9)
        block.add_attdef('NAME', insert=(82 if any(p['side'] == 'bottom' for p in node['data']['portPositions']) else 20, -(node['height'] - 12)), height=8)
    model = doc.modelspace()
    meta = model.add_point((0, 0), dxfattribs={'layer': 'PFD-META'})
    meta.set_xdata(APP, [(1000, 'META'), (1000, drawing_id), (1000, str(version))])
    nodes = {node['id']: node for node in graph['nodes']}
    units = {unit['id']: unit for unit in snapshot['case']['units']}
    for n in graph['nodes']:
        boundary = n['data']['entityKind'] == 'boundary'
        name = 'P0_BOUNDARY' if boundary else n.get('dxf_block', 'P0_UNIT_ELLIPSE' if n['shape'] == 'ellipse' else 'P0_UNIT_RECT')
        layer = 'PFD-BOUNDARY' if boundary else 'PFD-EQUIPMENT'
        ins = model.add_blockref(name, point(n), dxfattribs={'layer': layer})
        ins.add_auto_attribs({'OID': n['id'], 'NAME': n['label'] if boundary else n['data']['name'], 'TAG': units.get(n['data']['entityId'], {}).get('tag') or '位号待定'})
    def endpoint(stream, side):
        ref = stream[side]
        if ref is None:
            n = nodes['boundary:' + ('in' if side == 'from' else 'out') + ':' + stream['id']]
            return (n['x'] + (n['width'] if side == 'from' else 0), -(n['y'] + n['height']/2))
        n = nodes['unit:' + ref['unit_id']]
        if n['data'].get('portPositions'):
            pid = 'port:' + ref['unit_id'] + ':' + ref['port_id']
            pos = next(p for p in n['data']['portPositions'] if p['id'] == pid)
            return (n['x'] + pos['x'], -(n['y'] + pos['y']))
        ports = [p for p in units[ref['unit_id']]['ports'] if p['direction'] == ('out' if side == 'from' else 'in')]
        index = next(i for i, p in enumerate(ports) if p['id'] == ref['port_id'])
        return (n['x'] + (n['width'] if side == 'from' else 0), -(n['y'] + n['height'] * (index + 1) / (len(ports) + 1)))
    for stream in snapshot['case']['streams']:
        a, b = endpoint(stream, 'from'), endpoint(stream, 'to')
        bends = snapshot['routes'].get('stream:' + stream['id'])
        middle = [point(p) for p in bends] if bends is not None else [((a[0]+b[0])/2, a[1]), ((a[0]+b[0])/2, b[1])]
        line = model.add_lwpolyline([a, *middle, b], dxfattribs={'layer': 'PFD-PIPING'})
        line.set_xdata(APP, [(1000, 'STREAM'), (1000, stream['id'])])
        label_position = snapshot.get('label_offsets', {}).get('stream:' + stream['id'])
        loc = label_anchor([a, *middle, b], label_position['distance'], label_position['offset']) if label_position else (middle[0] if middle else a)
        text = model.add_text(stream['name'], dxfattribs={'layer': 'PFD-LABEL', 'height': 8, 'insert': loc})
        text.set_xdata(APP, [(1000, 'LABEL'), (1000, stream['id'])])
        if any(n['data'].get('engineeringShape') for n in graph['nodes']):
            temperature = '待定' if stream.get('temperature_k') is None else str(stream['temperature_k']) + ' K'
            pressure = '待定' if stream.get('pressure_pa_abs') is None else str(stream['pressure_pa_abs']) + ' Pa'
            flow = stream.get('mass_flow_kg_h')
            flow_label = '待定' if flow is None else f'{flow} kg/h'
            note = f"{stream.get('tag') or '位号待定'}  T: {temperature}  P: {pressure}  F: {flow_label}"
            ann = model.add_text(note, dxfattribs={'layer': 'PFD-LABEL', 'height': 6, 'insert': (loc[0], loc[1] - 9)})
            ann.set_xdata(APP, [(1000, 'ANN'), (1000, stream['id'])])
    # The model version alone is insufficient: changed exporter/layout code can
    # generate a different baseline for the same immutable drawing version.
    meta.set_xdata(APP, [(1000, 'META'), (1000, drawing_id), (1000, str(version)),
                         (1000, 'baseline-sha256:' + baseline_fingerprint(doc))])
    return doc


def xdata(e):
    try:
        return [str(v) for code, v in e.get_xdata(APP) if code == 1000]
    except ezdxf.DXFValueError:
        return []


def block_signature(doc, name):
    if name not in doc.blocks:
        return None
    result = []
    for entity in doc.blocks[name]:
        collector = TagCollector(dxfversion=doc.dxfversion)
        entity.export_dxf(collector)
        result.append([(tag.code, str(tag.value)) for tag in collector.tags if tag.code not in (5, 330, 360)])
    return result


def close(a, b):
    return len(a) == len(b) and all(abs(float(x)-float(y)) <= TOL for x, y in zip(a, b))


def graphics(entity):
    """不能把颜色、线型等外观更改误认为单纯的折点编辑。"""
    return {key: entity.dxf.get(key, default) for key, default in
            [('color', 256), ('linetype', 'BYLAYER'), ('lineweight', -1),
             ('ltscale', 1.0), ('invisible', 0), ('true_color', None), ('transparency', None)]}


def collect(doc):
    entities, problems = {}, []
    for e in doc.modelspace():
        typ, layer = e.dxftype(), e.dxf.layer
        if typ == 'INSERT':
            key = ('node', e.get_attrib_text('OID', default=''))
            val = {'layer': layer, 'block': e.dxf.name, 'name': e.get_attrib_text('NAME', default=''),
                   'point': list(e.dxf.insert), 'rotation': e.dxf.rotation,
                   'scale': [e.dxf.xscale, e.dxf.yscale, e.dxf.zscale],
                   'extrusion': list(e.dxf.extrusion), 'attribs': sorted([{'tag': a.dxf.tag, 'text': a.dxf.text,
                       'point': list(a.dxf.insert), 'height': a.dxf.height, 'rotation': a.dxf.rotation,
                       'flags': a.dxf.flags, 'layer': a.dxf.layer} for a in e.attribs], key=lambda a: a['tag'])}
        elif typ == 'LWPOLYLINE' and xdata(e)[:1] == ['STREAM'] and len(xdata(e)) == 2:
            key = ('line', xdata(e)[1])
            val = {'layer': layer, 'points': [list(p) for p in e.get_points('xy')],
                   'closed': e.closed, 'elevation': e.dxf.elevation, 'extrusion': list(e.dxf.extrusion),
                   'widths': [list(p[2:]) for p in e.get_points('xyseb')], 'constant_width': e.dxf.const_width}
        elif typ == 'TEXT' and xdata(e)[:1] == ['LABEL'] and len(xdata(e)) == 2:
            key = ('label', xdata(e)[1])
            val = {'layer': layer, 'text': e.dxf.text, 'point': list(e.dxf.insert)[:2], 'height': e.dxf.height,
                   'rotation': e.dxf.rotation}
        elif typ == 'TEXT' and xdata(e)[:1] == ['ANN'] and len(xdata(e)) == 2:
            key = ('annotation', xdata(e)[1])
            val = {'layer': layer, 'text': e.dxf.text, 'point': list(e.dxf.insert)[:2], 'height': e.dxf.height,
                   'rotation': e.dxf.rotation}
        elif typ == 'POINT' and xdata(e)[:1] == ['META']:
            key = ('meta', 'meta')
            val = {'layer': layer, 'data': xdata(e), 'point': list(e.dxf.location)}
        else:
            problems.append({'type': 'unsupported-entity', 'detail': typ + ' / ' + layer})
            continue
        val['graphics'] = graphics(e)
        if not key[1] or key in entities:
            problems.append({'type': 'duplicate-or-missing-id', 'detail': '/'.join(key)})
        else:
            entities[key] = val
    return entities, problems


def baseline_fingerprint(doc):
    """Fingerprint generated controlled geometry and block definitions, excluding metadata."""
    entities, problems = collect(doc)
    if problems:
        raise ValueError('无法建立完整 DXF 基线')
    controlled = [(kind, oid, value) for (kind, oid), value in sorted(entities.items()) if kind != 'meta']
    names = sorted(b.name for b in doc.blocks if b.name in ('P0_UNIT_RECT', 'P0_UNIT_ELLIPSE', 'P0_BOUNDARY')
                   or b.name.startswith('PFD_UNIT_'))
    blocks = [(name, block_signature(doc, name)) for name in names]
    encoded = json.dumps({'entities': controlled, 'blocks': blocks}, ensure_ascii=False,
                         sort_keys=True, separators=(',', ':'), allow_nan=False).encode('utf-8')
    return hashlib.sha256(encoded).hexdigest()


def valid_point(values):
    return len(values) >= 2 and all(math.isfinite(x) and abs(x) <= 1e6 for x in values)


def translated_node(before, after):
    """识别二维平移及随块平移的属性，名称单独作为语义变化。"""
    a, b = before['point'], after['point']
    if not valid_point(a) or not valid_point(b) or len(a) != 3 or len(b) != 3 or not close(a[2:], b[2:]):
        return None
    delta = [b[0] - a[0], b[1] - a[1]]
    for k in ('layer', 'block', 'rotation', 'scale', 'extrusion', 'graphics'):
        if before[k] != after[k]:
            return None
    if len(before['attribs']) != len(after['attribs']):
        return None
    for old_attr, new_attr in zip(before['attribs'], after['attribs']):
        if any(old_attr[k] != new_attr[k] for k in ('tag', 'height', 'rotation', 'flags', 'layer')):
            return None
        if old_attr['tag'] != 'NAME' and old_attr['text'] != new_attr['text']:
            return None
        old_p, new_p = old_attr['point'], new_attr['point']
        if not valid_point(old_p) or not valid_point(new_p) or len(old_p) != 3 or len(new_p) != 3:
            return None
        if not close([old_p[0] + delta[0], old_p[1] + delta[1], old_p[2]], new_p):
            return None
    return delta


def line_structure_ok(before, after):
    return ({k: v for k, v in before.items() if k not in ('points', 'widths')} ==
            {k: v for k, v in after.items() if k not in ('points', 'widths')}
            and not after['closed'] and 2 <= len(after['points']) <= 202
            and all(valid_point(p) and len(p) == 2 for p in after['points'])
            and all(close(w, [0, 0, 0]) for w in after['widths']))


def node_for(stream, side):
    ref = stream[side]
    return ('unit:' + ref['unit_id']) if ref else ('boundary:' + ('in' if side == 'from' else 'out') + ':' + stream['id'])


def candidate_port(snapshot, baseline_nodes, nodes, stream_id, side, position):
    """仅当线端精确命中唯一、未被其他物流占用的受控端口时提出重连候选。"""
    direction = 'out' if side == 'from' else 'in'
    occupied = {(s[side]['unit_id'], s[side]['port_id']) for s in snapshot['case']['streams']
                if s['id'] != stream_id and s[side]}
    candidates = []
    graph_nodes = {n['id']: n for n in layout(snapshot)['nodes']}
    for unit in snapshot['case']['units']:
        node = nodes.get(('node', 'unit:' + unit['id']))
        baseline_node = baseline_nodes.get(('node', 'unit:' + unit['id']))
        if not node or not baseline_node or translated_node(baseline_node, node) is None:
            continue
        ports = [p for p in unit['ports'] if p['direction'] == direction]
        graph_node = graph_nodes['unit:' + unit['id']]
        for index, port in enumerate(ports):
            if graph_node['data'].get('portPositions'):
                pid = 'port:' + unit['id'] + ':' + port['id']
                pos = next(p for p in graph_node['data']['portPositions'] if p['id'] == pid)
                coord = [node['point'][0] + pos['x'], node['point'][1] - pos['y']]
            else:
                coord = [node['point'][0] + (144 if direction == 'out' else 0),
                         node['point'][1] - 74 * (index + 1) / (len(ports) + 1)]
            if close(coord, position) and (unit['id'], port['id']) not in occupied:
                candidates.append({'unit_id': unit['id'], 'port_id': port['id']})
    return candidates[0] if len(candidates) == 1 else None


def entry(key, kind, classification, description, before=None, after=None, actions=None, dependencies=None):
    return {'key': key, 'type': kind, 'classification': classification, 'description': description,
            'before': before, 'after': after, 'actions': actions or [], 'dependencies': dependencies or []}


def inspect(snapshot, drawing_id, version, raw):
    require_supported_topology(snapshot)
    if len(raw) > MAX_BYTES:
        raise ValueError('DXF 文件超过 2 MB')
    try:
        doc = ezdxf.read(StringIO(raw.decode('utf-8-sig')))
    except Exception as exc:
        raise ValueError('无法解析 DXF；仅支持 UTF-8 文本 DXF') from exc
    baseline = build(snapshot, drawing_id, version)
    old, _ = collect(baseline)
    new, problems = collect(doc)
    items, moves = [], {}
    for index, problem in enumerate(problems):
        fatal = problem['type'] == 'duplicate-or-missing-id'
        items.append(entry('problem:' + str(index), problem['type'], 'blocked' if fatal else 'review',
                           '标识重复或缺失，不能确定对象身份' if fatal else '未识别的图元不会导入，保留服务器模型',
                           None, problem['detail'], [] if fatal else ['keep']))
    for name in [b.name for b in baseline.blocks if b.name in ('P0_UNIT_RECT', 'P0_UNIT_ELLIPSE', 'P0_BOUNDARY') or b.name.startswith('PFD_UNIT_')]:
        if block_signature(baseline, name) != block_signature(doc, name):
            items.append(entry('block:' + name, 'block-definition-changed', 'blocked', '图块定义改变，无法可靠解释对象', None, name))
    if old.get(('meta', 'meta')) != new.get(('meta', 'meta')):
        items.append(entry('meta', 'baseline-mismatch', 'blocked', '图纸基线标识或生成指纹不匹配；请从当前版本重新导出 DXF', old.get(('meta', 'meta')), new.get(('meta', 'meta'))))
    for key in sorted(k for k in old.keys() | new.keys() if k[0] != 'meta'):
        before, after = old.get(key), new.get(key)
        kind, oid = key
        if before is None or after is None:
            items.append(entry('object:' + kind + ':' + oid, 'missing-or-added', 'review',
                               'CAD 对象新增或缺失；保留服务器对象，不推断新增或删除', before, after, ['keep']))
            continue
        if kind == 'node':
            delta = translated_node(before, after)
            if delta is None:
                if before != after:
                    items.append(entry('node:' + oid + ':unsupported', 'node-unsupported', 'review',
                                       '设备属性、旋转、缩放或图块发生无法分离的更改；保留服务器对象', before, after, ['keep']))
                continue
            if not close(delta, [0, 0]):
                moves[oid] = delta
            if before['name'] != after['name']:
                if oid.startswith('unit:') and after['name'].strip() and len(after['name']) <= 200:
                    items.append(entry('node:' + oid + ':name', 'unit-name', 'review', '设备名称变化；接受会修改工艺模型',
                                       before['name'], after['name'], ['accept', 'keep']))
                else:
                    items.append(entry('node:' + oid + ':name', 'unsupported-name', 'review', '无法应用名称变化；保留服务器内容', before['name'], after['name'], ['keep']))
        elif kind == 'annotation' and before != after:
            items.append(entry('annotation:' + oid, 'annotation-unsupported', 'review',
                               '物流工况和位号标注不能从 CAD 回写；请在 Web 中修改', before, after, ['keep']))
        elif kind == 'label' and before != after:
            unchanged = {k: v for k, v in before.items() if k != 'text'} == {k: v for k, v in after.items() if k != 'text'}
            if unchanged and after['text'].strip() and len(after['text']) <= 200:
                items.append(entry('label:' + oid + ':name', 'stream-name', 'review', '物流名称变化；接受会修改工艺模型',
                                   before['text'], after['text'], ['accept', 'keep']))
            else:
                items.append(entry('label:' + oid + ':unsupported', 'label-unsupported', 'review', '物流文字的其他更改不能同步；保留服务器内容', before, after, ['keep']))
    stream_map = {stream['id']: stream for stream in snapshot['case']['streams']}
    bad_nodes = set()
    for stream_id, stream in stream_map.items():
        before, after = old.get(('line', stream_id)), new.get(('line', stream_id))
        nodes = [node_for(stream, 'from'), node_for(stream, 'to')]
        affected = [node for node in nodes if node in moves]
        if not before or not after or not line_structure_ok(before, after):
            bad_nodes.update(affected)
            if before and after and before != after:
                items.append(entry('line:' + stream_id + ':unsupported', 'line-unsupported', 'review', '物流线型或几何无法可靠同步；保留服务器连接', before, after, ['keep']))
            continue
        bp, ap = before['points'], after['points']
        expected = [[bp[index][0] + moves.get(node, [0, 0])[0], bp[index][1] + moves.get(node, [0, 0])[1]]
                    for index, node in [(0, nodes[0]), (-1, nodes[1])]]
        endpoints_ok = close(expected[0], ap[0]) and close(expected[1], ap[-1])
        if not endpoints_ok:
            bad_nodes.update(affected)
            proposal = {'from': stream['from'], 'to': stream['to']}
            possible = True
            changed = False
            new_nodes = set(affected)
            for side, index, expected_point in [('from', 0, expected[0]), ('to', -1, expected[1])]:
                if close(ap[index], expected_point):
                    continue
                # 原线端没有移动时可能只是设备脱开，不推断重连。
                target = None if close(ap[index], bp[index]) else candidate_port(snapshot, old, new, stream_id, side, ap[index])
                if target is None or target == stream[side]:
                    possible = False
                else:
                    changed = True
                    proposal[side] = target
                    target_node = 'unit:' + target['unit_id']
                    if target_node in moves:
                        new_nodes.add(target_node)
            if possible and changed:
                conn_key = 'line:' + stream_id + ':connection'
                deps = ['node:' + node + ':position' for node in sorted(new_nodes)]
                items.append(entry(conn_key, 'connection-change', 'review',
                                   '线端命中唯一空闲端口；采纳将修改物流连接，需工程师核实',
                                   {'from': stream['from'], 'to': stream['to']}, proposal, ['accept', 'keep'], deps))
                if bp[1:-1] != ap[1:-1]:
                    items.append({**entry('line:' + stream_id + ':bends', 'line-bends', 'review', '物流中间折点变化；网页将重新走线，显示形状可能与 CAD 不同，须逐项核对',
                                         bp[1:-1], ap[1:-1], ['accept', 'keep'], [conn_key] + deps),
                                  'line_geometry': {'baseline': bp, 'cad': ap}})
            else:
                items.append(entry('line:' + stream_id + ':endpoint', 'line-endpoint', 'review',
                                   'CAD 线端未能唯一匹配空闲端口；仅能保留服务器连接', bp, ap, ['keep']))
        elif bp[1:-1] != ap[1:-1]:
            deps = ['node:' + node + ':position' for node in sorted(set(affected))]
            items.append({**entry('line:' + stream_id + ':bends', 'line-bends', 'review', '物流中间折点变化；网页将重新走线，显示形状可能与 CAD 不同，须逐项核对',
                                  bp[1:-1], ap[1:-1], ['accept', 'keep'], deps),
                          'line_geometry': {'baseline': bp, 'cad': ap}})
    for oid, delta in sorted(moves.items()):
        before, after = old[('node', oid)], new[('node', oid)]
        uncertain = oid in bad_nodes
        message = ('设备/边界移动且关联线端不一致；单独采纳位置保留服务器连接，重连须另行确认'
                   if uncertain else '设备/边界平移，关联物流线端随之移动且连接身份不变')
        items.append(entry('node:' + oid + ':position', 'node-position', 'review' if uncertain else 'auto', message,
                           before['point'][:2], after['point'][:2], ['accept', 'keep']))
    blocked = any(i['classification'] == 'blocked' for i in items)
    return {'drawing_id': drawing_id, 'base_version': version, 'file_sha256': hashlib.sha256(raw).hexdigest(),
            'items': items, 'blocked': blocked,
            'geometry_fidelity': GEOMETRY_FIDELITY,
            'limitations': ['仅提出唯一空闲端口重连候选；单独确认位置不修改服务器拓扑', '未验证真实 AutoCAD、DWG、工程拓扑或规范']}


def record_imported_change(target, field, value, digest):
    """Preserve first known value and record the reviewed DXF as the current source."""
    if target.get(field) == value:
        return
    previous = target.get('field_provenance', {}).get(field, {})
    original = previous.get('original_json', json.dumps(target.get(field), ensure_ascii=False, separators=(',', ':')))
    origin = previous.get('original_origin', previous.get('origin', 'unknown'))
    entry = {'origin': 'imported', 'source_reference': 'DXF sha256:' + digest,
             'original_json': original, 'original_origin': origin}
    original_reference = previous.get('original_source_reference', previous.get('source_reference'))
    if original_reference:
        entry['original_source_reference'] = original_reference
    target.setdefault('field_provenance', {})[field] = entry
    target[field] = value


def apply_decisions(snapshot, report, decisions, reviewer, reported_hash):
    """仅使用服务端重新计算的候选和客户端逐项决定生成新快照。"""
    require_supported_topology(snapshot)
    if report['file_sha256'] != reported_hash:
        raise ValueError('DXF 文件与已审核报告不一致，请重新比较')
    if report['blocked']:
        raise ValueError('存在阻断项，请先修复 DXF 后重新比较')
    items = report['items']
    if not items or not isinstance(decisions, dict) or set(decisions) != {item['key'] for item in items}:
        raise ValueError('请对每项差异作出处理决定')
    if not isinstance(reviewer, str) or len(reviewer) > 100:
        raise ValueError('审核人名称无效')
    for item in items:
        decision = decisions[item['key']]
        if decision not in item['actions']:
            raise ValueError('差异处理决定无效')
        if decision == 'accept' and item['classification'] == 'review' and not reviewer.strip():
            raise ValueError('接受待审核变更时请填写审核人')
        if decision == 'accept' and any(decisions.get(dep) != 'accept' for dep in item['dependencies']):
            raise ValueError('采纳此项前须同时采纳关联的连接或设备位置变化')
    result = copy.deepcopy(snapshot)
    semantic_changed = False
    for item in items:
        if decisions[item['key']] != 'accept':
            continue
        kind, key = item['type'], item['key']
        if kind == 'node-position':
            oid = key[len('node:'):-len(':position')]
            x, y = item['after']
            result['positions'][oid] = {'x': x, 'y': -y}
        elif kind == 'line-bends':
            oid = key[len('line:'):-len(':bends')]
            result['routes']['stream:' + oid] = [{'x': x, 'y': -y} for x, y in item['after']]
        elif kind == 'connection-change':
            semantic_changed = True
            oid = key[len('line:'):-len(':connection')]
            target = next((obj for obj in result['case']['streams'] if obj['id'] == oid), None)
            if target is None:
                raise ValueError('无法找到待更新的物流')
            record_imported_change(target, 'from', item['after']['from'], report['file_sha256'])
            record_imported_change(target, 'to', item['after']['to'], report['file_sha256'])
        elif kind in ('unit-name', 'stream-name'):
            semantic_changed = True
            oid = key[len('node:unit:'):-len(':name')] if kind == 'unit-name' else key[len('label:'):-len(':name')]
            objects = result['case']['units' if kind == 'unit-name' else 'streams']
            target = next((obj for obj in objects if obj['id'] == oid), None)
            if target is None:
                raise ValueError('无法找到待更新的工艺对象')
            record_imported_change(target, 'name', item['after'], report['file_sha256'])
        else:
            raise ValueError('不支持接受该差异')
    if semantic_changed:
        result['case']['schema_version'] = '0.2.0'
        result['case']['provenance']['review_status'] = 'unreviewed'
        for candidate in (result.get('pid') or {}).get('items', []):
            if candidate.get('status') in ('confirmed', 'rejected'):
                candidate['status'] = 'needs-review'
                candidate['reviewer'] = None
    book = result.get('drawing_book')
    if isinstance(book, dict):
        active = next((s for s in book.get('sheets', []) if s.get('id') == book.get('active_id')), None)
        if active is None:
            raise ValueError('图册的活动图页不存在')
        # Keep this list aligned with the drawing-book snapshot contract. In particular,
        # a CAD edit must not erase the source record, custom types, or review annotations.
        defaults = {'input_source': None, 'equipment_types': [], 'pid': None,
                    'label_offsets': {}, 'annotations': [], 'edit_journal': []}
        keys = ('case', 'input_source', 'positions', 'routes', 'symbols', 'mapping',
                'equipment_types', 'pid', 'label_offsets', 'annotations', 'edit_journal')
        active['snapshot'] = {key: copy.deepcopy(result.get(key, defaults.get(key))) for key in keys}
    audit = {'file_sha256': report['file_sha256'], 'base_version': report['base_version'],
             'reviewer': reviewer.strip() or None, 'reviewer_authenticated': False,
             'items': [{**item, 'decision': decisions[item['key']]} for item in items]}
    return {'snapshot': result, 'audit': audit}


def main():
    req = json.load(sys.stdin)
    snapshot, drawing_id, version = req['snapshot'], req['drawing_id'], req['version']
    if req['operation'] == 'export':
        out = StringIO()
        build(snapshot, drawing_id, version).write(out)
        raw = out.getvalue().encode('utf-8')
        if len(raw) > MAX_BYTES:
            raise ValueError('导出文件超过 2 MB')
        result = {'base64': base64.b64encode(raw).decode('ascii'), 'drawing_id': drawing_id, 'version': version,
                  'geometry_fidelity': GEOMETRY_FIDELITY}
    elif req['operation'] in ('inspect', 'apply'):
        try:
            raw = base64.b64decode(req['base64'], validate=True)
        except Exception as exc:
            raise ValueError('DXF 数据编码无效') from exc
        report = inspect(snapshot, drawing_id, version, raw)
        result = (report if req['operation'] == 'inspect' else
                  apply_decisions(snapshot, report, req.get('decisions'), req.get('reviewer', ''), req.get('file_sha256')))
    else:
        raise ValueError('不支持的操作')
    json.dump(result, sys.stdout, ensure_ascii=False, allow_nan=False)


if __name__ == '__main__':
    try:
        main()
    except (ValueError, KeyError) as exc:
        json.dump({'error': str(exc)}, sys.stdout, ensure_ascii=False)
        sys.exit(2)
    except Exception:
        json.dump({'error': 'DXF 处理失败，请检查服务端依赖和文件格式'}, sys.stdout, ensure_ascii=False)
        sys.exit(2)
