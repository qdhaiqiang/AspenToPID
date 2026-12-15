"""Independently compare a converter's reopened DWG projection against its DXF.

ACadSharp's DXF writer omits XDATA on INSERTs, so the converter supplies the
XDATA it read back from the DWG. It is compared against the original before
being restored solely in this in-memory verification projection.
"""
import base64
import json
from io import StringIO
import sys

import ezdxf
from ezdxf.lldxf.tagwriter import TagCollector
import dxf_exchange as exchange
from cad_paper import plot_signature


def read(encoded):
    raw = base64.b64decode(encoded, validate=True)
    if len(raw) > exchange.MAX_BYTES:
        raise ValueError('CAD 文件超过校验大小限制')
    return ezdxf.read(StringIO(raw.decode('utf-8-sig')))


def entity_signature(entity, version):
    collector = TagCollector(dxfversion=version)
    entity.export_dxf(collector)
    kind = entity.dxftype()
    tags = [(t.code, t.value) for t in collector.tags]
    # ACadSharp serializes a dummy origin seed and an explicitly disabled
    # gradient on solid HATCH entities. Retain every boundary, real seed and
    # active gradient so altered fills are still reported.
    if kind == 'HATCH' and entity.dxf.solid_fill:
        tail = [(450,0),(451,0),(460,0.0),(461,0.0),(452,0),(462,0.0),(453,0),(470,'')]
        if tags[-len(tail):] == tail:
            tags = tags[:-len(tail)]
        # Successive native save-as operations can append the same dummy seed.
        # Keep any non-origin seed and every active gradient in the comparison.
        seed_start = next((i for i in range(len(tags)-1, -1, -1) if tags[i][0] == 98), None)
        if seed_start is not None:
            count = tags[seed_start][1]
            if count > 0 and tags[seed_start+1:] == [(10,0.0),(20,0.0)] * count:
                tags = tags[:seed_start] + [(98,0)]
    clip = []
    if kind == 'WIPEOUT':
        xs = [float(v) for c, v in tags if c == 14]
        ys = [float(v) for c, v in tags if c == 24]
        if len(xs) != len(ys):
            raise ValueError('遮罩边界无效')
        clip = list(zip(xs, ys))
        while len(clip) > 1 and clip[-1] == clip[0]:
            clip.pop()
    defaults = {(62, 256), (210, 0), (220, 0), (230, 1)}
    if kind in ('LWPOLYLINE', 'CIRCLE', 'SOLID', 'POINT', 'LINE'):
        defaults |= {(38, 0), (39, 0)}
    if kind == 'POINT':
        defaults |= {(50, 0)}
    if kind == 'INSERT':
        defaults |= {(41, 1), (42, 1), (43, 1), (50, 0), (70, 1), (71, 1), (44, 0), (45, 0)}
    if kind == 'POLYLINE':
        defaults |= {(75, 0), (50, 0)}
    if kind == 'SPLINE':
        defaults |= {(42, 1e-7), (43, 1e-7), (44, 1e-10)}
    if kind in ('TEXT', 'ATTDEF'):
        defaults |= {(7, 'Standard'), (41, 1)}
        if entity.dxf.get('halign', 0) == 0 and entity.dxf.get('valign', 0) == 0:
            defaults |= {(11, 0), (21, 0), (31, 0), (73, 0)}
    result = []
    in_vertex = False
    for code, value in tags:
        if kind == 'POLYLINE' and code == 0:
            in_vertex = value == 'VERTEX'
        # A vertex inheriting the polyline's true color is rendered identically.
        if kind == 'POLYLINE' and in_vertex and code == 420 and value == entity.dxf.get('true_color'):
            continue
        if code >= 1000:
            continue  # compared independently; writers may move it after SEQEND
        if code in (5, 330, 360) or (code, value) in defaults:
            continue
        if kind == 'WIPEOUT' and code in (14, 24, 91):
            continue
        result.append((code, value))
    return result, clip


def verify(source_encoded, roundtrip_encoded, readback_xdata):
    source, converted = read(source_encoded), read(roundtrip_encoded)
    if plot_signature(source) != plot_signature(converted):
        raise ValueError('DWG 纸空间的分幅、视口、文字或图线发生变化')
    originals = {i.dxf.handle: i for i in source.modelspace().query('INSERT')}
    outputs = {i.dxf.handle: i for i in converted.modelspace().query('INSERT')}
    if not isinstance(readback_xdata, dict) or set(originals) != set(outputs):
        raise ValueError('DWG 图块身份不一致')
    original_entities = {e.dxf.handle: e for e in source.modelspace()}
    output_entities = {e.dxf.handle: e for e in converted.modelspace()}
    if set(original_entities) != set(output_entities) or set(original_entities) != set(readback_xdata):
        raise ValueError('DWG 图元身份不一致')
    for handle, original in original_entities.items():
        expected = exchange.xdata(original)
        if readback_xdata[handle] != expected:
            raise ValueError('DWG 图元绑定数据回读不一致')
        if expected:
            output_entities[handle].set_xdata(exchange.APP, [(1000, text) for text in expected])
    is_pid = any(exchange.xdata(e)[3:4] == ['pid-one-way'] for e in source.modelspace() if e.dxftype() == 'POINT')
    before, problems_before = exchange.collect(source, comparable_angles=True)
    after, problems_after = exchange.collect(converted, comparable_angles=True)
    if is_pid:
        source_entities = {e.dxf.handle: e for e in source.modelspace()}
        converted_entities = {e.dxf.handle: e for e in converted.modelspace()}
        if set(source_entities) != set(converted_entities) or before != after:
            raise ValueError('P&ID DWG 对象或属性不一致')
        for handle, entity in source_entities.items():
            other = converted_entities[handle]
            if (exchange.xdata(entity) != exchange.xdata(other) or
                    (entity.dxftype() != 'INSERT' and entity_signature(entity, source.dxfversion) != entity_signature(other, converted.dxfversion))):
                raise ValueError('P&ID DWG 线条或标识不一致：' + handle)
    elif problems_before or problems_after or before != after:
        raise ValueError('DWG 回读后对象、属性、路线或标识不一致')
    names = {b.name for b in source.blocks if b.name in ('P0_UNIT_RECT', 'P0_UNIT_ELLIPSE', 'P0_BOUNDARY')
             or b.name.startswith(('PFD_UNIT_', 'PFD_CONTROL_', 'PID_OBJECT_'))}
    for name in names:
        if name not in converted.blocks:
            raise ValueError('DWG 缺少图块：' + name)
        a, b = list(source.blocks[name]), list(converted.blocks[name])
        if len(a) != len(b) or any(entity_signature(x, source.dxfversion) != entity_signature(y, converted.dxfversion)
                                    for x, y in zip(a, b)):
            raise ValueError('DWG 图块内部几何不一致：' + name)
    for name in ('Standard', 'ASPEN_ARIAL'):
        if name in source.styles and exchange.style_signature(source, name) != exchange.style_signature(converted, name):
            raise ValueError('DWG 图例字体样式不一致：' + name)
    return {'verified': True, 'objects': len(list(source.modelspace())), 'blocks': len(names), 'insert_attributes': sum(len(i.attribs) for i in originals.values())}


if __name__ == '__main__':
    try:
        request = json.load(sys.stdin)
        json.dump(verify(request['source'], request['roundtrip'], request['entity_xdata']), sys.stdout, ensure_ascii=False)
    except Exception as exc:
        json.dump({'error': str(exc) or 'DWG 独立校验失败'}, sys.stdout, ensure_ascii=False)
        sys.exit(1)
