"""Generate editable CAD and compare model changes against the saved web version."""
import base64
import copy
import hashlib
from io import StringIO
import json
import math
from pathlib import Path
import re
import subprocess
import sys

import ezdxf
from ezdxf.path import Path as CadPath, render_hatches, render_splines_and_polylines
from ezdxf.lldxf.tagwriter import TagCollector
from ezdxf.enums import TextEntityAlignment
from ezdxf.math import Matrix44
from ezdxf import bbox
from cad_paper import add_plot_layouts, plot_signature

APP = 'ASPEN_PID_P0'
ROOT = Path(__file__).resolve().parent.parent
MAX_BYTES = 2 * 1024 * 1024
TOL = 1e-6
GEOMETRY_FIDELITY = {
    'web_route': 'not-guaranteed',
    'saved_vertices': 'used-as-control-points',
    'customer_vector': 'editable-curves-font-and-lineweight-unverified',
    'controls': 'editable-blocks-bound-to-exported-piping',
    'message': 'DXF 路线和标注可能不同于网页；阀门和仪表按导出后的物流线定位，控制线为示意走线。客户图例文字受字体替换影响；须逐项核对。含阀门或仪表的 DXF 暂不能回写。',
}
ENGINEERING_SYMBOLS = json.loads((ROOT / 'src/cljs/aspen_to_pid/frontend/pfd-symbols.js').read_text().removeprefix('module.exports = ').strip().removesuffix(';'))


def customer_paths(data):
    """Convert the supported frozen SVG path subset to exact CAD curves; reject everything else."""
    if not isinstance(data, str) or not data or len(data) > 10000:
        raise ValueError('客户图例路径无效，无法导出 DXF')
    token_pattern = r'[MLCZ]|[-+]?(?:\d+\.?\d*|\.\d+)(?:[eE][-+]?\d+)?'
    tokens = re.findall(token_pattern, data)
    if re.sub(token_pattern, '', data).strip(' ,\t\r\n'):
        raise ValueError('客户图例含尚不支持的路径命令，无法导出 DXF')
    result, path, index = [], None, 0
    while index < len(tokens):
        command = tokens[index]
        if command not in ('M', 'L', 'C', 'Z'):
            raise ValueError('客户图例路径缺少明确的绘图命令')
        index += 1
        if command == 'Z':
            if path is None:
                raise ValueError('客户图例闭合路径无起点')
            path.close()
            continue
        amount = {'M': 2, 'L': 2, 'C': 6}[command]
        args = tokens[index:index + amount]
        if len(args) != amount or any(arg in ('M', 'L', 'C', 'Z') for arg in args):
            raise ValueError('客户图例路径坐标不完整')
        values = [float(arg) for arg in args]
        if any(not math.isfinite(value) or abs(value) > 1e6 for value in values):
            raise ValueError('客户图例路径坐标超出范围')
        index += amount
        if command == 'M':
            path = CadPath((values[0], -values[1]))
            result.append(path)
        elif path is None:
            raise ValueError('客户图例路径缺少起点')
        elif command == 'L':
            path.line_to((values[0], -values[1]))
        else:
            path.curve4_to((values[4], -values[5]), (values[0], -values[1]), (values[2], -values[3]))
    if not result:
        raise ValueError('客户图例路径为空')
    return result


def customer_ink(element):
    # Normal outlines inherit the CAD layer color and stay visible in both
    # dark and light CAD themes; keep explicitly red source marks red.
    return {'true_color': 0xc32c2c} if element.get('source_color', '').lower() == '#ff0000' else {}


def render_customer_vector(block, geometry, leads):
    """Emit editable DXF curves, fills and simple text, refusing unsupported details."""
    if not isinstance(geometry, dict) or geometry.get('schema_version') != 'customer-vector-v1' or geometry.get('width') != 144 or geometry.get('height') != 74:
        raise ValueError('客户矢量图例不完整，无法可靠导出 DXF')
    elements = geometry.get('elements')
    if not isinstance(elements, list) or not 1 <= len(elements) <= 500:
        raise ValueError('客户矢量图例内容无效，无法可靠导出 DXF')
    for element in elements:
        if element.get('kind') == 'path':
            paths = customer_paths(element.get('d'))
            fill, stroke = element.get('fill'), element.get('stroke')
            if fill not in ('none', 'ink', 'paper') or stroke not in ('none', 'ink'):
                raise ValueError('客户矢量图例填充或线型无效，无法可靠导出 DXF')
            if fill != 'none':
                closed = copy.deepcopy(paths)
                for path in closed:
                    path.close()
                render_hatches(block, closed, dxfattribs={'true_color': 0xffffff} if fill == 'paper' else customer_ink(element))
            if stroke == 'ink':
                render_splines_and_polylines(block, paths, dxfattribs=customer_ink(element))
        elif element.get('kind') == 'text':
            text = element.get('text')
            if not isinstance(text, str):
                raise ValueError('客户矢量图例文字无效')
            if not text:
                continue
            matrix = element.get('transform')
            size = element.get('font_size')
            if (not isinstance(matrix, list) or len(matrix) != 6 or not all(isinstance(v, (int, float)) and math.isfinite(v) for v in matrix)
                    or not isinstance(size, (int, float)) or not math.isfinite(size) or size <= 0
                    or matrix[0] <= 0 or matrix[3] <= 0 or matrix[1] != 0 or matrix[2] != 0):
                raise ValueError('客户矢量图例含尚不支持的文字变换，无法导出 DXF')
            if 'ASPEN_ARIAL' not in block.doc.styles:
                block.doc.styles.new('ASPEN_ARIAL', dxfattribs={'font': 'arial.ttf'})
            # SVG font-size measures the em box; DXF TEXT height is cap height.
            # Font substitution in a CAD viewer can still change the appearance.
            block.add_text(text, dxfattribs={'insert': (matrix[4], -matrix[5]), 'height': size * matrix[3] * 0.716,
                                            'width': matrix[0] / matrix[3], 'style': 'ASPEN_ARIAL',
                                            **customer_ink(element)})
        else:
            raise ValueError('客户矢量图例含未知图元，无法导出 DXF')
    if leads:
        render_splines_and_polylines(block, customer_paths(leads), dxfattribs={'true_color': 0x72879a, 'linetype': 'DASHED'})


def layout(snapshot, diagram_kind='pfd'):
    result = subprocess.run(['node', str(ROOT / 'scripts/dxf_layout.cjs')],
                            input=json.dumps({'snapshot': snapshot, 'diagram_kind': diagram_kind}, ensure_ascii=False), text=True,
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


def require_supported_topology(snapshot, allow_crossings=False):
    """Reject branch or unknown models until CAD identity mapping and round-trip exist."""
    case = snapshot.get('case') if isinstance(snapshot, dict) else None
    if not isinstance(case, dict) or case.get('schema_version') not in ('0.1.0', '0.2.0') or 'junctions' in case:
        raise ValueError('DXF 暂不支持支路连接点或未知工艺模型版本')
    crossing = (case.get('drawing_rules') or {}).get('crossing_style')
    historical_gap = (case.get('provenance') or {}).get('source_reference') == 'sha256:70e660a6398b56d5f035f0ad50c4f993fc2c45bdd1e6ffb7031ef9b36a29d484' and \
        'L-011：两条不相连管线几何交叉时严格复用模板/PFD.dwg的断线让行表达' in ((case.get('engineering_basis') or {}).get('layout_constraints') or '')
    if (crossing is not None or historical_gap) and not allow_crossings:
        raise ValueError('DXF 暂不支持图纸指定的跨线弧或断线让行表达，不能保证交叉处与网页一致')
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


def require_round_trip_support(snapshot):
    """An editable CAD export is not evidence that changes can be synchronized back."""
    pid = snapshot.get('pid') if isinstance(snapshot, dict) else None
    if isinstance(pid, dict) and any((item.get('pfd_anchor') or item.get('equipment_anchor')) and item.get('status') != 'rejected'
                                     for item in pid.get('items', []) if isinstance(item, dict)):
        raise ValueError('含管线绑定阀门、仪表的 DXF 暂不支持差异回写；请在软件中编辑并重新导出')


def anchored_point(points, distance, offset):
    """Reconstruct the saved proportional binding on the actual exported CAD line."""
    if (not isinstance(distance, (int, float)) or isinstance(distance, bool) or not math.isfinite(distance)
            or not 0 <= distance <= 1 or not isinstance(offset, (int, float)) or isinstance(offset, bool)
            or not math.isfinite(offset) or abs(offset) > 1000):
        raise ValueError('管线绑定阀门或仪表的锚点无效')
    pieces = [(a, b, math.hypot(b[0] - a[0], b[1] - a[1])) for a, b in zip(points, points[1:])]
    pieces = [(a, b, length) for a, b, length in pieces if length > 1e-8]
    if not pieces:
        raise ValueError('管线绑定阀门或仪表的物流无有效线段')
    target = sum(length for _, _, length in pieces) * distance
    for a, b, length in pieces:
        if target <= length + 1e-8:
            t = min(1, max(0, target / length))
            dx, dy = (b[0] - a[0]) / length, (b[1] - a[1]) / length
            base = (a[0] + t * length * dx, a[1] + t * length * dy)
            # CAD y points up, whereas the shared PFD anchor offset uses web y down.
            return base, (base[0] + offset * dy, base[1] - offset * dx), (dx, dy)
        target -= length
    raise ValueError('无法定位管线绑定阀门或仪表')


def control_rotation(direction):
    angle = math.degrees(math.atan2(direction[1], direction[0]))
    if angle >= 90:
        angle -= 180
    elif angle < -90:
        angle += 180
    return angle


def text_width(text, height):
    """Conservative estimate for mixed CJK/Latin CAD text; actual fonts can differ."""
    return sum(height if ord(char) > 127 else height * .65 for char in text)


def rectangles_touch(a, b):
    return a[0] <= b[2] and a[2] >= b[0] and a[1] <= b[3] and a[3] >= b[1]


def segment_touches_box(a, b, box):
    """Liang–Barsky clipping against a text box, including diagonal segments."""
    x, y = a; dx, dy = b[0] - x, b[1] - y
    low, high = 0., 1.
    for p, q in ((-dx, x - box[0]), (dx, box[2] - x), (-dy, y - box[1]), (dy, box[3] - y)):
        if abs(p) < 1e-12:
            if q < 0:
                return False
        elif p < 0:
            low = max(low, q / p)
        else:
            high = min(high, q / p)
        if low > high:
            return False
    return True


def segments_touch(a, b, c, d):
    """Flag crossings, contacts and collinear overlap without implying a connection."""
    def cross(p, q, r):
        return (q[0] - p[0]) * (r[1] - p[1]) - (q[1] - p[1]) * (r[0] - p[0])
    if (max(a[0], b[0]) < min(c[0], d[0]) - TOL or max(c[0], d[0]) < min(a[0], b[0]) - TOL
            or max(a[1], b[1]) < min(c[1], d[1]) - TOL or max(c[1], d[1]) < min(a[1], b[1]) - TOL):
        return False
    one, two, three, four = cross(a, b, c), cross(a, b, d), cross(c, d, a), cross(c, d, b)
    return ((one <= TOL and two >= -TOL or two <= TOL and one >= -TOL)
            and (three <= TOL and four >= -TOL or four <= TOL and three >= -TOL))


def check_export_routes(graph, streams, stream_points, limited):
    if limited:
        return [], []
    equipment_conflicts, crossings = [], []
    by_id = {stream['id']: stream for stream in streams}
    for sid, points in stream_points.items():
        endpoints = {node_for(by_id[sid], side) for side in ('from', 'to')}
        for node in graph['nodes']:
            if node['id'] in endpoints:
                continue
            # Exclude the exterior outline by 1 unit so a tangent touch is not counted as a pass-through.
            box = (node['x'] + 1, -(node['y'] + node['height']) + 1,
                   node['x'] + node['width'] - 1, -node['y'] - 1)
            if any(segment_touches_box(a, b, box) for a, b in zip(points, points[1:])):
                equipment_conflicts.append({'stream_id': sid, 'node_id': node['id']})
    for i, (sid, points) in enumerate(stream_points.items()):
        for other_id, other in list(stream_points.items())[i + 1:]:
            if any(segments_touch(a, b, c, d) for a, b in zip(points, points[1:])
                   if math.dist(a, b) > TOL for c, d in zip(other, other[1:]) if math.dist(c, d) > TOL):
                crossings.append([sid, other_id])
    return equipment_conflicts, crossings


def automatic_label_anchor(points, name, note, occupied, lines):
    """Place automatic stream text near a line while avoiding known CAD geometry."""
    width = max(text_width(name, 8), text_width(note, 6) if note else 0, 24)
    candidates = []
    segments = sorted(zip(points, points[1:]), key=lambda segment: math.dist(*segment), reverse=True)[:8]
    for a, b in segments:
        dx, dy = b[0] - a[0], b[1] - a[1]
        length = math.hypot(dx, dy)
        if length < 1e-8:
            continue
        for t in (.5, .25, .75):
            x, y = a[0] + t * dx, a[1] + t * dy
            for distance in (18, 32, 48, 72, 100, 140, 200, 280, 400, 560):
                for sign in (1, -1):
                    if abs(dx) >= abs(dy):
                        loc = (x - width / 2, y + sign * distance)
                    else:
                        loc = (x + distance if sign > 0 else x - distance - width, y + 4)
                    box = (loc[0] - 3, loc[1] - (13 if note else 3), loc[0] + width + 3, loc[1] + 10)
                    overlaps = sum(rectangles_touch(box, other) for other in occupied)
                    overlaps += sum(segment_touches_box(p, q, box) for line in lines for p, q in zip(line, line[1:]))
                    # Prefer a readable close placement; longer segments have more visual room.
                    score = overlaps * 100000 + distance + abs(t - .5) * 20 + 10 / max(length, 1)
                    candidates.append((score, overlaps, loc, box))
    if not candidates:
        raise ValueError('物流没有可用于标注的线段')
    _, overlaps, loc, box = min(candidates, key=lambda value: value[0])
    occupied.append(box)
    return loc, overlaps


def rendered_path(data):
    """Read exact X6 straight path commands; never silently approximate curves or gaps."""
    if not isinstance(data, str) or not data or len(data) > 50000:
        raise ValueError('网页路线数据无效，请重新打开图纸')
    token_pattern = r'[ML]|[-+]?(?:\d+\.?\d*|\.\d+)(?:[eE][-+]?\d+)?'
    tokens = re.findall(token_pattern, data)
    if re.sub(token_pattern, '', data).strip(' ,\t\r\n') or len(tokens) % 3:
        raise ValueError('网页路线含跨线弧或断线等尚不支持的图形，不能忠实导出')
    points = []
    for i in range(0, len(tokens), 3):
        if tokens[i] != ('M' if i == 0 else 'L'):
            raise ValueError('网页路线含多段或曲线，不能忠实导出')
        try:
            p = (float(tokens[i + 1]), -float(tokens[i + 2]))
        except ValueError as exc:
            raise ValueError('网页路线坐标无效') from exc
        if not all(math.isfinite(n) and abs(n) <= 1e6 for n in p):
            raise ValueError('网页路线坐标超出范围')
        points.append(p)
    if not 2 <= len(points) <= 202 or not any(math.dist(a, b) > 1e-8 for a, b in zip(points, points[1:])):
        raise ValueError('网页路线缺少有效线段')
    return points


def point_line_distance(point_, points):
    result = math.inf
    for a, b in zip(points, points[1:]):
        dx, dy = b[0] - a[0], b[1] - a[1]
        square = dx * dx + dy * dy
        t = max(0, min(1, ((point_[0] - a[0]) * dx + (point_[1] - a[1]) * dy) / square)) if square > 1e-16 else 0
        result = min(result, math.hypot(point_[0] - a[0] - t*dx, point_[1] - a[1] - t*dy))
    return result


def add_pfd_controls(doc, model, graph, stream_points, rendered=None, anchor_routes=None):
    """Export visible PFD controls as independently editable, identified CAD blocks."""
    items, signals = graph.get('controls', []), graph.get('signals', [])
    if not items:
        return
    if len(items) > 100 or len(signals) > 200:
        raise ValueError('管线绑定阀门或仪表数量超出导出范围')
    placements = {}
    for index, item in enumerate(items):
        oid, kind, stream_id = item.get('id'), item.get('kind'), item.get('stream_id')
        anchor = item.get('pfd_anchor') or {}
        if (not isinstance(oid, str) or not oid or oid in placements or kind not in ('valve', 'instrument')
                or stream_id not in stream_points or (kind == 'valve' and anchor.get('offset') != 0)):
            raise ValueError('管线绑定阀门或仪表缺少有效身份、类型或物流')
        equipment_placement = item.get('equipment_placement')
        if item.get('equipment_anchor'):
            if kind != 'instrument' or not isinstance(equipment_placement, dict):
                raise ValueError('设备仪表缺少可核对的设备轮廓')
            base, center = point(equipment_placement['base']), point(equipment_placement['point'])
            direction = (1, 0)
        else:
            route = anchor_routes[stream_id] if anchor_routes is not None else stream_points[stream_id]
            base, center, direction = anchored_point(route, anchor.get('distance'), anchor.get('offset'))
        if not all(math.isfinite(v) and abs(v) <= 1e6 for v in (*base, *center)):
            raise ValueError('管线绑定阀门或仪表的导出位置无效')
        if rendered is not None:
            captured = rendered['controls'].get(oid)
            if not isinstance(captured, dict) or set(captured) != {'x', 'y'}:
                raise ValueError('网页阀门或仪表位置缺失')
            try:
                captured = point(captured)
            except (TypeError, ValueError, KeyError) as exc:
                raise ValueError('网页阀门或仪表位置无效') from exc
            if not all(math.isfinite(v) for v in captured) or math.dist(center, captured) > 1:
                raise ValueError('网页阀门或仪表尚未与当前物流同步，请等待绘图完成')
            center = captured
        placements[oid] = {'item': item, 'base': base, 'center': center, 'direction': direction, 'index': index}

    # Leaders and signals precede blocks so the block masks do not obscure line identities.
    for oid, entry in placements.items():
        item, base, center = entry['item'], entry['base'], entry['center']
        if item['kind'] != 'instrument':
            continue
        length = math.dist(base, center)
        if rendered is not None:
            points = rendered_path(rendered['leads'][oid])
            if math.dist(points[0], base) > 1 or math.dist(points[-1], center) > 30:
                raise ValueError('网页仪表引线与绑定位置不一致')
            lead = model.add_lwpolyline(points, dxfattribs={'layer': 'PFD-CONTROL-LEADER', 'linetype': 'CONTINUOUS' if item.get('equipment_anchor') else 'DASHED'})
            lead.set_xdata(APP, [(1000, 'LEADER'), (1000, oid), (1000, item['stream_id'])])
        elif length > 15:
            end = (center[0] + (base[0] - center[0]) * 15 / length,
                   center[1] + (base[1] - center[1]) * 15 / length)
            lead = model.add_lwpolyline([base, end], dxfattribs={'layer': 'PFD-CONTROL-LEADER', 'linetype': 'CONTINUOUS' if item.get('equipment_anchor') else 'DASHED'})
            lead.set_xdata(APP, [(1000, 'LEADER'), (1000, oid), (1000, item['stream_id'])])
    signal_ids = set()
    for signal in signals:
        sid, source, target = signal.get('id'), signal.get('source_id'), signal.get('target_id')
        if (not isinstance(sid, str) or not sid or sid in signal_ids or source not in placements or target not in placements
                or placements[source]['item']['kind'] != 'instrument' or placements[target]['item']['kind'] != 'valve'):
            raise ValueError('控制关系的身份或端点无效，无法导出')
        signal_ids.add(sid)
        a, b = placements[source]['center'], placements[target]['center']
        if rendered is not None:
            points = rendered_path(rendered['signals'][sid])
            if math.dist(points[0], a) > 30 or math.dist(points[-1], b) > 45:
                raise ValueError('网页控制信号线与绑定对象不一致')
            wire = model.add_lwpolyline(points, dxfattribs={'layer': 'PFD-CONTROL-SIGNAL', 'linetype': 'DASHED'})
            wire.set_xdata(APP, [(1000, 'SIGNAL'), (1000, sid), (1000, source), (1000, target), (1000, 'draft')])
            tail = next((p for p in reversed(points[:-1]) if math.dist(p, points[-1]) > 1e-8), None)
            if tail:
                tip = points[-1]
                length = math.dist(tail, tip)
                dx, dy = (tip[0] - tail[0]) / length, (tip[1] - tail[1]) / length
                arrow = model.add_solid([tip, (tip[0] - 7*dx - 3*dy, tip[1] - 7*dy + 3*dx),
                                         (tip[0] - 7*dx + 3*dy, tip[1] - 7*dy - 3*dx)],
                                        dxfattribs={'layer': 'PFD-CONTROL-SIGNAL'})
                arrow.set_xdata(APP, [(1000, 'CONTROL_ARROW'), (1000, sid)])
            continue
        theta = math.radians(control_rotation(placements[target]['direction']))
        # The rendered actuator's top is 28 units from the valve centre in block coordinates.
        end = (b[0] - 28 * math.sin(theta), b[1] + 28 * math.cos(theta))
        dx, dy = end[0] - a[0], end[1] - a[1]
        if math.hypot(dx, dy) < 20:
            raise ValueError('控制关系两端过近，无法可靠绘制')
        # Leave the instrument bubble at its perimeter, then use orthogonal segments.
        if abs(dx) > 15:
            start = (a[0] + math.copysign(15, dx), a[1])
            elbow = (end[0], start[1])
        else:
            start = (a[0], a[1] + math.copysign(15, dy))
            elbow = (start[0], end[1])
        last = (end[0] - elbow[0], end[1] - elbow[1])
        ll = math.hypot(*last)
        if ll < 1e-8:
            last, ll = (end[0] - start[0], end[1] - start[1]), math.dist(start, end)
        ux, uy = last[0] / ll, last[1] / ll
        wing1 = (end[0] - 6 * ux + 3 * uy, end[1] - 6 * uy - 3 * ux)
        wing2 = (end[0] - 6 * ux - 3 * uy, end[1] - 6 * uy + 3 * ux)
        wire = model.add_lwpolyline([start, elbow, end, wing1, end, wing2],
                                    dxfattribs={'layer': 'PFD-CONTROL-SIGNAL', 'linetype': 'DASHED'})
        wire.set_xdata(APP, [(1000, 'SIGNAL'), (1000, sid), (1000, source), (1000, target), (1000, 'draft')])

    for oid, entry in placements.items():
        item, center, direction = entry['item'], entry['center'], entry['direction']
        anchor = item.get('pfd_anchor') or {}
        instrument = item['kind'] == 'instrument'
        size = 36 if instrument else 56
        block = doc.blocks.new('PFD_CONTROL_' + str(entry['index']), base_point=(size / 2, -size / 2))
        mask = (3, -3, 33, -33) if instrument else (4, -16, 52, -40)
        x1, y1, x2, y2 = mask
        block.add_wipeout([(x1, y1), (x2, y1), (x2, y2), (x1, y2)])
        if instrument and not item.get('glyph'):
            block.add_circle((18, -18), radius=15)
        else:
            render_splines_and_polylines(block, customer_paths(item.get('glyph')))
        if item.get('actuator'):
            render_splines_and_polylines(block, customer_paths(item['actuator']))
        if instrument:
            block.add_text(item.get('symbol_code') or '?', dxfattribs={'insert': (9, -21), 'height': 10})
        for tag in ('OID', 'STREAM', 'KIND', 'STATUS'):
            block.add_attdef(tag, insert=(0, 0), height=4, dxfattribs={'invisible': 1})
        block.add_attdef('NAME', insert=(size / 2, -(size + 9)), height=10)
        angle = 0 if instrument else control_rotation(direction)
        ins = model.add_blockref(block.name, center, dxfattribs={'layer': 'PFD-INSTRUMENT', 'rotation': angle})
        label = (item.get('tag') or item.get('function') or oid) + (' · 已确认' if item.get('status') == 'confirmed' else ' · 待确认')
        ins.add_auto_attribs({'OID': 'pfd-control:' + oid, 'STREAM': item['stream_id'], 'KIND': item['kind'],
                              'STATUS': item.get('status', ''), 'NAME': label})
        if instrument and item.get('equipment_anchor'):
            dy = 30 if item['equipment_anchor']['dy'] < 0 else -30
            ins.get_attrib('NAME').set_placement((center[0], center[1]+dy), align=TextEntityAlignment.MIDDLE_CENTER)
        if not instrument:
            vertical = abs(direction[1]) > abs(direction[0])
            name_attr = ins.get_attrib('NAME')
            name_attr.dxf.rotation = 0
            name_attr.set_placement((center[0] + 35, center[1]) if vertical else (center[0], center[1] - 36),
                                    align=TextEntityAlignment.MIDDLE_LEFT if vertical else TextEntityAlignment.MIDDLE_CENTER)
        symbol = item.get('symbol') or {}
        ins.set_xdata(APP, [(1000, 'CONTROL'), (1000, oid), (1000, item['stream_id']), (1000, item['kind']),
                            (1000, str(anchor.get('distance', 'equipment'))), (1000, str(anchor.get('offset', item.get('equipment_anchor', {}).get('unit_id', '')))),
                            (1000, item.get('status', '')), (1000, str(symbol.get('file', ''))), (1000, symbol.get('name', ''))])


def build(snapshot, drawing_id, version, rendered=None, export_id=None, allow_crossings=False):
    require_supported_topology(snapshot, allow_crossings or rendered is not None)
    library = {symbol['id']: symbol for symbol in snapshot['symbols']}
    overrides = snapshot['case'].get('drawing_rules', {}).get('unit_symbols', {})
    used_symbols = set()
    for unit in snapshot['case']['units']:
        selection = overrides.get(unit['id'])
        symbol_id = selection.get('symbol_id') if selection is not None else snapshot['mapping'].get(unit['type'])
        symbol = library.get(symbol_id)
        if not symbol or symbol.get('kind') != unit['type']:
            raise ValueError('设备 ' + unit['id'] + ' 的图例不存在或类型不匹配，无法导出')
        used_symbols.add(symbol_id)
    for symbol in snapshot['symbols']:
        if symbol['id'] not in used_symbols:
            continue
        if symbol['shape'] == 'path':
            raise ValueError('自定义路径图例尚不能可靠导出 DXF')
        if symbol['shape'] == 'customer-vector' and not isinstance(symbol.get('vector_snapshot'), dict):
            raise ValueError('客户矢量图例不完整，无法可靠导出 DXF')
    graph = layout(snapshot)
    doc = ezdxf.new('R2010', setup=True)
    doc.appids.new(APP)
    for name, color in [('PFD-EQUIPMENT', 3), ('PFD-BOUNDARY', 8), ('PFD-PIPING', 7), ('PFD-LABEL', 7), ('PFD-META', 8),
                        ('PFD-INSTRUMENT', 7), ('PFD-CONTROL-LEADER', 7), ('PFD-CONTROL-SIGNAL', 7), ('PFD-NOTE', 7)]:
        doc.layers.new(name, dxfattribs={'color': color})
    for name, ellipse in [('P0_UNIT_RECT', False), ('P0_UNIT_ELLIPSE', True), ('P0_BOUNDARY', False)]:
        block = doc.blocks.new(name)
        width, height = (124, 52) if name == 'P0_BOUNDARY' else (144, 74)
        if ellipse:
            block.add_ellipse((width / 2, -height / 2), major_axis=(width / 2, 0), ratio=height / width)
        else:
            block.add_lwpolyline([(0, 0), (width, 0), (width, -height), (0, -height)], close=True)
        block.add_attdef('OID', insert=(3, -10), height=5, dxfattribs={'invisible': 1})
        block.add_attdef('NAME', insert=(5, -height / 2), height=10)
    # 每个设备的参考图块包含该设备实际端口数量对应的引线。
    units = {unit['id']: unit for unit in snapshot['case']['units']}
    symbols = {symbol['id']: symbol for symbol in snapshot['symbols']}
    for index, node in enumerate(graph['nodes']):
        shape = node['data'].get('engineeringShape')
        customer = symbols.get(node['data'].get('symbolId'), {})
        is_customer = customer.get('shape') == 'customer-vector'
        if not shape and not is_customer:
            continue
        node['dxf_block'] = f'PFD_UNIT_{index}'
        block = doc.blocks.new(node['dxf_block'])
        if is_customer:
            render_customer_vector(block, customer['vector_snapshot'], node.get('attrs', {}).get('vectorLeads', {}).get('d'))
        else:
            symbol = node['data'].get('engineeringGeometry') or ENGINEERING_SYMBOLS[shape]
            filled = set(symbol.get('filled', []))
            for path_index, points in enumerate(symbol['paths']):
                if path_index in filled:
                    if len(points) < 3:
                        raise ValueError('预置图例填充路径无效，无法导出 DXF')
                    path = CadPath((points[0][0], -points[0][1]))
                    for x, y in points[1:]:
                        path.line_to((x, -y))
                    path.close()
                    render_hatches(block, [path])
                else:
                    block.add_lwpolyline([(x, -y) for x, y in points])
            for port in node['data']['portPositions']:
                block.add_lwpolyline([(x, -y) for x, y in port['lead']])
        block.add_attdef('OID', insert=(3, -10), height=5, dxfattribs={'invisible': 1})
        if is_customer:
            block.add_attdef('TAG', insert=(20, -(node['height'] + 8)), height=10)
            block.add_attdef('NAME', insert=(20, -(node['height'] + 23)), height=10)
        else:
            block.add_attdef('TAG', insert=(82 if any(p['side'] == 'top' for p in node['data']['portPositions']) else 34, -14), height=10)
            block.add_attdef('NAME', insert=(82 if any(p['side'] == 'bottom' for p in node['data']['portPositions']) else 20, -(node['height'] - 12)), height=10)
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
    stream_points, crossing_paths = {}, {}
    anchor_routes = {}
    if rendered is not None:
        expected_controls = graph.get('controls', [])
        expected_signals = graph.get('signals', [])
        if (not isinstance(rendered, dict) or rendered.get('version') != 2
                or rendered.get('plot_format', 1) != 1
                or set(rendered) - {'plot_format', 'labels'} != {'version', 'streams', 'anchor_routes', 'controls', 'leads', 'signals'}
                or ('labels' in rendered and (not isinstance(rendered['labels'], dict)
                    or set(rendered['labels']) != {s['id'] for s in snapshot['case']['streams']}))
                or not all(isinstance(rendered.get(key), dict) for key in ('streams', 'anchor_routes', 'controls', 'leads', 'signals'))
                or set(rendered['streams']) != {s['id'] for s in snapshot['case']['streams']}
                or set(rendered['anchor_routes']) != {s['id'] for s in snapshot['case']['streams']}
                or set(rendered['controls']) != {i['id'] for i in expected_controls}
                or set(rendered['leads']) != {i['id'] for i in expected_controls if i['kind'] == 'instrument'}
                or set(rendered['signals']) != {s['id'] for s in expected_signals}):
            raise ValueError('网页绘图与已保存图纸的对象不一致，请重新打开图纸')
    for stream in snapshot['case']['streams']:
        a, b = endpoint(stream, 'from'), endpoint(stream, 'to')
        if rendered is not None:
            try:
                points = rendered_path(rendered['streams'][stream['id']])
                visible = [points]
            except ValueError:
                paths = customer_paths(rendered['streams'][stream['id']])
                visible = [[(p.x, p.y) for p in path.flattening(distance=.05)] for path in paths]
                if any(len(part) < 2 for part in visible):
                    raise ValueError('网页跨线图形无有效线段：' + stream['id'])
                points = [visible[0][0], visible[-1][-1]]
                crossing_paths[stream['id']] = paths
            # X6 clips the line to the port marker/boundary outline.
            if math.dist(points[0], a) > 12 or math.dist(points[-1], b) > 12:
                raise ValueError('网页物流端点与已保存图纸不一致：' + stream['id'])
            stream_points[stream['id']] = points
            raw = rendered['anchor_routes'][stream['id']]
            if not isinstance(raw, list) or not 2 <= len(raw) <= 202 or any(not isinstance(p, dict) or set(p) != {'x', 'y'} for p in raw):
                raise ValueError('网页物流锚点路线无效：' + stream['id'])
            try:
                anchors = [point(p) for p in raw]
            except (TypeError, ValueError, KeyError) as exc:
                raise ValueError('网页物流锚点坐标无效：' + stream['id']) from exc
            if any(not all(math.isfinite(v) and abs(v) <= 1e6 for v in p) for p in anchors):
                raise ValueError('网页物流锚点坐标超出范围')
            if (any(min(point_line_distance(p, part) for part in visible) > 8 for p in anchors)
                    or any(point_line_distance(p, anchors) > 8 for part in visible for p in part)):
                raise ValueError('网页锚点路线与图面不一致：' + stream['id'])
            anchor_routes[stream['id']] = anchors
            if stream['id'] in crossing_paths:
                stream_points[stream['id']] = anchors
        else:
            bends = snapshot['routes'].get('stream:' + stream['id'])
            middle = [point(p) for p in bends] if bends is not None else [((a[0]+b[0])/2, a[1]), ((a[0]+b[0])/2, b[1])]
            stream_points[stream['id']] = [a, *middle, b]
    occupied = [(n['x'] - 8, -(n['y'] + n['height']) - 8, n['x'] + n['width'] + 8, -n['y'] + 8) for n in graph['nodes']]
    for annotation in snapshot.get('annotations', []):
        if annotation.get('kind') == 'text':
            x, y = point(annotation['position'])
            occupied.append((x - 3, y - 3, x + text_width(annotation['text'], 12) + 3, y + 15))
    for item in graph.get('controls', []):
        if item.get('stream_id') in stream_points and item.get('pfd_anchor'):
            anchor = item['pfd_anchor']
            route = anchor_routes[item['stream_id']] if rendered is not None else stream_points[item['stream_id']]
            _, center, _ = anchored_point(route, anchor.get('distance'), anchor.get('offset'))
            size = 20 if item.get('kind') == 'instrument' else 30
            occupied.append((center[0] - size, center[1] - size, center[0] + size, center[1] + size))
    layout_warnings = []
    segment_count = sum(max(0, len(points) - 1) for points in stream_points.values())
    limited_check = len(stream_points) > 60 or segment_count > 350
    collision_lines = [] if limited_check else list(stream_points.values())
    equipment_conflicts, crossings = check_export_routes(graph, snapshot['case']['streams'], stream_points, limited_check)
    material_edges = {e['id']: e for e in graph['edges']}
    for stream in snapshot['case']['streams']:
        points = stream_points[stream['id']]
        line = model.add_lwpolyline(points, dxfattribs={'layer': 'PFD-PIPING',
                                  **({'invisible': 1} if stream['id'] in crossing_paths else {})})
        line.set_xdata(APP, [(1000, 'STREAM'), (1000, stream['id'])])
        if stream['id'] in crossing_paths:
            parts = render_splines_and_polylines(model, crossing_paths[stream['id']], dxfattribs={'layer': 'PFD-PIPING'})
            for index, part in enumerate(parts):
                part.set_xdata(APP, [(1000, 'STREAM_PART'), (1000, stream['id']), (1000, str(index))])
        _, tip, direction = anchored_point(stream_points[stream['id']], 1.0 if rendered is not None else .90, 0)
        dx, dy = direction
        left = (tip[0] - 8 * dx - 3 * dy, tip[1] - 8 * dy + 3 * dx)
        right = (tip[0] - 8 * dx + 3 * dy, tip[1] - 8 * dy - 3 * dx)
        arrow = model.add_solid([tip, left, right], dxfattribs={'layer': 'PFD-PIPING'})
        arrow.set_xdata(APP, [(1000, 'FLOW_ARROW'), (1000, stream['id'])])
        if rendered is not None and 'labels' in rendered:
            edge = material_edges['stream:' + stream['id']]
            add_captured_labels(model, edge, rendered['labels'][stream['id']], pfd_stream=stream)
            continue
        note = None
        if any(n['data'].get('engineeringShape') for n in graph['nodes']):
            readings = [('temperature_k', 'T', 'K'), ('pressure_pa_abs', 'P', 'Pa'), ('mass_flow_kg_h', 'F', 'kg/h')]
            values = [f'{code}: {stream[key]:.8g} {unit}' for key, code, unit in readings if stream.get(key) is not None]
            note = '  '.join(filter(None, [stream.get('tag'), *values])) or None
        label_position = snapshot.get('label_offsets', {}).get('stream:' + stream['id'])
        if label_position:
            loc = label_anchor(points, label_position['distance'], -label_position['offset'])
            width = max(text_width(stream['name'], 8), text_width(note, 6) if note else 0, 24)
            box = (loc[0] - 3, loc[1] - (13 if note else 3), loc[0] + width + 3, loc[1] + 10)
            if any(rectangles_touch(box, other) for other in occupied) or any(
                    segment_touches_box(p, q, box) for line in collision_lines for p, q in zip(line, line[1:])):
                layout_warnings.append(stream['id'])
            occupied.append(box)
        else:
            loc, overlaps = automatic_label_anchor(points, stream['name'], note, occupied, collision_lines)
            if overlaps:
                layout_warnings.append(stream['id'])
        text = model.add_text(stream['name'], dxfattribs={'layer': 'PFD-LABEL', 'height': 8, 'insert': loc})
        text.set_xdata(APP, [(1000, 'LABEL'), (1000, stream['id'])])
        if note:
            ann = model.add_text(note, dxfattribs={'layer': 'PFD-LABEL', 'height': 6, 'insert': (loc[0], loc[1] - 9)})
            ann.set_xdata(APP, [(1000, 'ANN'), (1000, stream['id'])])
    for annotation in snapshot.get('annotations', []):
        if annotation.get('kind') == 'text':
            note = model.add_text(annotation['text'], dxfattribs={'layer': 'PFD-NOTE', 'height': 12, 'insert': point(annotation['position'])})
            note.set_xdata(APP, [(1000, 'NOTE_TEXT'), (1000, annotation['id'])])
        elif annotation.get('kind') == 'polyline':
            note = model.add_lwpolyline([point(p) for p in annotation['points']], dxfattribs={'layer': 'PFD-NOTE'})
            note.set_xdata(APP, [(1000, 'NOTE_LINE'), (1000, annotation['id']), (1000, annotation.get('note') or '')])
        else:
            raise ValueError('图面批注格式不支持导出')
    add_pfd_controls(doc, model, graph, stream_points, rendered, anchor_routes if rendered is not None else None)
    # The model version alone is insufficient: changed exporter/layout code can
    # generate a different baseline for the same immutable drawing version.
    metadata = [(1000, 'META'), (1000, drawing_id), (1000, str(version)),
                (1000, 'baseline-sha256:' + baseline_fingerprint(doc))]
    if export_id:
        metadata.append((1000, 'rendered-baseline:' + export_id))
    meta.set_xdata(APP, metadata)
    doc.aspen_label_warnings = layout_warnings
    doc.aspen_label_check_limited = limited_check
    doc.aspen_line_equipment_conflicts = equipment_conflicts[:20]
    doc.aspen_line_equipment_total = len(equipment_conflicts)
    doc.aspen_line_crossings = crossings[:20]
    doc.aspen_line_crossing_total = len(crossings)
    doc.aspen_sheets = add_plot_layouts(doc, snapshot, version, xdata, 'PFD') if (rendered or {}).get('plot_format') else []
    return doc


def add_pid_frame(doc, snapshot):
    """Add an editable P&ID frame using only the active saved sheet's metadata."""
    book = snapshot.get('drawing_book')
    if not isinstance(book, dict) or not isinstance(book.get('sheets'), list):
        return []
    sheets = book['sheets']
    active = next((sheet for sheet in sheets if sheet.get('id') == book.get('active_id')), None)
    if not active or active.get('kind') != 'pid':
        return []
    model = doc.modelspace()
    bounds = bbox.extents(model, fast=True)
    if not bounds.has_data:
        raise ValueError('P&ID 图面为空，无法生成图框')
    xmin, ymin = bounds.extmin.x, bounds.extmin.y
    xmax, ymax = bounds.extmax.x, bounds.extmax.y
    scale = max(1., (xmax-xmin)/1400.)
    margin, footer, header = 28*scale, 110*scale, 28*scale
    left, right, bottom, top = xmin-margin, xmax+margin, ymin-margin-footer, ymax+margin+header
    width, row_top = right-left, bottom+footer
    if 'PID-SHEET' not in doc.layers:
        doc.layers.new('PID-SHEET', dxfattribs={'color': 7})
    def line(points, ident):
        e = model.add_lwpolyline(points, dxfattribs={'layer': 'PID-SHEET'})
        e.set_xdata(APP, [(1000, 'PID_SHEET'), (1000, ident)])
    line([(left,bottom),(right,bottom),(right,top),(left,top),(left,bottom)], 'frame')
    line([(left,row_top),(right,row_top)], 'footer-top')
    line([(left,top-header),(right,top-header)], 'header-bottom')
    split = left + width*.31
    line([(split,bottom),(split,row_top)], 'notes-split')
    for ratio in (.45, .67):
        y = bottom + footer*ratio
        line([(split,y),(right,y)], 'row-' + str(ratio))
    project = book.get('project') or {}
    warnings = []
    def shown(value):
        return ' '.join(str(value or '').split()) or '待填写'
    def text_at(value, x, y, height, max_width, ident):
        value = shown(value)
        actual_height = min(height, max_width*height/max(text_width(value,height), 1))
        if actual_height < 5*scale:
            warnings.append('图签 ' + ident + ' 文字过长')
            actual_height = 5*scale
        e = model.add_text(value, dxfattribs={'layer':'PID-SHEET','height':actual_height,'insert':(x,y)})
        e.set_xdata(APP, [(1000, 'PID_SHEET_TEXT'), (1000, ident)])
    pad = 5*scale
    text_at(project.get('company'), left+pad, top-18*scale, 8*scale, width*.23, 'company-header')
    text_at(project.get('project_name'), left+width*.25, top-18*scale, 8*scale, width*.32, 'project-header')
    text_at('专业：' + shown(project.get('discipline')), left+width*.58, top-18*scale, 8*scale, width*.16, 'discipline')
    text_at('P&ID · 草稿待工程审核', left+width*.76, top-18*scale, 8*scale, width*.23, 'review-status')
    text_at('图纸说明', left+pad, row_top-15*scale, 8*scale, width*.28, 'notes-label')
    text_at(active.get('description'), left+pad, row_top-31*scale, 8*scale, width*.28, 'notes')
    text_at('示意图 · 不用于施工', left+pad, bottom+8*scale, 8*scale, width*.28, 'not-for-construction')
    text_at('项目 / 图名', split+pad, row_top-14*scale, 7*scale, width*.18, 'title-label')
    text_at(active.get('title'), split+pad, row_top-31*scale, 10*scale, width*.63, 'title')
    upper = [('图号', active.get('drawing_number')), ('项目编号', project.get('project_number')),
             ('版本', active.get('revision')), ('比例', active.get('scale')),
             ('图页', str(sheets.index(active)+1) + ' / ' + str(len(sheets)))]
    lower = [('设计单位', project.get('company')), ('业主', project.get('client')), ('绘制', active.get('drawn_by')),
             ('校核 / 审核', shown(active.get('checked_by')) + ' / ' + shown(active.get('approved_by'))), ('日期', active.get('date'))]
    cell = (right-split)/5
    for index in range(1,5):
        x = split+index*cell
        line([(x,bottom),(x,bottom+footer*.67)], 'column-' + str(index))
    for row, y in ((upper, bottom+footer*.49),(lower,bottom+footer*.09)):
        for index, (label,value) in enumerate(row):
            x = split+index*cell+pad
            text_at(label, x, y+11*scale, 6*scale, cell-2*pad, 'label-' + label)
            text_at(value, x, y, 8*scale, cell-2*pad, 'value-' + label)
    return warnings


def add_captured_labels(model, edge, labels, pfd_stream=None):
    """Export measured X6 edge labels and badge geometry in graph coordinates."""
    if not isinstance(labels, list) or len(labels) > 100:
        raise ValueError('P&ID 标注数量无效：' + edge['id'])
    texts = []
    prefix = 'PFD_WEB_LABEL' if pfd_stream is not None else 'PID_WEB_LABEL'
    for index, item in enumerate(labels):
        if not isinstance(item, dict):
            raise ValueError('P&ID 标注格式无效：' + edge['id'])
        kind = item.get('kind')
        fields = {'kind', 'text', 'x', 'y', 'w', 'h'} if kind == 'text' else (
            {'kind', 'x', 'y', 'w', 'h', 'fill', 'stroke'} if kind == 'rect' else {'kind', 'x1', 'y1', 'x2', 'y2'})
        if 'rotation' in item and kind in ('text', 'rect'):
            fields.add('rotation')
        if kind not in ('text', 'rect', 'line') or set(item) != fields:
            raise ValueError('P&ID 标注类型无效：' + edge['id'])
        numbers = [item[key] for key in fields - {'kind', 'text', 'fill', 'stroke'}]
        if any(not isinstance(v, (int, float)) or isinstance(v, bool) or not math.isfinite(v) or abs(v) > 1e6 for v in numbers):
            raise ValueError('P&ID 标注坐标无效：' + edge['id'])
        if kind in ('text', 'rect') and not (0 < item['w'] <= 5000 and 0 < item['h'] <= 5000):
            raise ValueError('P&ID 标注尺寸无效：' + edge['id'])
        if kind == 'text':
            value = item['text']
            if not isinstance(value, str) or not value.strip() or len(value) > 1000 or '\n' in value or '\r' in value:
                raise ValueError('P&ID 标注文字无效：' + edge['id'])
            texts.append(value)
            # The measured X6 line box includes ascender/descender leading.
            # TEXT takes the cap height. Oversizing the glyphs also blocks seams.
            height = item['h'] * .8 if pfd_stream is not None else max(10, min(11, round(item['h'] * .62)))
            entity = model.add_text(value, dxfattribs={'layer': 'PFD-LABEL', 'height': height,
                                                         'rotation': (-item.get('rotation', 0)) % 360})
            entity.set_placement((item['x'] + item['w']/2, -item['y'] - item['h']/2), align=TextEntityAlignment.MIDDLE_CENTER)
        elif kind == 'rect':
            if not isinstance(item['fill'], bool) or not isinstance(item['stroke'], bool):
                raise ValueError('P&ID 标注样式无效：' + edge['id'])
            x, y, w, h = (item[k] for k in ('x', 'y', 'w', 'h'))
            theta = math.radians(item.get('rotation', 0))
            c, s = math.cos(theta), math.sin(theta)
            corners = [(x+w/2+c*dx-s*dy, -(y+h/2+s*dx+c*dy))
                       for dx,dy in ((-w/2,-h/2),(w/2,-h/2),(w/2,h/2),(-w/2,h/2))]
            if item['fill']:
                mask = model.add_wipeout(corners, dxfattribs={'layer':'PFD-LABEL'})
                mask.set_xdata(APP, [(1000, prefix + '_MASK'), (1000, edge['id']), (1000, str(index))])
            if not item['stroke']:
                continue
            entity = model.add_lwpolyline(corners, close=True, dxfattribs={'layer':'PFD-LABEL'})
        else:
            entity = model.add_line((item['x1'],-item['y1']), (item['x2'],-item['y2']), dxfattribs={'layer':'PFD-LABEL'})
        if pfd_stream is not None and kind == 'text' and len(texts) == 1:
            if value != pfd_stream['name']:
                raise ValueError('物流名称与保存版本不一致：' + edge['id'])
            entity.set_xdata(APP, [(1000, 'LABEL'), (1000, pfd_stream['id'])])
        elif pfd_stream is not None and kind == 'text' and len(texts) == 2 and value != pfd_stream.get('tag'):
            entity.set_xdata(APP, [(1000, 'ANN'), (1000, pfd_stream['id'])])
        else:
            entity.set_xdata(APP, [(1000, prefix), (1000, edge['id']), (1000, str(index))])
    def normalized(value):
        return ''.join(str(value).split())
    observed = normalized(''.join(texts))
    for label in edge.get('labels') or []:
        for key in ('label', 'sub'):
            expected = normalized(label.get('attrs', {}).get(key, {}).get('text', ''))
            if expected and expected not in observed:
                raise ValueError('P&ID 标注与保存版本不一致：' + edge['id'])


def build_pid(snapshot, drawing_id, version, rendered, export_id=None):
    """Export candidate P&ID using actual X6 paths and saved node identities."""
    if not isinstance(snapshot.get('pid'), dict):
        raise ValueError('请先生成并保存 P&ID 候选')
    graph = layout(snapshot, 'pid')
    nodes = [n for n in graph['nodes'] if n.get('data', {}).get('entityKind') in
             ('unit', 'boundary', 'pid-item', 'pid-legend', 'pid-utility', 'pid-relief')]
    edges = [e for e in graph['edges'] if e.get('data', {}).get('entityKind') in ('stream', 'pid-lead', 'pid-signal', 'pid-utility-pipe')]
    items = {item['id']: item for item in snapshot['pid'].get('items', [])}
    inline = {n['data']['entityId']: n for n in nodes if n.get('data', {}).get('inlineAnchor')}
    anchor_ids = {items[oid]['stream_id'] for oid in inline}
    fields = {'version', 'kind', 'nodes', 'edges'} | ({'anchor_routes'} if inline else set())
    has_labels = isinstance(rendered, dict) and 'labels' in rendered
    if has_labels:
        fields.add('labels')
    valve_labels = rendered.get('valve_labels', {}) if isinstance(rendered, dict) else {}
    if isinstance(rendered, dict) and 'valve_labels' in rendered:
        fields.add('valve_labels')
        ids = {n['id'] for n in inline.values() if n['data'].get('kind') == 'valve'}
        if (not isinstance(valve_labels, dict) or not set(valve_labels).issubset(ids)
                or any(not isinstance(label, dict) or set(label) != {'x', 'y', 'align'}
                       or label['align'] not in ('start', 'middle', 'end')
                       or any(type(label[k]) not in (float, int) or not -128 <= label[k] <= 256 for k in ('x', 'y'))
                       for label in valve_labels.values())):
            raise ValueError('阀门位号位置与当前图面不符')
    if (not isinstance(rendered, dict) or rendered.get('version') != 3 or rendered.get('kind') != 'pid'
            or rendered.get('plot_format', 1) not in (1, 2) or set(rendered) - {'plot_format'} != fields
            or not isinstance(rendered.get('nodes'), dict) or not isinstance(rendered.get('edges'), dict)
            or set(rendered['nodes']) != {n['id'] for n in nodes} or set(rendered['edges']) != {e['id'] for e in edges}
            or (inline and (not isinstance(rendered.get('anchor_routes'), dict) or set(rendered['anchor_routes']) != anchor_ids))
            or (has_labels and (not isinstance(rendered['labels'], dict) or set(rendered['labels']) != {e['id'] for e in edges}))):
        raise ValueError('P&ID 图面与保存版本不一致，请重新打开并等待绘图完成')
    routes = {}
    for stream_id in anchor_ids:
        try:
            route = [point(p) for p in rendered['anchor_routes'][stream_id]]
            if not 2 <= len(route) <= 202 or any(not all(math.isfinite(v) and abs(v) <= 1e6 for v in p) for p in route):
                raise ValueError('无效路线')
            try:
                edge_id = 'pid-util-pipe:' + stream_id[8:] if stream_id.startswith('utility:') else 'stream:' + stream_id
                visible = [rendered_path(rendered['edges'][edge_id])]
            except ValueError:
                visible = [[(p.x, p.y) for p in path.flattening(distance=.05)]
                           for path in customer_paths(rendered['edges'][edge_id])]
            if any(len(part) < 2 for part in visible) or any(min(point_line_distance(p, part) for part in visible) > 8 for p in route) \
                    or any(point_line_distance(p, route) > 8 for part in visible for p in part):
                raise ValueError('路线与图面不同')
            routes[stream_id] = route
        except (TypeError, KeyError, ValueError) as exc:
            raise ValueError('P&ID 管线锚点与图面不一致：' + stream_id) from exc
    inline_placements = {}
    for node in nodes:
        captured = rendered['nodes'][node['id']]
        if (not isinstance(captured, dict) or set(captured) != {'x', 'y'}
                or not all(isinstance(captured[k], (int, float)) and not isinstance(captured[k], bool)
                           and math.isfinite(captured[k]) and abs(captured[k]) <= 1e6 for k in ('x', 'y'))):
            raise ValueError('P&ID 对象位置与保存版本不一致：' + node['id'])
        oid = node.get('data', {}).get('entityId')
        if oid in inline and inline[oid] is node:
            item = items[oid]; anchor = item['pfd_anchor']
            base, center, direction = anchored_point(routes[item['stream_id']], anchor['distance'], anchor['offset'])
            cx, cy = (48, 50) if item['kind'] == 'valve' else (38, 32)
            if math.dist(center, (captured['x'] + cx, -(captured['y'] + cy))) > 1:
                raise ValueError('P&ID 管线对象尚未与当前物流同步：' + oid)
            inline_placements[oid] = (base, direction)
            node['x'], node['y'] = captured['x'], captured['y']
        elif math.dist((captured['x'], captured['y']), (node['x'], node['y'])) > .5:
            raise ValueError('P&ID 对象位置与保存版本不一致：' + node['id'])
    # Reuse the same verified equipment block construction as the PFD exporter.
    doc = build(snapshot, drawing_id, version, allow_crossings=True)
    model = doc.modelspace()
    equipment_blocks = {e.get_attrib_text('OID'): e.dxf.name for e in model.query('INSERT')
                        if e.get_attrib_text('OID').startswith(('unit:', 'boundary:'))}
    for entity in list(model):
        model.delete_entity(entity)
    units = {u['id']: u for u in snapshot['case']['units']}
    def centered_text(block, value, x, y, height):
        block.add_text(str(value), dxfattribs={'height': height}).set_placement((x, y), align=TextEntityAlignment.MIDDLE_CENTER)
    for node in nodes:
        kind, oid = node['data']['entityKind'], node['id']
        if kind in ('unit', 'boundary'):
            block_name = equipment_blocks.get(oid)
            if not block_name:
                raise ValueError('P&ID 设备图例未找到：' + oid)
            ins = model.add_blockref(block_name, point(node), dxfattribs={'layer': 'PFD-BOUNDARY' if kind == 'boundary' else 'PFD-EQUIPMENT'})
            ins.add_auto_attribs({'OID': oid, 'NAME': node['label'] if kind == 'boundary' else node['data']['name'],
                                  'TAG': units.get(node['data'].get('entityId'), {}).get('tag') or '位号待定'})
            continue
        block = doc.blocks.new('PID_OBJECT_' + str(len([b for b in doc.blocks if b.name.startswith('PID_OBJECT_')])))
        attrs = node.get('attrs', {})
        if kind == 'pid-item' and node['data'].get('kind') == 'instrument':
            block.add_wipeout([(12, -6), (64, -6), (64, -58), (12, -58)])
            block.add_circle((38, -32), radius=26)
            block.add_line((12, -32), (64, -32))
            for key, y, size in [('letters', -20, 10), ('loop', -44, 9), ('name', -72, 9), ('status', -86, 8)]:
                centered_text(block, attrs.get(key, {}).get('text', ''), 38, y, max(size, 10))
        elif kind == 'pid-item' and node['data'].get('kind') == 'valve':
            placement = inline_placements.get(node['data'].get('entityId'))
            vertical = placement is not None and abs(placement[1][1]) > abs(placement[1][0])
            vector = node['data'].get('customerVector')
            block.add_wipeout([(36, -38), (60, -38), (60, -62), (36, -62)] if vector else
                              [(34, -22), (62, -22), (62, -78), (34, -78)] if vertical
                              else [(20, -36), (76, -36), (76, -64), (20, -64)])
            if vector:
                count = len(block)
                # The matching block wipeout already supplies the white paper
                # background. Avoid a redundant white HATCH: DWG converters
                # may rewrite its seed/gradient records despite unchanged ink.
                ink_vector = {**vector, 'elements': [e for e in vector['elements']
                              if not (e.get('kind') == 'path' and e.get('fill') == 'paper' and e.get('stroke') == 'none')]}
                render_customer_vector(block, ink_vector, None)
                glyphs = list(block)[count:]
                scale = 28/74
                fit = Matrix44.chain(Matrix44.scale(scale, scale, 1), Matrix44.translate(20.75675676, -36, 0))
                for glyph in glyphs:
                    glyph.transform(fit)
            else:
                glyphs = list(render_splines_and_polylines(block, customer_paths(attrs.get('glyph', {}).get('d'))))
            actuator = attrs.get('actuator', {}).get('d')
            if actuator:
                glyphs.extend(render_splines_and_polylines(block, customer_paths(actuator)))
            if vertical:
                transform = Matrix44.chain(Matrix44.translate(-48, 50, 0), Matrix44.z_rotate(-math.pi/2), Matrix44.translate(48, -50, 0))
                for glyph in glyphs:
                    glyph.transform(transform)
            if node['data'].get('inlineAnchor'):
                name = attrs.get('name', {}).get('text', '')
                if name:
                    if oid in valve_labels:
                        pos = valve_labels[oid]
                        align = {'start': TextEntityAlignment.MIDDLE_LEFT, 'end': TextEntityAlignment.MIDDLE_RIGHT,
                                 'middle': TextEntityAlignment.MIDDLE_CENTER}[pos['align']]
                        block.add_text(name, dxfattribs={'height': 10.5}).set_placement((pos['x'], -pos['y']), align=align)
                    elif vertical:
                        block.add_text(name, dxfattribs={'height': 10.5}).set_placement((86, -48), align=TextEntityAlignment.MIDDLE_LEFT)
                    else:
                        centered_text(block, name, 48, -9, 10.5)
            else:
                for key, y, size in [('name', -16, 10), ('function', -74, 9), ('status', -86, 8)]:
                    centered_text(block, attrs.get(key, {}).get('text', ''), 48, y, max(size, 10))
        elif kind == 'pid-relief':
            vector = node.get('data', {}).get('customerVector')
            if not vector:
                raise ValueError('泄放安全阀缺少客户图例：' + oid)
            block.add_wipeout([(10, -2), (65, -2), (65, -66), (10, -66)])
            ink = {**vector, 'elements': [e for e in vector['elements']
                   if not (e.get('kind') == 'path' and e.get('fill') == 'paper' and e.get('stroke') == 'none')]}
            count = len(block)
            render_customer_vector(block, ink, None)
            for glyph in list(block)[count:]:
                glyph.transform(Matrix44.translate(-35, 3, 0))
            centered_text(block, attrs.get('tag', {}).get('text', ''), 112, -24, 11)
        elif kind == 'pid-legend':
            block.add_lwpolyline([(0, 0), (node['width'], 0), (node['width'], -node['height']), (0, -node['height'])], close=True)
            for index, line in enumerate(attrs.get('label', {}).get('text', '').split('\n')):
                block.add_text(line, dxfattribs={'insert': (10, -15 - index*16), 'height': 10})
        elif kind == 'pid-utility':
            block.add_lwpolyline([(0, 0), (node['width'], 0), (node['width'], -node['height']), (0, -node['height'])], close=True)
            for index, key in enumerate(('code', 'status')):
                block.add_text(str(attrs.get(key, {}).get('text', '')), dxfattribs={'insert': (5, -14 - index*15), 'height': 10})
        else:
            raise ValueError('P&ID 对象类型尚不支持导出：' + oid)
        block.add_attdef('OID', insert=(0, 0), height=4, dxfattribs={'invisible': 1})
        ins = model.add_blockref(block.name, point(node), dxfattribs={'layer': 'PFD-INSTRUMENT'})
        ins.add_auto_attribs({'OID': oid})
    by_node = {node['id']: node for node in nodes}
    def terminal_ok(terminal, location):
        web = (location[0], -location[1])
        if 'cell' not in terminal:
            return (isinstance(terminal.get('x'), (int, float)) and isinstance(terminal.get('y'), (int, float))
                    and math.dist(web, (terminal['x'], terminal['y'])) <= 3)
        node = by_node.get(terminal['cell'])
        if not node:
            return False
        anchor = terminal.get('anchor') or {}
        if anchor.get('name') == 'center' and (terminal.get('connectionPoint') or {}).get('name') == 'anchor':
            args = anchor.get('args') or {}
            dx, dy = args.get('dx', 0), args.get('dy', 0)
            if not all(isinstance(v, (int, float)) and not isinstance(v, bool) and math.isfinite(v) for v in (dx, dy)):
                return False
            return math.dist(web, (node['x'] + node['width']/2 + dx, node['y'] + node['height']/2 + dy)) <= 3
        port_id = terminal.get('port')
        if port_id:
            port = next((p for p in node.get('ports', {}).get('items', []) if p.get('id') == port_id), None)
            args = (port or {}).get('args', {})
            if isinstance(args.get('x'), (int, float)) and isinstance(args.get('y'), (int, float)):
                return math.dist(web, (node['x'] + args['x'], node['y'] + args['y'])) <= 12
        dx = max(node['x'] - web[0], 0, web[0] - node['x'] - node['width'])
        dy = max(node['y'] - web[1], 0, web[1] - node['y'] - node['height'])
        return math.hypot(dx, dy) <= 10
    occupied = [(n['x']-8, -(n['y']+n['height'])-8, n['x']+n['width']+8, -n['y']+8) for n in nodes]
    straight_lines = []
    for edge in edges:
        try:
            straight_lines.append(rendered_path(rendered['edges'][edge['id']]))
        except ValueError:
            pass
    use_plot_layers = rendered.get('plot_format') in (1, 2)
    if use_plot_layers:
        for name, color in [('PID-UTILITY', 94), ('PID-RELIEF', 32)]:
            doc.layers.new(name, dxfattribs={'color':color})
    label_warnings = []
    for edge in edges:
        paths = customer_paths(rendered['edges'][edge['id']])
        placement = inline_placements.get(edge.get('data', {}).get('entityId')) if edge['data']['entityKind'] == 'pid-lead' else None
        source_ok = math.dist(placement[0], (paths[0].start.x, paths[0].start.y)) <= 3 if placement else terminal_ok(edge['source'], paths[0].start)
        if not source_ok or not terminal_ok(edge['target'], paths[-1].end):
            raise ValueError('P&ID 路线端点与保存版本不一致：' + edge['id'])
        layer = 'PFD-PIPING' if edge['data']['entityKind'] in ('stream', 'pid-utility-pipe') else 'PFD-CONTROL-SIGNAL'
        if use_plot_layers and edge['data']['entityKind'] == 'pid-utility-pipe':
            layer = 'PID-RELIEF' if edge['id'].startswith('pid-relief-') else 'PID-UTILITY'
        dashed = layer == 'PFD-CONTROL-SIGNAL' or (not use_plot_layers and edge['data']['entityKind'] == 'pid-utility-pipe')
        pieces = render_splines_and_polylines(model, paths, dxfattribs={'layer':layer, **({'linetype':'DASHED'} if dashed else {})})
        for index, piece in enumerate(pieces):
            piece.set_xdata(APP, [(1000, 'PID_PATH'), (1000, edge['id']), (1000, str(index))])
        # Include line identity and known conditions; placement is approximate and disclosed.
        if edge['data']['entityKind'] == 'stream':
            try:
                pts = rendered_path(rendered['edges'][edge['id']])
            except ValueError:
                pts = [(paths[0].start.x, paths[0].start.y), (paths[-1].end.x, paths[-1].end.y)]
            if pts:
                end_points = list(paths[-1].flattening(distance=.1))
                if len(end_points) > 1:
                    tip = end_points[-1]
                    tail = next((p for p in reversed(end_points[:-1]) if math.hypot(p.x-tip.x, p.y-tip.y) > 1e-8), None)
                    if tail:
                        length = math.hypot(tail.x-tip.x, tail.y-tip.y)
                        dx, dy = (tip.x - tail.x)/length, (tip.y - tail.y)/length
                        arrow = model.add_solid([(tip.x, tip.y), (tip.x - 8*dx - 3*dy, tip.y - 8*dy + 3*dx),
                                                 (tip.x - 8*dx + 3*dy, tip.y - 8*dy - 3*dx)],
                                                dxfattribs={'layer': 'PFD-PIPING'})
                        arrow.set_xdata(APP, [(1000, 'PID_ARROW'), (1000, edge['id'])])
                if has_labels:
                    add_captured_labels(model, edge, rendered['labels'][edge['id']])
                    continue
                stream = next(s for s in snapshot['case']['streams'] if s['id'] == edge['data']['entityId'])
                line = next((item for item in snapshot['pid'].get('lines', []) if item.get('stream_id') == stream['id']), {})
                detail = ' · '.join((line.get('fluid_code') or '介质待定', 'DN' + str(line.get('dn') or '待定'),
                                     line.get('pipe_class') or '等级待定', line.get('insulation') or '隔热待定'))
                labels = edge.get('labels') or []
                title = ((labels[0].get('attrs', {}).get('label', {}).get('text') if labels else None)
                         or stream.get('name') or stream['id']).replace('\n', ' ')
                sub = (stream.get('tag') or '位号待定') + ' · ' + detail
                loc, overlaps = automatic_label_anchor(pts, title, sub, occupied, straight_lines)
                if overlaps:
                    label_warnings.append(stream['id'])
                for index, label in enumerate((title, sub)):
                    text = model.add_text(label, dxfattribs={'layer': 'PFD-LABEL', 'height': 8 if index == 0 else 6, 'insert': (loc[0], loc[1]-index*9)})
                    text.set_xdata(APP, [(1000, 'PID_LABEL'), (1000, stream['id']), (1000, str(index))])
        elif edge['data']['entityKind'] in ('pid-signal', 'pid-utility-pipe'):
            end_points = list(paths[-1].flattening(distance=.1))
            if len(end_points) > 1:
                tip = end_points[-1]
                tail = next((p for p in reversed(end_points[:-1]) if math.hypot(p.x-tip.x, p.y-tip.y) > 1e-8), None)
                if tail:
                    length = math.hypot(tail.x-tip.x, tail.y-tip.y)
                    dx, dy = (tip.x-tail.x)/length, (tip.y-tail.y)/length
                    arrow = model.add_solid([(tip.x, tip.y), (tip.x-7*dx-3*dy, tip.y-7*dy+3*dx),
                                             (tip.x-7*dx+3*dy, tip.y-7*dy-3*dx)], dxfattribs={'layer': layer})
                    arrow.set_xdata(APP, [(1000, 'PID_UTILITY_ARROW' if edge['data']['entityKind'] == 'pid-utility-pipe' else 'PID_SIGNAL_ARROW'), (1000, edge['id'])])
            if has_labels:
                add_captured_labels(model, edge, rendered['labels'][edge['id']])
                continue
            labels = edge.get('labels') or []
            label = labels[0].get('attrs', {}).get('label', {}).get('text') if labels else None
            if label:
                try:
                    pts = rendered_path(rendered['edges'][edge['id']])
                except ValueError:
                    pts = [(paths[0].start.x, paths[0].start.y), (paths[-1].end.x, paths[-1].end.y)]
                loc, overlaps = automatic_label_anchor(pts, label, None, occupied, straight_lines)
                if overlaps:
                    label_warnings.append(edge['id'])
                text = model.add_text(label, dxfattribs={'layer': 'PFD-LABEL', 'height': 8, 'insert': loc})
                text.set_xdata(APP, [(1000, 'PID_SIGNAL_LABEL'), (1000, edge['id'])])
    for annotation in snapshot.get('annotations', []):
        if annotation.get('kind') == 'text':
            note = model.add_text(annotation['text'], dxfattribs={'layer': 'PFD-NOTE', 'height': 12, 'insert': point(annotation['position'])})
            note.set_xdata(APP, [(1000, 'NOTE_TEXT'), (1000, annotation['id'])])
        elif annotation.get('kind') == 'polyline':
            note = model.add_lwpolyline([point(p) for p in annotation['points']], dxfattribs={'layer': 'PFD-NOTE'})
            note.set_xdata(APP, [(1000, 'NOTE_LINE'), (1000, annotation['id']), (1000, annotation.get('note') or '')])
        else:
            raise ValueError('P&ID 图面批注格式不支持导出')
    label_warnings.extend(add_pid_frame(doc, snapshot))
    meta = model.add_point((0, 0), dxfattribs={'layer': 'PFD-META'})
    meta.set_xdata(APP, [(1000, 'META'), (1000, drawing_id), (1000, str(version)),
                         (1000, 'pid-one-way'), (1000, 'rendered-baseline:' + export_id if export_id else 'no-baseline')])
    doc.aspen_label_warnings = label_warnings
    doc.aspen_label_check_limited = True
    # This exporter does not run the browser's P&ID geometry review. Unknown is
    # not zero: returning zero would falsely state that no conflicts exist.
    doc.aspen_line_equipment_conflicts = None
    doc.aspen_line_equipment_total = None
    doc.aspen_line_crossings = None
    doc.aspen_line_crossing_total = None
    doc.aspen_sheets = add_plot_layouts(doc, snapshot, version, xdata, 'PID', graph.get('pump_stations', ()),
                                        rendered['plot_format']) if rendered.get('plot_format') else []
    return doc


def xdata(e):
    try:
        return [str(v) for code, v in e.get_xdata(APP) if code == 1000]
    except ezdxf.DXFValueError:
        return []


def insert_owners(doc):
    insertions = list(doc.modelspace().query('INSERT'))
    if any(not i.dxf.handle or any(not a.dxf.handle or a.dxf.owner != i.dxf.handle for a in i.attribs) for i in insertions):
        raise ValueError('DXF 图块属性身份不完整，不能转换 DWG')
    mapping = {i.dxf.handle: [a.dxf.handle for a in i.attribs] for i in insertions}
    handles = [handle for group in mapping.values() for handle in group]
    if len(mapping) != len(insertions) or len(handles) != len(set(handles)):
        raise ValueError('DXF 图块属性身份重复，不能转换 DWG')
    return mapping


def block_signature(doc, name):
    if name not in doc.blocks:
        return None
    result = []
    for entity in doc.blocks[name]:
        collector = TagCollector(dxfversion=doc.dxfversion)
        entity.export_dxf(collector)
        # ezdxf may omit explicit default tags when reading its own output;
        # normalise only defaults with identical DXF meaning.
        def significant(tag):
            if tag.code in (5, 330, 360) or (tag.code == 62 and tag.value == 256):
                return False
            if entity.dxftype() == 'TEXT' and ((tag.code == 7 and tag.value == 'Standard') or (tag.code == 41 and tag.value == 1.0)):
                return False
            return True
        result.append([(tag.code, str(tag.value)) for tag in collector.tags if significant(tag)])
    return result


def style_signature(doc, name):
    if name not in doc.styles:
        return None
    style = doc.styles.get(name)
    return {key: style.dxf.get(key, default) for key, default in
            [('font', ''), ('bigfont', ''), ('width', 1.0), ('height', 0.0), ('oblique', 0.0),
             ('flags', 0), ('generation_flags', 0)]}


def close(a, b):
    return len(a) == len(b) and all(abs(float(x)-float(y)) <= TOL for x, y in zip(a, b))


def graphics(entity):
    """不能把颜色、线型等外观更改误认为单纯的折点编辑。"""
    return {key: entity.dxf.get(key, default) for key, default in
            [('color', 256), ('linetype', 'BYLAYER'), ('lineweight', -1),
             ('ltscale', 1.0), ('invisible', 0), ('true_color', None), ('transparency', None)]}


def collect(doc, *, comparable_angles=False):
    # Preserve the historical raw representation used to hash saved baselines.
    # DXF and DWG can encode exactly the same insert orientation a full turn apart.
    def rotation(entity):
        angle = entity.dxf.rotation
        return angle % 360 if comparable_angles else angle

    entities, problems = {}, []
    for e in doc.modelspace():
        typ, layer = e.dxftype(), e.dxf.layer
        if typ == 'INSERT':
            identity = xdata(e)
            key = ('control', identity[1]) if len(identity) == 9 and identity[0] == 'CONTROL' else ('node', e.get_attrib_text('OID', default=''))
            val = {'layer': layer, 'block': e.dxf.name, 'name': e.get_attrib_text('NAME', default=''),
                   'point': list(e.dxf.insert), 'rotation': rotation(e),
                   'scale': [e.dxf.xscale, e.dxf.yscale, e.dxf.zscale],
                   'extrusion': list(e.dxf.extrusion), 'attribs': sorted([{'tag': a.dxf.tag, 'text': a.dxf.text,
                       'point': list(a.dxf.insert), 'height': a.dxf.height, 'rotation': rotation(a),
                       'flags': a.dxf.flags, 'layer': a.dxf.layer, 'style': a.dxf.get('style', 'Standard'),
                       'width': a.dxf.get('width', 1.0)} for a in e.attribs], key=lambda a: a['tag'])}
            if key[0] == 'control':
                val['binding'] = identity
        elif typ == 'LWPOLYLINE' and xdata(e)[:1] == ['STREAM'] and len(xdata(e)) == 2:
            key = ('line', xdata(e)[1])
            val = {'layer': layer, 'points': [list(p) for p in e.get_points('xy')],
                   'closed': e.closed, 'elevation': e.dxf.elevation, 'extrusion': list(e.dxf.extrusion),
                   'widths': [list(p[2:]) for p in e.get_points('xyseb')], 'constant_width': e.dxf.const_width}
        elif typ in ('POLYLINE', 'SPLINE') and xdata(e)[:1] == ['STREAM_PART'] and len(xdata(e)) == 3:
            identity = xdata(e)
            key = ('stream-part', identity[1] + ':' + identity[2])
            if typ == 'POLYLINE':
                geometry = {'points': [list(v.dxf.location) for v in e.vertices], 'flags': e.dxf.flags}
            else:
                geometry = {'degree': e.dxf.degree, 'flags': e.dxf.flags,
                            'control_points': [list(p) for p in e.control_points], 'fit_points': [list(p) for p in e.fit_points],
                            'knots': list(e.knots), 'weights': list(e.weights)}
            val = {'layer': layer, 'type': typ, 'geometry': geometry, 'binding': identity}
        elif typ == 'LWPOLYLINE' and xdata(e)[:1] in (['LEADER'], ['SIGNAL']):
            identity = xdata(e)
            expected = 3 if identity[0] == 'LEADER' else 5
            if len(identity) != expected:
                problems.append({'type': 'duplicate-or-missing-id', 'detail': identity[0]})
                continue
            key = ('control-leader' if identity[0] == 'LEADER' else 'control-signal', identity[1])
            val = {'layer': layer, 'points': [list(p) for p in e.get_points('xy')], 'binding': identity,
                   'closed': e.closed, 'elevation': e.dxf.elevation, 'extrusion': list(e.dxf.extrusion),
                   'widths': [list(p[2:]) for p in e.get_points('xyseb')], 'constant_width': e.dxf.const_width}
        elif typ == 'LWPOLYLINE' and xdata(e)[:1] == ['NOTE_LINE'] and len(xdata(e)) == 3:
            key = ('note-line', xdata(e)[1])
            val = {'layer': layer, 'points': [list(p) for p in e.get_points('xy')], 'binding': xdata(e),
                   'closed': e.closed, 'elevation': e.dxf.elevation, 'extrusion': list(e.dxf.extrusion),
                   'widths': [list(p[2:]) for p in e.get_points('xyseb')], 'constant_width': e.dxf.const_width}
        elif typ == 'SOLID' and xdata(e)[:1] == ['FLOW_ARROW'] and len(xdata(e)) == 2:
            key = ('flow-arrow', xdata(e)[1])
            val = {'layer': layer, 'vertices': [list(e.dxf.get('vtx' + str(index))) for index in range(4)],
                   'binding': xdata(e)}
        elif typ == 'SOLID' and xdata(e)[:1] == ['CONTROL_ARROW'] and len(xdata(e)) == 2:
            key = ('control-arrow', xdata(e)[1])
            val = {'layer': layer, 'vertices': [list(e.dxf.get('vtx' + str(index))) for index in range(4)],
                   'binding': xdata(e)}
        elif typ == 'TEXT' and xdata(e)[:1] == ['NOTE_TEXT'] and len(xdata(e)) == 2:
            key = ('note-text', xdata(e)[1])
            val = {'layer': layer, 'text': e.dxf.text, 'point': list(e.dxf.insert)[:2], 'height': e.dxf.height,
                   'rotation': e.dxf.rotation, 'style': e.dxf.get('style', 'Standard'), 'width': e.dxf.get('width', 1.0)}
        elif typ == 'TEXT' and xdata(e)[:1] == ['LABEL'] and len(xdata(e)) == 2:
            key = ('label', xdata(e)[1])
            val = {'layer': layer, 'text': e.dxf.text, 'point': list(e.get_placement()[1])[:2], 'height': e.dxf.height,
                   'rotation': e.dxf.rotation, 'style': e.dxf.get('style', 'Standard'), 'width': e.dxf.get('width', 1.0)}
        elif typ == 'TEXT' and xdata(e)[:1] == ['ANN'] and len(xdata(e)) == 2:
            key = ('annotation', xdata(e)[1])
            val = {'layer': layer, 'text': e.dxf.text, 'point': list(e.get_placement()[1])[:2], 'height': e.dxf.height,
                   'rotation': e.dxf.rotation, 'style': e.dxf.get('style', 'Standard'), 'width': e.dxf.get('width', 1.0)}
        elif xdata(e)[:1] in (['PFD_WEB_LABEL'], ['PFD_WEB_LABEL_MASK']) and len(xdata(e)) == 3:
            from dwg_verify import entity_signature
            identity = xdata(e)
            key = (identity[0], identity[1] + ':' + identity[2])
            val = {'layer': layer, 'binding': identity, 'type': typ, 'geometry': entity_signature(e, doc.dxfversion)}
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
                   or b.name.startswith(('PFD_UNIT_', 'PFD_CONTROL_')))
    blocks = [(name, block_signature(doc, name)) for name in names]
    basis = {'entities': controlled, 'blocks': blocks}
    if 'ASPEN_ARIAL' in doc.styles:
        basis['styles'] = {'ASPEN_ARIAL': style_signature(doc, 'ASPEN_ARIAL')}
    encoded = json.dumps(basis, ensure_ascii=False,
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
        if any(old_attr[k] != new_attr[k] for k in ('tag', 'height', 'rotation', 'flags', 'layer', 'style', 'width')):
            return None
        if old_attr['tag'] != 'NAME' and old_attr['text'] != new_attr['text']:
            return None
        old_p, new_p = old_attr['point'], new_attr['point']
        if not valid_point(old_p) or not valid_point(new_p) or len(old_p) != 3 or len(new_p) != 3:
            return None
        if not close([old_p[0] + delta[0], old_p[1] + delta[1], old_p[2]], new_p):
            return None
    return delta


def normalize_inherited_pid_attributes(before, after):
    """Normalize CAD materialization of an INSERT attribute's inherited layer."""
    after = copy.deepcopy(after)
    normalized = False
    if before and after and len(before['attribs']) == len(after['attribs']):
        for old_attr, new_attr in zip(before['attribs'], after['attribs']):
            if (old_attr['tag'] == new_attr['tag'] and old_attr['layer'] == '0'
                    and new_attr['layer'] == after['layer'] and new_attr['layer'] != '0'):
                new_attr['layer'] = old_attr['layer']
                normalized = True
    return after, normalized


def line_structure_ok(before, after):
    return ({k: v for k, v in before.items() if k not in ('points', 'widths')} ==
            {k: v for k, v in after.items() if k not in ('points', 'widths')}
            and not after['closed'] and 2 <= len(after['points']) <= 202
            and all(valid_point(p) and len(p) == 2 for p in after['points'])
            and all(close(w, [0, 0, 0]) for w in after['widths']))


def project_control(cad_points, cad_point, kind):
    """Match the browser's signed normal and proportional-distance anchor."""
    points = [(x, -y) for x, y in cad_points]
    target = (cad_point[0], -cad_point[1])
    parts = []
    start = 0.0
    for a, b in zip(points, points[1:]):
        dx, dy = b[0] - a[0], b[1] - a[1]
        length = math.hypot(dx, dy)
        if length > 1e-8:
            parts.append((a, dx, dy, length, start))
            start += length
    if not parts:
        raise ValueError('阀门或仪表的关联管线没有有效线段')
    best = None
    for index, (a, dx, dy, length, previous) in enumerate(parts):
        t = max(0, min(1, ((target[0] - a[0]) * dx + (target[1] - a[1]) * dy) / length**2))
        x, y = a[0] + t * dx, a[1] + t * dy
        distance = math.hypot(target[0] - x, target[1] - y)
        if best is None or distance < best[0]:
            inset = min(length / 4, max(.01, start * 2e-8))
            along = max(0 if index == 0 else inset,
                        min(length - (0 if index == len(parts) - 1 else inset), t * length))
            offset = 0 if kind == 'valve' else max(-1000, min(1000, ((target[0] - x) * -dy + (target[1] - y) * dx) / length))
            best = (distance, {'distance': round((previous + along) / start, 9), 'offset': round(offset, 2)})
    return best[1], best[0]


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


def canonical_pid_polyline(entity):
    """Normalize equivalent 2-D POLYLINE/LWPOLYLINE encodings without dropping styling."""
    kind = entity.dxftype()
    if kind not in ('POLYLINE', 'LWPOLYLINE') or entity.dxf.get('thickness', 0):
        return None
    if not close(list(entity.dxf.get('extrusion', (0, 0, 1))), [0, 0, 1]):
        return None
    if kind == 'POLYLINE':
        elevation = list(entity.dxf.get('elevation', (0, 0, 0)))
        if (entity.dxf.flags not in (0, 1) or not close(elevation, [0, 0, 0])
                or any(entity.dxf.get(k, 0) for k in ('default_start_width', 'default_end_width', 'smooth_type'))):
            return None
        values = []
        for vertex in entity.vertices:
            if (vertex.dxf.flags != 0 or vertex.dxf.layer != entity.dxf.layer
                    or vertex.dxf.get('tangent', 0) or graphics(vertex) != graphics(entity)):
                return None
            xyz = list(vertex.dxf.location)
            if len(xyz) != 3 or not valid_point(xyz) or abs(xyz[2]) > TOL:
                return None
            values.append([xyz[0], xyz[1], vertex.dxf.get('start_width', 0),
                           vertex.dxf.get('end_width', 0), vertex.dxf.get('bulge', 0)])
        closed = entity.is_closed
    else:
        if entity.dxf.flags not in (0, 1) or entity.dxf.get('const_width', 0) or abs(entity.dxf.get('elevation', 0)) > TOL:
            return None
        values = [list(p) for p in entity.get_points('xyseb')]
        closed = entity.closed
    if not 2 <= len(values) <= 500 or any(not all(math.isfinite(float(x)) and abs(float(x)) <= 1e6 for x in p) for p in values):
        return None
    return {'layer': entity.dxf.layer, 'graphics': graphics(entity), 'closed': bool(closed),
            'vertices': [[round(float(x), 6) for x in p] for p in values]}


def same_pid_entity(a, b, baseline_version, doc_version):
    if a.dxftype() in ('POLYLINE', 'LWPOLYLINE') and b.dxftype() in ('POLYLINE', 'LWPOLYLINE'):
        ca, cb = canonical_pid_polyline(a), canonical_pid_polyline(b)
        return ca is not None and ca == cb
    from dwg_verify import entity_signature
    if a.dxftype() != b.dxftype():
        return False
    sa, sb = entity_signature(a, baseline_version), entity_signature(b, doc_version)
    if a.dxftype() == 'TEXT' and (a.dxf.get('halign', 0) or a.dxf.get('valign', 0)):
        # For aligned DXF TEXT the alignment point (11/21/31) governs the
        # placement. CAD software may recalculate the unused first point.
        sa = ([(code, value) for code, value in sa[0] if code not in (10, 20, 30)], sa[1])
        sb = ([(code, value) for code, value in sb[0] if code not in (10, 20, 30)], sb[1])
    return sa == sb


def plain_pid_polyline(entity):
    """Return orthogonal 2-D vertices only if every graphical field is understood."""
    data = canonical_pid_polyline(entity)
    if not data or data['closed'] or any(any(abs(v) > TOL for v in p[2:]) for p in data['vertices']):
        return None
    points = [p[:2] for p in data['vertices']]
    if not 2 <= len(points) <= 202:
        return None
    if any((abs(a[0]-b[0]) > TOL and abs(a[1]-b[1]) > TOL) or close(a, b)
           for a, b in zip(points, points[1:])):
        return None
    return points


def x6_jump_chord(entity):
    """Recognize X6's two-cubic semicircle, not an arbitrary curved pipe."""
    controls = [list(p) for p in entity.control_points]
    if len(controls) != 7 or any(len(p) != 3 or not valid_point(p) or abs(p[2]) > TOL for p in controls):
        return None
    start, end = controls[0], controls[-1]
    dx, dy = end[0] - start[0], end[1] - start[1]
    length = math.hypot(dx, dy)
    if length < 1 or length > 100 or (abs(dx) > TOL and abs(dy) > TOL):
        return None
    ux, uy = dx/length, dy/length
    along = (0, 0, 1/6, 1/2, 5/6, 1, 1)
    height = (0, 1/3, 1/2, 1/2, 1/2, 1/3, 0)
    for sign in (-1, 1):
        expected = [(start[0] + length*(along[i]*ux-sign*height[i]*uy),
                     start[1] + length*(along[i]*uy+sign*height[i]*ux)) for i in range(7)]
        if all(math.dist(p[:2], q) <= .15 for p, q in zip(controls, expected)):
            return [start[:2], end[:2]]
    return None


def pid_path_centerline(entities):
    """Recover an orthogonal route through unchanged jump curves.

    A jump is a display feature, not a connection or a stored waypoint. Its
    chord must be orthogonal and adjacent pieces must meet exactly. Broken
    paths, arbitrary curves and ambiguous edits cannot be projected safely.
    """
    result = []
    for entity in entities:
        if entity.dxftype() == 'SPLINE':
            points = x6_jump_chord(entity)
            if not points:
                return None
        else:
            points = plain_pid_polyline(entity)
            if not points:
                return None
        if result and not close(result[-1], points[0]):
            return None
        result.extend(points if not result else points[1:])
    if not 2 <= len(result) <= 202:
        return None
    # Keep only bends. A jump's chord endpoints are not topology vertices.
    compact = []
    for p in result:
        if compact and close(compact[-1], p):
            continue
        while len(compact) >= 2:
            a, b = compact[-2:]
            if ((abs(a[0]-b[0]) <= TOL and abs(b[0]-p[0]) <= TOL and (b[1]-a[1])*(p[1]-b[1]) >= 0)
                    or (abs(a[1]-b[1]) <= TOL and abs(b[1]-p[1]) <= TOL and (b[0]-a[0])*(p[0]-b[0]) >= 0)):
                compact.pop()
            else:
                break
        compact.append(p)
    return compact if len(compact) >= 2 else None


def candidate_pid_port(snapshot, graph_nodes, old_nodes, new_nodes, stream_id, side, position):
    """Match a CAD endpoint to one uniquely identifiable, unoccupied P&ID port."""
    direction = 'out' if side == 'from' else 'in'
    occupied = {(s[side]['unit_id'], s[side]['port_id']) for s in snapshot['case']['streams']
                if s['id'] != stream_id and s[side] and 'unit_id' in s[side]}
    candidates = []
    for unit in snapshot['case']['units']:
        oid = 'unit:' + unit['id']
        before, raw_after = old_nodes.get(('node', oid)), new_nodes.get(('node', oid))
        after, _ = normalize_inherited_pid_attributes(before, raw_after)
        if not before or not after or translated_node(before, after) is None:
            continue
        node = graph_nodes.get(oid)
        if not node:
            continue
        for port in unit.get('ports', []):
            if port['direction'] != direction or (unit['id'], port['id']) in occupied:
                continue
            pid = 'port:' + unit['id'] + ':' + port['id']
            graphical = next((p for p in (node.get('ports') or {}).get('items', []) if p.get('id') == pid), None)
            args = (graphical or {}).get('args') or {}
            if not all(isinstance(args.get(k), (int, float)) and math.isfinite(args[k]) for k in ('x', 'y')):
                continue
            coord = [after['point'][0] + args['x'], after['point'][1] - args['y']]
            if math.dist(coord, position) <= 3:
                candidates.append({'unit_id': unit['id'], 'port_id': port['id']})
    return candidates[0] if len(candidates) == 1 else None


def inspect_pid(snapshot, drawing_id, version, raw, rendered, export_id):
    """Compare a P&ID against its captured immutable baseline.

    Supports recognized object translations and simple orthogonal process
    bends. A lost path, altered symbol, or new CAD object must never be
    mistaken for a safe positioning operation.
    """
    if not isinstance(rendered, dict) or rendered.get('kind') != 'pid' or not export_id:
        raise ValueError('P&ID 回写需要该图页导出时保存的路线基线')
    try:
        doc = ezdxf.read(StringIO(raw.decode('utf-8-sig')))
    except Exception as exc:
        raise ValueError('无法解析 DXF；仅支持 UTF-8 文本 DXF') from exc
    baseline_doc = build_pid(snapshot, drawing_id, version, rendered, export_id)
    serialized = StringIO()
    baseline_doc.write(serialized)
    # Compare on-disk DXF semantics, not ezdxf's in-memory construction
    # defaults, which differ from the same document after serialization.
    baseline = ezdxf.read(StringIO(serialized.getvalue()))
    # Use the same representation that is already used for the independent
    # DWG vector check, including its narrowly scoped default normalization.
    from dwg_verify import entity_signature
    old_entities = {e.dxf.handle: e for e in baseline.modelspace()}
    new_entities = {e.dxf.handle: e for e in doc.modelspace()}
    findings = []
    compare_plot_sheets(baseline, doc, findings, snapshot)
    if set(old_entities) != set(new_entities):
        findings.append(entry('entities', 'identity-changed', 'blocked',
                              'CAD 对象身份有增删或变化，无法安全回写；请从当前版本重新导出'))
    names = {b.name for b in baseline.blocks if b.name in ('P0_UNIT_RECT', 'P0_UNIT_ELLIPSE', 'P0_BOUNDARY')
             or b.name.startswith(('PFD_UNIT_', 'PFD_CONTROL_', 'PID_OBJECT_'))}
    for name in sorted(names):
        before = list(baseline.blocks[name])
        after = list(doc.blocks[name]) if name in doc.blocks else []
        if len(before) != len(after) or any(not same_pid_entity(a, b, baseline.dxfversion, doc.dxfversion)
                                            for a, b in zip(before, after)):
            findings.append(entry('block:' + name, 'block-definition-changed', 'blocked',
                                  '图块内部几何已改变，无法安全识别对象', None, name))
    for name in ('Standard', 'ASPEN_ARIAL'):
        if name in baseline.styles and style_signature(baseline, name) != style_signature(doc, name):
            findings.append(entry('style:' + name, 'text-style-changed', 'blocked', '文字样式已改变，须重新核对图形'))
    items = {item['id']: item for item in snapshot['pid'].get('items', [])}
    old_nodes, _ = collect(baseline)
    new_nodes, problems = collect(doc)
    if any(p['type'] == 'duplicate-or-missing-id' for p in problems):
        findings.append(entry('identities', 'identity-changed', 'blocked', '图块身份重复或缺失'))
    paths = {}
    for entity in old_entities.values():
        identity = xdata(entity)
        if len(identity) == 3 and identity[0] == 'PID_PATH':
            paths.setdefault(identity[1], []).append(entity.dxf.handle)
    changed_routes = {}
    graph = layout(snapshot, 'pid')
    graph_nodes = {node['id']: node for node in graph['nodes']}
    streams = {stream['id']: stream for stream in snapshot['case']['streams']}
    scale = graph.get('cad_pid_scale')
    if not isinstance(scale, (int, float)) or not math.isfinite(scale) or scale <= 0:
        raise ValueError('P&ID 坐标缩放信息无效')
    for edge_id, handles in paths.items():
        if not edge_id.startswith('stream:'):
            continue
        handles.sort(key=lambda h: int(xdata(old_entities[h])[2]))
        old_parts = [old_entities[h] for h in handles]
        new_parts = [new_entities.get(h) for h in handles]
        if any(b is None or xdata(a) != xdata(b) for a, b in zip(old_parts, new_parts)):
            continue
        modified = {h for h, a, b in zip(handles, old_parts, new_parts)
                    if not same_pid_entity(a, b, baseline.dxfversion, doc.dxfversion)}
        if not modified:
            continue
        if any(a.dxf.layer != b.dxf.layer or graphics(a) != graphics(b)
               or (a.dxftype() == 'SPLINE' and h in modified)
               for h, a, b in zip(handles, old_parts, new_parts)):
            continue
        old_points, new_points = pid_path_centerline(old_parts), pid_path_centerline(new_parts)
        if not old_points or not new_points:
            continue
        dependencies = []
        if not close(old_points[0], new_points[0]) or not close(old_points[-1], new_points[-1]):
            stream_id = edge_id[len('stream:'):]
            stream = streams.get(stream_id)
            if not stream or snapshot['case'].get('schema_version') not in ('0.1.0', '0.2.0'):
                continue
            proposal = {side: copy.deepcopy(stream[side]) for side in ('from', 'to')}
            possible = True
            for side, pos in (('from', 0), ('to', -1)):
                if close(old_points[pos], new_points[pos]):
                    continue
                target = candidate_pid_port(snapshot, graph_nodes, old_nodes, new_nodes,
                                            stream_id, side, new_points[pos])
                if target is None or target == stream[side]:
                    possible = False
                    break
                proposal[side] = target
                oid = 'unit:' + target['unit_id']
                old_node, raw_new = old_nodes.get(('node', oid)), new_nodes.get(('node', oid))
                new_node, _ = normalize_inherited_pid_attributes(old_node, raw_new)
                delta = translated_node(old_node, new_node)
                if not close(delta, [0, 0]):
                    dependencies.append('pid-node:' + oid + ':position')
            if not possible:
                continue
            conn_key = 'pid-line:' + edge_id + ':connection'
            findings.append(entry(conn_key, 'pid-connection-change', 'review',
                                  'P&ID 线端命中唯一空闲且方向匹配的设备端口；采纳将修改工艺连接并使已审核候选重新审核',
                                  {'from': stream['from'], 'to': stream['to']}, proposal,
                                  ['accept', 'keep'], sorted(set(dependencies))))
            dependencies = [conn_key] + dependencies
        changed_routes[edge_id] = (modified, new_points)
        findings.append({**entry('pid-line:' + edge_id + ':bends', 'pid-line-bends', 'review',
                                  'P&ID 管线折点变化；跨线曲线将按网页交叉关系重新生成',
                                  old_points[1:-1], [{'x': x/scale, 'y': -y} for x, y in new_points[1:-1]], ['accept', 'keep'], sorted(set(dependencies))),
                         'line_geometry': {'baseline': old_points, 'cad': new_points}})
    inherited_attribute_layers = False
    for handle in sorted(set(old_entities) & set(new_entities)):
        a, b = old_entities[handle], new_entities[handle]
        polyline_pair = a.dxftype() in ('POLYLINE', 'LWPOLYLINE') and b.dxftype() in ('POLYLINE', 'LWPOLYLINE')
        if (a.dxftype() != b.dxftype() and not polyline_pair) or xdata(a) != xdata(b):
            findings.append(entry('entity:' + handle, 'identity-changed', 'blocked', 'CAD 图元类型或绑定已变化', None, handle))
            continue
        if a.dxftype() != 'INSERT':
            if not same_pid_entity(a, b, baseline.dxfversion, doc.dxfversion):
                if any(handle in info[0] for info in changed_routes.values()):
                    continue
                findings.append(entry('entity:' + handle, 'geometry-unsupported', 'blocked',
                                      'P&ID 管线、文字或图框已修改；当前不能可靠回写该变化', None, handle))
            continue
        oid = a.get_attrib_text('OID', default='')
        before = old_nodes.get(('node', oid))
        after, normalized = normalize_inherited_pid_attributes(before, new_nodes.get(('node', oid)))
        inherited_attribute_layers |= normalized
        if before == after:
            continue
        item = items.get(oid[4:]) if oid.startswith('pid:') else None
        delta = translated_node(before, after) if before and after else None
        if delta is not None and before['name'] == after['name'] and oid.startswith(('unit:', 'boundary:')):
            findings.append(entry('pid-node:' + oid + ':position', 'pid-node-position', 'review',
                                  '设备或边界位置变化；网页按原连接重新走线并带动关联对象',
                                  before['point'][:2], {'x': after['point'][0]/scale, 'y': -after['point'][1]}, ['accept', 'keep']))
            continue
        if delta is not None and oid.startswith('pid-util:'):
            uid = oid[len('pid-util:'):]
            if any(u['id'] == uid for u in snapshot['pid'].get('utilities', [])):
                findings.append(entry('pid-utility:' + uid + ':position', 'pid-utility-position', 'review',
                                      '公用工程边界位置变化；网页按原关联重新走线',
                                      before['point'][:2], {'x': after['point'][0], 'y': -after['point'][1]}, ['accept', 'keep']))
                continue
        if delta is not None and oid.startswith('pid-relief:'):
            uid = oid[len('pid-relief:'):]
            utility = next((u for u in snapshot['pid'].get('utilities', []) if u['id'] == uid and u.get('kind') == 'relief'), None)
            unit_id = 'unit:' + utility['unit_id'] if utility else None
            old_unit, new_unit = old_nodes.get(('node', unit_id)), new_nodes.get(('node', unit_id))
            new_unit, normalized = normalize_inherited_pid_attributes(old_unit, new_unit)
            inherited_attribute_layers |= normalized
            unit_delta = translated_node(old_unit, new_unit) if old_unit and new_unit else None
            if utility and unit_delta is not None:
                offset = {'x': after['point'][0] - new_unit['point'][0], 'y': -(after['point'][1] - new_unit['point'][1])}
                if all(math.isfinite(v) and abs(v) <= 1000 for v in offset.values()):
                    dependencies = ['pid-node:' + unit_id + ':position'] if not close(unit_delta, [0, 0]) else []
                    findings.append(entry('pid-relief:' + uid + ':offset', 'pid-relief-offset', 'review',
                                          '泄放阀位置变化；网页仍将其绑定原保护设备并重新绘制入口和出口',
                                          utility['valve_offset'], offset, ['accept', 'keep'], dependencies))
                    continue
        if delta is not None and item and not item.get('pfd_anchor') and not item.get('equipment_anchor'):
            findings.append(entry('pid-item:' + item['id'] + ':position', 'pid-item-position', 'review',
                                  '独立阀门或仪表的位置变化；原绑定和控制关系保持不变',
                                  before['point'][:2], {'x': after['point'][0], 'y': -after['point'][1]}, ['accept', 'keep']))
            continue
        if not item or not item.get('pfd_anchor') or item.get('position') or item.get('status') == 'rejected' or delta is None:
            findings.append(entry('node:' + oid, 'node-unsupported', 'blocked',
                                  '此对象的 CAD 修改尚不能可靠回写', before, after))
            continue
        center = (48, -50) if item['kind'] == 'valve' else (38, -32)
        position = [after['point'][0] + center[0], after['point'][1] + center[1]]
        edge_id = 'stream:' + item['stream_id']
        route = (changed_routes[edge_id][1] if edge_id in changed_routes
                 else [point(p) for p in rendered['anchor_routes'][item['stream_id']]])
        anchor, separation = project_control(route, position, item['kind'])
        if item['kind'] == 'valve' and separation > 2:
            findings.append(entry('control:' + item['id'] + ':off-pipe', 'control-unsupported', 'blocked',
                                  '阀门不在原关联管线上，无法安全回写', before, after))
            continue
        if anchor != item['pfd_anchor']:
            findings.append(entry('control:' + item['id'] + ':anchor', 'control-anchor', 'review',
                                  '管线对象位置变化；采纳后按原管线和控制关系重新绘制',
                                  item['pfd_anchor'], anchor, ['accept', 'keep'],
                                  ['pid-line:' + edge_id + ':bends'] if edge_id in changed_routes else []))
    if inherited_attribute_layers:
        findings.append(entry('pid-attribute-layer-normalization', 'attribute-layer-normalization', 'review',
                              'CAD 将部分图块属性放到设备图层；回写时保留网页原图层设置，请核对显示',
                              None, None, ['keep']))
    return {'drawing_id': drawing_id, 'base_version': version, 'file_sha256': hashlib.sha256(raw).hexdigest(),
            'items': findings, 'blocked': any(f['classification'] == 'blocked' for f in findings),
            'geometry_fidelity': {**GEOMETRY_FIDELITY, 'web_route': 'rendered-path'},
            'limitations': ['支持设备、边界、候选位置、部分正交折点和唯一空闲端口的连接候选；其他 CAD 更改将阻断',
                            '接管变更须逐项确认并重新审核，不推断工程设计']}


def compare_plot_sheets(baseline, edited, findings, snapshot=None):
    expected_text = {}
    if snapshot is not None:
        pid = snapshot.get('pid') or {}
        stations = {s['unit_id']: s for s in pid.get('pump_stations', [])}
        reserved = {str(o.get('tag') or '').upper() for o in
                    (*snapshot['case']['units'], *snapshot['case']['streams'], *pid.get('items', []),
                     *pid.get('utilities', []), *pid.get('interlocks', []))}
        reserved.update(t.upper() for station in stations.values() for t in station['tags'].values())
        for sheet in baseline.layouts:
            if not sheet.name.startswith('PLOT-PID-') or sheet.name not in edited.layouts:
                continue
            # Native save-as may renumber handles. Duplicate or missing bindings are ambiguous.
            entities = {}
            for text in edited.layouts.get(sheet.name).query('TEXT'):
                identity = tuple(xdata(text))
                if identity and identity[0] in ('STATION_TAG', 'INTERLOCK_CELL'):
                    entities[identity] = None if identity in entities else text
            for tag in sheet.query('TEXT'):
                identity = tuple(xdata(tag))
                current = entities.get(identity)
                if current is None or current.dxf.text == tag.dxf.text:
                    continue
                proposed = current.dxf.text.strip()
                if identity[0] == 'INTERLOCK_CELL' and len(identity) == 5:
                    if proposed not in ('X', '—') or proposed == tag.dxf.text:
                        continue
                    row, kind, uid, action = identity[1:]
                    effect = {'kind': kind, 'id': uid, 'action': action}
                    expected_text[(sheet.name, current.dxf.handle)] = tag.dxf.text
                    findings.append(entry('interlock:' + json.dumps(identity[1:], ensure_ascii=False, separators=(',', ':')),
                                          'interlock-effect', 'review',
                                          '联锁矩阵动作已修改，请审核该起因与最终元件的对应关系。',
                                          {'row_id': row, 'effect': effect, 'enabled': tag.dxf.text == 'X'},
                                          proposed == 'X', ['accept', 'keep']))
                    continue
                if len(identity) != 3 or identity[0] != 'STATION_TAG':
                    continue
                uid, part = identity[1:]
                old = stations[uid]['tags'][part]
                if (not re.fullmatch(r'[A-Za-z0-9][A-Za-z0-9._/-]{0,23}',proposed)
                        or (proposed.upper() != old.upper() and proposed.upper() in reserved)):
                    continue
                expected_text[(sheet.name, current.dxf.handle)] = old
                reserved.add(proposed.upper())
                findings.append(entry('station-tag:'+uid+':'+part,'station-tag','review',
                                      '泵组详图位号变化，采纳后同步该支路对象及索引。',
                                      {'unit_id':uid,'part':part,'tag':old}, proposed, ['accept','keep']))
    if plot_signature(baseline) != plot_signature(edited, expected_text):
        findings.append(entry('plot:layouts', 'paper-layout-change', 'review',
                              'CAD 纸空间有改动。保留版本数据，按采纳的模型变更重新排版。',
                              None, None, ['keep']))


def inspect(snapshot, drawing_id, version, raw, rendered=None, export_id=None):
    if isinstance(rendered, dict) and rendered.get('kind') == 'pid':
        return inspect_pid(snapshot, drawing_id, version, raw, rendered, export_id)
    require_supported_topology(snapshot, rendered is not None)
    if rendered is None:
        require_round_trip_support(snapshot)
    if len(raw) > MAX_BYTES:
        raise ValueError('DXF 文件超过 2 MB')
    try:
        doc = ezdxf.read(StringIO(raw.decode('utf-8-sig')))
    except Exception as exc:
        raise ValueError('无法解析 DXF；仅支持 UTF-8 文本 DXF') from exc
    generated = build(snapshot, drawing_id, version, rendered, export_id)
    serialized = StringIO()
    generated.write(serialized)
    baseline = ezdxf.read(StringIO(serialized.getvalue()))
    from dwg_verify import entity_signature
    old, _ = collect(baseline, comparable_angles=True)
    new, problems = collect(doc, comparable_angles=True)
    items, moves = [], {}
    compare_plot_sheets(baseline, doc, items)
    for index, problem in enumerate(problems):
        fatal = problem['type'] == 'duplicate-or-missing-id'
        items.append(entry('problem:' + str(index), problem['type'], 'blocked' if fatal else 'review',
                           '标识重复或缺失，不能确定对象身份' if fatal else '未识别的图元不会导入，保留服务器模型',
                           None, problem['detail'], [] if fatal else ['keep']))
    for name in [b.name for b in baseline.blocks if b.name in ('P0_UNIT_RECT', 'P0_UNIT_ELLIPSE', 'P0_BOUNDARY') or b.name.startswith(('PFD_UNIT_', 'PFD_CONTROL_'))]:
        original = list(baseline.blocks[name])
        edited = list(doc.blocks[name]) if name in doc.blocks else []
        if len(original) != len(edited) or any(entity_signature(a, baseline.dxfversion) != entity_signature(b, doc.dxfversion)
                                               for a, b in zip(original, edited)):
            items.append(entry('block:' + name, 'block-definition-changed', 'blocked', '图块定义改变，无法可靠解释对象', None, name))
    if 'ASPEN_ARIAL' in baseline.styles and style_signature(baseline, 'ASPEN_ARIAL') != style_signature(doc, 'ASPEN_ARIAL'):
        items.append(entry('style:ASPEN_ARIAL', 'text-style-changed', 'blocked', '客户图例文字样式改变，须重新核对图形', None, 'ASPEN_ARIAL'))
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
        elif kind == 'flow-arrow' and before != after:
            items.append(entry('flow-arrow:' + oid, 'flow-arrow-unsupported', 'review',
                               '流向箭头由物流连接生成，CAD 改动不能回写；请在 Web 中核对连接', before, after, ['keep']))
        elif kind in ('control-leader', 'control-signal') and before != after:
            items.append(entry(kind + ':' + oid, 'control-link-unsupported', 'review',
                               '引线或控制信号线由绑定关系生成，请在网页中编辑控制关系；此 CAD 改动不回写', before, after, ['keep']))
        elif kind == 'control-arrow' and before != after:
            items.append(entry(kind + ':' + oid, 'control-link-unsupported', 'review',
                               '控制信号箭头由关系生成，此 CAD 改动不回写', before, after, ['keep']))
        elif kind == 'stream-part' and before != after:
            items.append(entry('stream-part:' + oid, 'crossing-part-unsupported', 'review',
                               '跨线弧或断线的 CAD 修改暂不回写；请在网页调整对应物流', before, after, ['keep']))
        elif kind in ('note-line', 'note-text') and before != after:
            items.append(entry('note:' + oid, 'note-unsupported', 'review',
                               '图面文字或自由线条不能从 CAD 回写；请在 Web 中修改', before, after, ['keep']))
        elif kind in ('PFD_WEB_LABEL', 'PFD_WEB_LABEL_MASK') and before != after:
            items.append(entry('plot-label:' + kind + ':' + oid, 'annotation-unsupported', 'review',
                               '物流位号框、引线或文字外观在 CAD 中有改动。可在网页修改其位置。', before, after, ['keep']))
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
    bend_description = ('物流折点变化；请核对走线及关联设备和仪表' if rendered is not None else
                        '物流中间折点变化；网页将重新走线，显示形状可能与 CAD 不同，须逐项核对')
    bad_nodes = set()
    for stream_id, stream in stream_map.items():
        before, after = old.get(('line', stream_id)), new.get(('line', stream_id))
        nodes = [node_for(stream, 'from'), node_for(stream, 'to')]
        affected = [node for node in nodes if node in moves]
        if before and before.get('graphics', {}).get('invisible') and before != after:
            bad_nodes.update(affected)
            items.append(entry('line:' + stream_id + ':crossing', 'line-unsupported', 'review',
                               '含跨线弧或断线的物流暂不支持 CAD 回写，请在网页编辑', before, after, ['keep']))
            continue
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
                    items.append({**entry('line:' + stream_id + ':bends', 'line-bends', 'review', bend_description,
                                         bp[1:-1], ap[1:-1], ['accept', 'keep'], [conn_key] + deps),
                                  'line_geometry': {'baseline': bp, 'cad': ap}})
            else:
                items.append(entry('line:' + stream_id + ':endpoint', 'line-endpoint', 'review',
                                   'CAD 线端未能唯一匹配空闲端口；仅能保留服务器连接', bp, ap, ['keep']))
        elif bp[1:-1] != ap[1:-1]:
            deps = ['node:' + node + ':position' for node in sorted(set(affected))]
            items.append({**entry('line:' + stream_id + ':bends', 'line-bends', 'review', bend_description,
                                  bp[1:-1], ap[1:-1], ['accept', 'keep'], deps),
                          'line_geometry': {'baseline': bp, 'cad': ap}})
    for oid, delta in sorted(moves.items()):
        before, after = old[('node', oid)], new[('node', oid)]
        uncertain = oid in bad_nodes
        message = ('设备/边界移动且关联线端不一致；单独采纳位置保留服务器连接，重连须另行确认'
                   if uncertain else '设备/边界平移，关联物流线端随之移动且连接身份不变')
        items.append(entry('node:' + oid + ':position', 'node-position', 'review' if uncertain else 'auto', message,
                           before['point'][:2], after['point'][:2], ['accept', 'keep']))
    has_equipment_controls = any(item.get('equipment_anchor') and item.get('status') != 'rejected'
                                 for item in (snapshot.get('pid') or {}).get('items', []))
    equipment_controls = ({item['id']: item for item in layout(snapshot).get('controls', [])
                           if item.get('equipment_anchor')} if has_equipment_controls else {})
    for control in (snapshot.get('pid') or {}).get('items', []):
        if control.get('equipment_anchor') and control.get('status') != 'rejected':
            oid = control['id']
            unit_key = 'unit:' + control['equipment_anchor']['unit_id']
            before, after = old.get(('control', oid)), new.get(('control', oid))
            unit_delta = moves.get(unit_key, [0, 0])
            if not before or not after or (before == after and close(unit_delta, [0, 0])):
                continue
            placement = equipment_controls.get(oid, {}).get('equipment_placement')
            delta = translated_node(before, after)
            if (not placement or delta is None or before['binding'] != after['binding']
                    or before['name'] != after['name'] or unit_key in bad_nodes):
                items.append(entry('control:' + oid + ':unsupported', 'control-unsupported', 'review',
                                   '设备仪表或关联设备的 CAD 改动无法可靠识别；请在网页中调整', before, after, ['keep']))
                continue
            base = point(placement['base'])
            dx = round(after['point'][0] - base[0] - unit_delta[0], 2)
            dy = round(-(after['point'][1] - base[1] - unit_delta[1]), 2)
            if not all(math.isfinite(v) and abs(v) <= 1000 for v in (dx, dy)):
                items.append(entry('control:' + oid + ':unsupported', 'control-unsupported', 'review',
                                   '设备仪表偏移超出范围；请在网页中调整', before, after, ['keep']))
                continue
            anchor = {**control['equipment_anchor'], 'dx': dx, 'dy': dy}
            if anchor != control['equipment_anchor']:
                deps = ['node:' + unit_key + ':position'] if unit_key in moves else []
                items.append(entry('control:' + oid + ':equipment-anchor', 'equipment-control-anchor', 'review',
                                   '设备仪表位置变化，采纳后仍与原设备绑定；测点需复核',
                                   control['equipment_anchor'], anchor, ['accept', 'keep'], deps))
            continue
        if not control.get('pfd_anchor') or control.get('status') == 'rejected':
            continue
        oid, stream_id = control['id'], control['stream_id']
        before, after = old.get(('control', oid)), new.get(('control', oid))
        if not before or not after or before == after:
            continue
        delta = translated_node(before, after)
        old_line, new_line = old.get(('line', stream_id)), new.get(('line', stream_id))
        bend_key = 'line:' + stream_id + ':bends'
        bends = next((item for item in items if item['key'] == bend_key), None)
        changed_line = old_line != new_line
        safe_line = old_line and new_line and line_structure_ok(old_line, new_line)
        safe_line = safe_line and (not changed_line or bends is not None)
        if (delta is None or before['binding'] != after['binding'] or before['name'] != after['name']
                or not safe_line):
            items.append(entry('control:' + oid + ':unsupported', 'control-unsupported', 'review',
                               '阀门或仪表的图块、绑定或相关管线改动无法可靠识别；请在网页中编辑', before, after, ['keep']))
            continue
        route = new_line['points'] if changed_line or rendered is None else [point(p) for p in rendered['anchor_routes'][stream_id]]
        anchor, separation = project_control(route, after['point'][:2], control['kind'])
        if control['kind'] == 'valve' and separation > 2:
            items.append(entry('control:' + oid + ':unsupported', 'control-unsupported', 'review',
                               '阀门未落在关联管线上；请在网页中调整', before, after, ['keep']))
            continue
        items.append(entry('control:' + oid + ':anchor', 'control-anchor', 'review',
                           '阀门或仪表位置变化，采纳后仍与原物流绑定；请核对测点与控制关系',
                           control['pfd_anchor'], anchor, ['accept', 'keep'], [bend_key] if changed_line else []))
    blocked = any(i['classification'] == 'blocked' for i in items)
    return {'drawing_id': drawing_id, 'base_version': version, 'file_sha256': hashlib.sha256(raw).hexdigest(),
            'items': items, 'blocked': blocked,
            'geometry_fidelity': {**GEOMETRY_FIDELITY, **({'web_route': 'rendered-path'} if rendered is not None else {})},
            'limitations': ['仅提出唯一空闲端口重连候选；单独确认位置不修改服务器拓扑', '未验证真实 AutoCAD、DWG、工程拓扑或规范']}


def record_imported_change(target, field, value, digest):
    """Preserve first known value and record the reviewed DXF as the current source."""
    if target.get(field) == value:
        return
    previous = target.get('field_provenance', {}).get(field, {})
    original = previous.get('original_json', json.dumps(target.get(field), ensure_ascii=False, separators=(',', ':')))
    origin = previous.get('original_origin', previous.get('origin', 'unknown'))
    entry = {'origin': 'imported', 'source_reference': 'CAD sha256:' + digest,
             'original_json': original, 'original_origin': origin}
    original_reference = previous.get('original_source_reference', previous.get('source_reference'))
    if original_reference:
        entry['original_source_reference'] = original_reference
    target.setdefault('field_provenance', {})[field] = entry
    target[field] = value


def apply_decisions(snapshot, report, decisions, reviewer, reported_hash, rendered=None):
    """仅使用服务端重新计算的候选和客户端逐项决定生成新快照。"""
    require_supported_topology(snapshot, rendered is not None)
    if rendered is None:
        require_round_trip_support(snapshot)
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
    if any(i['type'] == 'pid-connection-change' and decisions[i['key']] == 'accept' for i in items):
        # Reconnecting can cause ELK to rearrange every previously automatic
        # position. Preserve the actual baseline layout before changing topology,
        # otherwise the accepted CAD route may connect to moved equipment.
        graph = layout(snapshot, 'pid')
        scale = graph.get('cad_pid_scale')
        if not isinstance(scale, (int, float)) or not math.isfinite(scale) or scale <= 0:
            raise ValueError('P&ID 坐标缩放信息无效')
        captured = rendered.get('nodes', {}) if isinstance(rendered, dict) else {}
        positions = result.setdefault('positions', {})
        for node in graph['nodes']:
            if node.get('data', {}).get('entityKind') not in ('unit', 'boundary'):
                continue
            pos = captured.get(node['id'])
            if (not isinstance(pos, dict) or not all(isinstance(pos.get(k), (int, float)) and
                    not isinstance(pos[k], bool) and math.isfinite(pos[k]) for k in ('x', 'y'))):
                raise ValueError('P&ID 导出基线缺少设备或边界位置，不能安全回写连接')
            positions.setdefault(node['id'], {'x': pos['x']/scale, 'y': pos['y']})
    # A moved endpoint invalidates previously exact P&ID routes. Accepted pipe
    # edits below can establish new exact routes against the moved geometry.
    if any(i['type'] in ('pid-node-position', 'pid-connection-change') and decisions[i['key']] == 'accept' for i in items):
        (result['case'].get('drawing_rules') or {}).pop('pid_cad_route_streams', None)
    for item in items:
        if decisions[item['key']] != 'accept':
            continue
        kind, key = item['type'], item['key']
        if kind == 'node-position':
            oid = key[len('node:'):-len(':position')]
            x, y = item['after']
            result['positions'][oid] = {'x': x, 'y': -y}
        elif kind == 'station-tag':
            uid, part = item['before']['unit_id'], item['before']['part']
            station = next(s for s in result['pid']['pump_stations'] if s['unit_id'] == uid)
            station['tags'][part] = item['after']
        elif kind == 'interlock-effect':
            before = item['before']
            row = next(r for r in result['pid']['interlocks'] if r['id'] == before['row_id'])
            effect = before['effect']
            if item['after']:
                row['effects'].append(copy.deepcopy(effect))
            else:
                row['effects'].remove(effect)
        elif kind == 'pid-node-position':
            oid = key[len('pid-node:'):-len(':position')]
            result['positions'][oid] = copy.deepcopy(item['after'])
        elif kind == 'pid-utility-position':
            oid = key[len('pid-utility:'):-len(':position')]
            target = next((obj for obj in (result.get('pid') or {}).get('utilities', []) if obj['id'] == oid), None)
            if target is None:
                raise ValueError('无法找到待更新的公用工程边界')
            target['position'] = copy.deepcopy(item['after'])
        elif kind == 'pid-relief-offset':
            oid = key[len('pid-relief:'):-len(':offset')]
            target = next((obj for obj in (result.get('pid') or {}).get('utilities', []) if obj['id'] == oid and obj.get('kind') == 'relief'), None)
            if target is None:
                raise ValueError('无法找到待更新的泄放候选')
            target['valve_offset'] = copy.deepcopy(item['after'])
        elif kind == 'pid-item-position':
            oid = key[len('pid-item:'):-len(':position')]
            target = next((obj for obj in (result.get('pid') or {}).get('items', []) if obj['id'] == oid), None)
            if target is None:
                raise ValueError('无法找到待更新的 P&ID 对象')
            target['position'] = copy.deepcopy(item['after'])
        elif kind == 'pid-line-bends':
            edge_id = key[len('pid-line:'):-len(':bends')]
            result['pid_routes'] = copy.deepcopy(result.get('pid_routes') or result.get('routes') or {})
            result['pid_routes'][edge_id] = copy.deepcopy(item['after'])
            selected = result['case'].setdefault('drawing_rules', {}).setdefault('pid_cad_route_streams', [])
            stream_id = edge_id[len('stream:'):]
            if stream_id not in selected:
                selected.append(stream_id)
        elif kind == 'line-bends':
            oid = key[len('line:'):-len(':bends')]
            result['routes']['stream:' + oid] = [{'x': x, 'y': -y} for x, y in item['after']]
            if rendered is not None:
                selected = result['case'].setdefault('drawing_rules', {}).setdefault('cad_route_streams', [])
                if oid not in selected:
                    selected.append(oid)
        elif kind == 'connection-change':
            semantic_changed = True
            oid = key[len('line:'):-len(':connection')]
            target = next((obj for obj in result['case']['streams'] if obj['id'] == oid), None)
            if target is None:
                raise ValueError('无法找到待更新的物流')
            record_imported_change(target, 'from', item['after']['from'], report['file_sha256'])
            record_imported_change(target, 'to', item['after']['to'], report['file_sha256'])
        elif kind == 'pid-connection-change':
            semantic_changed = True
            oid = key[len('pid-line:stream:'):-len(':connection')]
            target = next((obj for obj in result['case']['streams'] if obj['id'] == oid), None)
            if target is None:
                raise ValueError('无法找到待更新的物流')
            record_imported_change(target, 'from', item['after']['from'], report['file_sha256'])
            record_imported_change(target, 'to', item['after']['to'], report['file_sha256'])
        elif kind == 'control-anchor':
            oid = key[len('control:'):-len(':anchor')]
            target = next((obj for obj in (result.get('pid') or {}).get('items', []) if obj['id'] == oid), None)
            if target is None or not target.get('pfd_anchor'):
                raise ValueError('无法找到待更新的管线绑定对象')
            target['pfd_anchor'] = item['after']
            if target.get('status') == 'confirmed':
                target['status'] = 'needs-review'
                target['reviewer'] = None
        elif kind == 'equipment-control-anchor':
            oid = key[len('control:'):-len(':equipment-anchor')]
            target = next((obj for obj in (result.get('pid') or {}).get('items', []) if obj['id'] == oid), None)
            if target is None or not target.get('equipment_anchor'):
                raise ValueError('无法找到待更新的设备仪表')
            target['equipment_anchor'] = item['after']
            if target.get('status') == 'confirmed':
                target['status'] = 'needs-review'
                target['reviewer'] = None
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
        if 'pid_routes' in result:
            active['snapshot']['pid_routes'] = copy.deepcopy(result['pid_routes'])
    audit = {'file_sha256': report['file_sha256'], 'base_version': report['base_version'],
             'reviewer': reviewer.strip() or None, 'reviewer_authenticated': False,
             'items': [{**item, 'decision': decisions[item['key']]} for item in items]}
    return {'snapshot': result, 'audit': audit}


def main():
    req = json.load(sys.stdin)
    snapshot, drawing_id, version = req['snapshot'], req['drawing_id'], req['version']
    if req['operation'] in ('export', 'print-book', 'preview-book'):
        out = StringIO()
        rendered = req.get('rendered')
        is_pid = isinstance(rendered, dict) and rendered.get('kind') == 'pid'
        document = (build_pid(snapshot, drawing_id, version, rendered, req.get('export_id')) if is_pid
                    else build(snapshot, drawing_id, version, rendered, req.get('export_id')))
        if req['operation'] == 'preview-book':
            from cad_paper import PREFIX, plot_page_images
            sheets = {s['sheet']: s for s in document.aspen_sheets}
            if not sheets:
                raise ValueError('当前图面未生成可显示的 A1 分幅。')
            pages = []
            for name, encoded in plot_page_images(document):
                sheet = sheets[name]
                page = {'code': name.removeprefix(PREFIX), 'title': sheet['title'],
                        'process': 'window' in sheet, 'svg': encoded}
                if 'window' in sheet:
                    page.update(min_model_text_mm=sheet['min_model_text_mm'], cross_references=sheet['cross_references'])
                if 'edit_target' in sheet:
                    page['edit_target'] = sheet['edit_target']
                pages.append(page)
            json.dump({'pages': pages}, sys.stdout)
            return
        if req['operation'] == 'print-book':
            from cad_paper import printable_book
            html = printable_book(document, snapshot['case']['title'])
            json.dump({'base64':base64.b64encode(html.encode()).decode('ascii'),'extension':'html',
                       'drawing_id':drawing_id,'version':version,'sheets':len(document.aspen_sheets)},sys.stdout)
            return
        document.write(out)
        raw = out.getvalue().encode('utf-8')
        if len(raw) > MAX_BYTES:
            raise ValueError('导出文件超过 2 MB')
        result = {'base64': base64.b64encode(raw).decode('ascii'), 'drawing_id': drawing_id, 'version': version,
                  'insert_owners': insert_owners(ezdxf.read(StringIO(out.getvalue()))),
                  'geometry_fidelity': {**GEOMETRY_FIDELITY,
                                        **({'web_route': 'rendered-path', 'controls': 'pid-candidates', 'line_check': 'not-performed',
                                            'edge_labels': 'measured-web-geometry' if 'labels' in rendered else 'approximate',
                                            'message': ('P&ID 候选导出；管线文字和编号框采用网页测量位置，字体和设备文字仍须在 CAD 核对。'
                                                        if 'labels' in rendered else
                                                        'P&ID 候选导出；管线文字位置为近似结果，须在 CAD 核对。')} if is_pid else
                                           {'web_route': 'rendered-path', 'controls': 'captured-on-rendered-path',
                                            'edge_labels': 'measured-web-geometry' if 'labels' in rendered else 'approximate',
                                            'message': '物流和控制线采用网页实际路线。物流名称、工况及编号框的测量状态见导出记录。'} if req.get('rendered') is not None else {}),
                                        'plot_sheets': document.aspen_sheets,
                                        'label_conflicts': document.aspen_label_warnings,
                                        'label_check_limited': document.aspen_label_check_limited,
                                        'line_equipment_conflicts': document.aspen_line_equipment_conflicts,
                                        'line_equipment_total': document.aspen_line_equipment_total,
                                        'line_crossings': document.aspen_line_crossings,
                                        'line_crossing_total': document.aspen_line_crossing_total}}
    elif req['operation'] in ('inspect', 'apply', 'baseline', 'restore-dwg'):
        try:
            raw = base64.b64decode(req['base64'], validate=True)
        except Exception as exc:
            raise ValueError('DXF 数据编码无效') from exc
        if len(raw) > MAX_BYTES:
            raise ValueError('DXF 文件超过 2 MB')
        if req['operation'] == 'restore-dwg':
            try:
                document = ezdxf.read(StringIO(raw.decode('utf-8-sig')))
            except Exception as exc:
                raise ValueError('无法读取 DWG 转换后的 DXF') from exc
            xdata_by_handle = req.get('entity_xdata')
            entities = {e.dxf.handle: e for e in document.modelspace()}
            if not isinstance(xdata_by_handle, dict) or set(entities) != set(xdata_by_handle):
                raise ValueError('DWG 转换后图元身份不完整')
            if APP not in document.appids:
                document.appids.new(APP)
            for handle, entity in entities.items():
                values = xdata_by_handle[handle]
                if (not isinstance(values, list) or len(values) > 32
                        or any(not isinstance(v, str) or len(v) > 1000 for v in values)):
                    raise ValueError('DWG 绑定信息无效')
                present = xdata(entity)
                if present and present != values:
                    raise ValueError('DWG 绑定信息与转换结果不一致')
                if values and not present:
                    entity.set_xdata(APP, [(1000, value) for value in values])
            out = StringIO(); document.write(out)
            projected = out.getvalue().encode('utf-8')
            if len(projected) > MAX_BYTES:
                raise ValueError('DWG 转换结果超过 2 MB')
            result = {'base64': base64.b64encode(projected).decode('ascii')}
        elif req['operation'] == 'baseline':
            try:
                document = ezdxf.read(StringIO(raw.decode('utf-8-sig')))
            except Exception as exc:
                raise ValueError('无法解析 DXF；仅支持 UTF-8 文本 DXF') from exc
            metas = [xdata(entity) for entity in document.modelspace() if entity.dxftype() == 'POINT' and xdata(entity)[:1] == ['META']]
            if len(metas) != 1 or len(metas[0]) not in (4, 5) or metas[0][1:3] != [drawing_id, str(version)]:
                raise ValueError('DXF 基线身份不匹配')
            marker = metas[0][4] if len(metas[0]) == 5 else None
            if marker is not None and not re.fullmatch(r'rendered-baseline:[a-f0-9-]{36}', marker):
                raise ValueError('DXF 网页路线基线标识无效')
            result = {'export_id': marker.split(':', 1)[1] if marker else None}
        else:
            rendered, export_id = req.get('rendered'), req.get('export_id')
            report = inspect(snapshot, drawing_id, version, raw, rendered, export_id)
            original_sha256 = req.get('original_sha256')
            if original_sha256:
                if not isinstance(original_sha256, str) or not re.fullmatch(r'[a-f0-9]{64}', original_sha256):
                    raise ValueError('原始 DWG 文件指纹无效')
                report['file_sha256'] = original_sha256
            result = (report if req['operation'] == 'inspect' else
                      apply_decisions(snapshot, report, req.get('decisions'), req.get('reviewer', ''), req.get('file_sha256'), rendered))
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
