"""Validate an X6 geometry snapshot and run the pinned Equinor layout checker."""
import json
import math
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'vendor' / 'neqsim'))
from pfd_layout_check import check_spec, point_seg_dist, seg_inside_rect_len, seg_intersection

JUNCTION_FINDING_LIMIT = 200
JUNCTION_COMPARISON_LIMIT = 1000000
ANNOTATION_COMPARISON_LIMIT = 250000
ANNOTATION_FINDING_LIMIT = 200
LABEL_ASSOCIATION_FINDING_LIMIT = 200
UNIT_PORT_COMPARISON_LIMIT = 250000
UNIT_PORT_FINDING_LIMIT = 200
# 绑定管线的阀门/仪表是小图形，紧靠设备和管线属正常画法；设备级 min_box_gap_frac 对它们过严。
CONTROL_BOX_GAP_FRAC = 0.004


def numbers(value, length):
    return (isinstance(value, list) and len(value) == length and
            all(isinstance(v, (int, float)) and not isinstance(v, bool) and
                math.isfinite(v) and abs(v) < 100000 for v in value))


def validate(spec):
    if not isinstance(spec, dict):
        raise ValueError('图形数据无效')
    canvas = spec.get('canvas', {})
    if not isinstance(canvas, dict) or not numbers([canvas.get('width'), canvas.get('height')], 2) or min(canvas['width'], canvas['height']) <= 0:
        raise ValueError('画布尺寸无效')
    if 'intended_width_mm' in canvas and (not numbers([canvas['intended_width_mm']], 1) or not 10 <= canvas['intended_width_mm'] <= 5000):
        raise ValueError('预计出图内容宽度须在 10 至 5000 mm 之间')
    if 'intended_height_mm' in canvas and (not numbers([canvas['intended_height_mm']], 1) or not 10 <= canvas['intended_height_mm'] <= 5000):
        raise ValueError('预计出图内容高度须在 10 至 5000 mm 之间')
    spec_annotations = spec.get('annotations', [])
    if not isinstance(spec_annotations, list) or len(spec_annotations) > 200:
        raise ValueError('自由线条数量超出检查范围')
    for key, limit in [('nodes', 100), ('edges', 150), ('labels', 500)]:
        if not isinstance(spec.get(key), list) or len(spec[key]) > limit:
            raise ValueError('图元数量超出检查范围')
    for node in spec['nodes']:
        if not isinstance(node, dict) or not isinstance(node.get('id'), str) or not numbers(node.get('bbox'), 4):
            raise ValueError('设备几何无效')
    for edge in spec['edges']:
        if (not isinstance(edge, dict) or not isinstance(edge.get('id'), str) or
                not isinstance(edge.get('points'), list) or not 2 <= len(edge['points']) <= 300 or
                not all(numbers(p, 2) for p in edge['points'])):
            raise ValueError('管线几何无效')
    edge_ids = {edge['id'] for edge in spec['edges']}
    node_ids = {node['id'] for node in spec['nodes']}
    for node in spec['nodes']:
        if 'pipe_center' in node and not numbers(node['pipe_center'],2):
            raise ValueError('阀门管轴坐标无效')
        if node.get('kind') in ('pfd-valve', 'pfd-instrument'):
            stream, unit = node.get('bound_stream'), node.get('bound_unit')
            if ((stream is not None) == (unit is not None) or
                    (stream is not None and stream not in edge_ids) or
                    (unit is not None and (node['kind'] != 'pfd-instrument' or unit not in node_ids or unit == node['id']))):
                raise ValueError('控制对象未绑定有效的物流或设备')
    for key, limit in [('control_leads', 100), ('control_signals', 150)]:
        entries = spec.get(key, [])
        if not isinstance(entries, list) or len(entries) > limit:
            raise ValueError('控制对象连线数量超出检查范围')
        for entry in entries:
            if (not isinstance(entry, dict) or not isinstance(entry.get('id'), str) or
                    not isinstance(entry.get('points'), list) or not 2 <= len(entry['points']) <= 300 or
                    not all(numbers(point, 2) for point in entry['points'])):
                raise ValueError('控制对象连线几何无效')
    for annotation in spec_annotations:
        if (not isinstance(annotation, dict) or not isinstance(annotation.get('id'), str) or
                not isinstance(annotation.get('points'), list) or not 2 <= len(annotation['points']) <= 300 or
                not all(numbers(p, 2) for p in annotation['points'])):
            raise ValueError('自由线条几何无效')
    port_leads = spec.get('port_leads', [])
    if not isinstance(port_leads, list) or len(port_leads) > 600:
        raise ValueError('端口引线数量超出检查范围')
    node_ids = {node['id'] for node in spec['nodes']}
    for lead in port_leads:
        if (not isinstance(lead, dict) or lead.get('owner') not in node_ids or
                not isinstance(lead.get('points'), list) or not 2 <= len(lead['points']) <= 20 or
                not all(numbers(point, 2) for point in lead['points'])):
            raise ValueError('端口引线几何无效')
    if sum(len(edge['points']) for edge in spec['edges'] + spec_annotations) > 1500:
        raise ValueError('线路折点超出检查范围')
    for label in spec['labels']:
        if not isinstance(label, dict) or not numbers(label.get('bbox'), 4):
            raise ValueError('标注几何无效')
        if 'edge_owner' in label and (not isinstance(label['edge_owner'], str) or
                                      not any(edge['id'] == label['edge_owner'] for edge in spec['edges'])):
            raise ValueError('物流标注所属线路无效')
        if 'node_role' in label and (label['node_role'] != 'unit_name' or label.get('owner') not in node_ids):
            raise ValueError('设备名称所属对象无效')


def flag_unit_name_port_contacts(report, clean):
    """Check supplied symbol leads; this is geometry, not port semantics."""
    by_owner = {}
    for lead in clean['port_leads']:
        by_owner.setdefault(lead['owner'], []).append(lead)
    comparisons = 0
    emitted = 0

    def incomplete():
        report.add('UNIT_NAME_PORT_CHECK_INCOMPLETE', 'ERROR', '设备名称与端口引线检查超出处理上限',
                   '拆分图页或减少图元后重新检查。')

    for index, label in enumerate(clean['labels']):
        if label.get('node_role') != 'unit_name':
            continue
        for lead in by_owner.get(label.get('owner'), []):
            hit = False
            for a, b in zip(lead['points'], lead['points'][1:]):
                comparisons += 1
                if comparisons > UNIT_PORT_COMPARISON_LIMIT:
                    incomplete()
                    return False
                if seg_inside_rect_len(a, b, label['bbox']) > 0.1:
                    hit = True
                    break
            if hit:
                if emitted >= UNIT_PORT_FINDING_LIMIT:
                    incomplete()
                    return False
                report.add('UNIT_NAME_PORT_LINE', 'ERROR', '设备名称与自身端口引线重叠',
                           '调整文字或图面位置，并核对名称归属和端口。',
                           [f'label{index}', lead['owner']], None)
                emitted += 1
                break
    return True


def flag_ambiguous_stream_labels(report, clean):
    """A closer unrelated line can make a label misleading; geometry alone is not proof."""
    edges = {edge['id']: edge for edge in clean['edges']}
    emitted = 0
    for index, label in enumerate(clean['labels']):
        owner = label.get('edge_owner')
        if owner not in edges:
            continue
        x, y, width, height = label['bbox']
        center = [x + width / 2, y + height / 2]

        def distance(edge):
            return min(point_seg_dist(center, a, b)[0]
                       for a, b in zip(edge['points'], edge['points'][1:]))

        own_distance = distance(edges[owner])
        others = [(distance(edge), edge_id) for edge_id, edge in edges.items() if edge_id != owner]
        if not others:
            continue
        nearest_distance, nearest_id = min(others)
        if nearest_distance <= 50 and own_distance - nearest_distance >= 12:
            if emitted >= LABEL_ASSOCIATION_FINDING_LIMIT:
                report.add('LABEL_ASSOCIATION_CHECK_INCOMPLETE', 'ERROR',
                           '物流名称归属提示超过处理上限，结果未完整列出',
                           '拆分图页或调整名称后重新检查。')
                return
            report.add('LABEL_WRONG_LINE_PROXIMITY', 'WARN',
                       '物流名称更靠近其他线路，可能误读归属',
                       '检查名称与物流编号、线路的对应关系，必要时调整标注或走线。',
                       [f'label{index}', owner, nearest_id], center)
            emitted += 1


def flag_unrelated_box_crossings(report, clean):
    """补充检查不同对象包围框；保持为提示，因为符号可能不占满包围框。"""
    reported = {tuple(finding.get('objects', [])) for finding in report.findings
                if finding.get('code') == 'LINE_THROUGH_BOX'}
    for edge in clean['edges']:
        points = edge['points']
        for node in clean['nodes']:
            if node.get('kind') == 'pfd-valve' and node.get('bound_stream') == edge['id'] and control_on_pipe(node, edge):
                continue
            if node.get('kind') in {'boundary', 'connector'} or node['id'] in (edge.get('from'), edge.get('to')):
                continue
            if (edge['id'], node['id']) in reported:
                continue
            x, y, width, height = node['bbox']
            if width <= 0 or height <= 0:
                continue
            inset = min(1.0, width * 0.05, height * 0.05)
            interior = [x + inset, y + inset, width - 2 * inset, height - 2 * inset]
            length = sum(seg_inside_rect_len(a, b, interior) for a, b in zip(points, points[1:]))
            if length > max(2.0, min(width, height) * 0.02):
                report.add('LINE_THROUGH_NODE_BOUNDS', 'WARN',
                           '管线进入其他设备的包围框，需目视核对',
                           '检查设备实际轮廓和管线；必要时移动设备或调整管线。',
                           [edge['id'], node['id']])


def control_on_pipe(node, edge):
    x, y, width, height = node['bbox']
    center = node.get('pipe_center') or [x + width / 2, y + height / 2]
    if not (x-1.5<=center[0]<=x+width+1.5 and y-1.5<=center[1]<=y+height+1.5):
        return False
    return min((point_seg_dist(center, a, b)[0] for a, b in zip(edge['points'], edge['points'][1:])), default=float('inf')) <= 1.5


def rect_gap(a, b):
    ax, ay, aw, ah = a
    bx, by, bw, bh = b
    dx = max(bx - (ax + aw), ax - (bx + bw), 0)
    dy = max(by - (ay + ah), ay - (by + bh), 0)
    return math.hypot(dx, dy)


def recalibrate_control_box_gaps(report, clean):
    """BOX_OVERLAP 仍按原样保留；只把含管线对象的 BOX_TOUCH 改按小图形阈值复核。"""
    nodes_by_id = {node['id']: node for node in clean['nodes']}
    control_ids = {node['id'] for node in clean['nodes']
                   if node.get('kind') in ('pfd-valve', 'pfd-instrument')}
    if not control_ids:
        return
    min_gap = CONTROL_BOX_GAP_FRAC * math.hypot(clean['canvas']['width'], clean['canvas']['height'])
    kept = []
    for finding in report.findings:
        objects = finding.get('objects', [])
        if (finding.get('code') != 'BOX_TOUCH' or len(objects) != 2
                or not any(obj in control_ids for obj in objects)):
            kept.append(finding)
            continue
        pair = [nodes_by_id.get(obj) for obj in objects]
        if None in pair:
            continue
        gap = rect_gap(pair[0]['bbox'], pair[1]['bbox'])
        if gap < min_gap:
            kept.append({**finding,
                         'message': "Boxes '%s' and '%s' touch or are only %.1f units apart (min %.1f)"
                                    % (objects[0], objects[1], gap, min_gap),
                         'fix': 'Increase the spacing between the two boxes to at least %.1f units' % min_gap})
    report.findings = kept


def flag_control_geometry(report, clean):
    """Check object attachment geometry, not control or engineering correctness."""
    nodes = {n['id']: n for n in clean['nodes']}
    edges = {e['id']: e for e in clean['edges']}
    controls = [n for n in clean['nodes'] if n.get('kind') in ('pfd-valve', 'pfd-instrument')]
    for node in controls:
        if node.get('bound_unit'):
            unit = nodes[node['bound_unit']]
            leads = [lead for lead in clean['control_leads'] if lead.get('to') == node['id']]
            if len(leads) != 1 or leads[0].get('bound_unit') != unit['id']:
                report.add('CONTROL_LEAD_MISSING', 'ERROR', '仪表未关联设备测点',
                           '检查设备仪表的引线和设备绑定。', [node['id'], unit['id']])
            else:
                x, y = leads[0]['points'][0]
                left, top, width, height = unit['bbox']
                if not (left-2 <= x <= left+width+2 and top-2 <= y <= top+height+2):
                    report.add('CONTROL_LEAD_OFF_EQUIPMENT', 'ERROR', '仪表引线未落在关联设备范围',
                               '检查仪表设备绑定及引线位置。', [node['id'], unit['id'], leads[0]['id']])
            continue
        edge = edges[node['bound_stream']]
        if node['kind'] == 'pfd-valve' and not control_on_pipe(node, edge):
            report.add('CONTROL_OFF_PIPE', 'ERROR', '阀门中心未落在关联管线上',
                       '重新绑定并调整阀门位置。', [node['id'], edge['id']])
        if node['kind'] == 'pfd-instrument':
            leads = [lead for lead in clean['control_leads'] if lead.get('to') == node['id']]
            if len(leads) != 1 or leads[0].get('bound_stream') != edge['id']:
                report.add('CONTROL_LEAD_MISSING', 'ERROR', '仪表未连接到关联物流',
                           '检查仪表测点引线和管线绑定。', [node['id'], edge['id']])
            elif min((point_seg_dist(leads[0]['points'][0], a, b)[0]
                      for a, b in zip(edge['points'], edge['points'][1:])), default=float('inf')) > 1.5:
                report.add('CONTROL_LEAD_OFF_PIPE', 'ERROR', '仪表测点引线未接触关联管线',
                           '重新调整仪表和关联物流。', [node['id'], edge['id'], leads[0]['id']])
    for lead in clean['control_leads']:
        target = nodes.get(lead.get('to'))
        if not target or target['kind'] != 'pfd-instrument' or not touches(lead['points'][-1], target, lead=True):
            report.add('CONTROL_LEAD_MISSING', 'ERROR', '测点引线未接到仪表',
                       '请检查引线终点。', [lead['id']])
    for signal in clean['control_signals']:
        source, target = nodes.get(signal.get('from')), nodes.get(signal.get('to'))
        points = signal['points']
        if (not source or source['kind'] != 'pfd-instrument' or target not in controls or target['kind'] != 'pfd-valve' or
                source is target or signal.get('arrow_end') is not True or
                not touches(points[0], source) or not touches(points[-1], target) or
                not any(math.dist(a, b) > 0.1 for a, b in zip(points, points[1:]))):
            report.add('CONTROL_SIGNAL_INVALID', 'ERROR', '控制关系的起点、终点或方向不明确',
                       '检查控制关系起止对象及信号方向。', [signal['id']])
    return len(controls)


def touches(point, node, *, lead=False):
    left, top, width, height = node['bbox']
    dx, dy = abs(point[0]-left-width/2), abs(point[1]-top-height/2)
    if lead and node.get('bound_unit'):
        # Equipment leads end at the 30 px dial inside the 36 px hit box.
        return abs(math.hypot(dx, dy) - 15) <= 2
    # X6 still clips pipe leads and control signals to the rectangular hit box.
    return abs(max(dx-width/2, dy-height/2)) <= 2


def signal_contacts(report, clean):
    """Check the rendered polylines. Never infer a connection from a crossing."""
    obstacles = clean['edges'] + clean['control_leads'] + clean['port_leads'] + clean['annotations']
    boxes = clean['nodes'] + clean['labels']
    comparisons = 0
    for signal in clean['control_signals']:
        segments = list(zip(signal['points'], signal['points'][1:]))
        comparisons += len(segments) * (len(boxes) + sum(len(e['points'])-1 for e in obstacles))
        if comparisons > 1000000:
            report.add('CONTROL_CHECK_INCOMPLETE', 'ERROR', '控制信号几何检查超出上限',
                       '分幅后重新检查。', [signal['id']])
            return False
        ends = (signal.get('from'), signal.get('to'))
        hits = set()
        for box in boxes:
            if box.get('id') in ends and 'id' in box:
                continue
            if any(seg_inside_rect_len(a, b, box['bbox']) > 0.1 for a, b in segments):
                hits.add(box.get('id') or box.get('owner') or box.get('edge_owner') or '文字')
        for other in obstacles:
            for a, b in segments:
                for c, d in zip(other['points'], other['points'][1:]):
                    if seg_intersection(a, b, c, d):
                        hits.add(other.get('id') or other['owner'])
                        break
                    # Only a shared terminal point is allowed. An overlap also
                    # touches the interior of at least one of the two paths.
                    contacts = [p for p, x, y in ((a,c,d),(b,c,d),(c,a,b),(d,a,b))
                                if point_seg_dist(p, x, y)[0] < 0.1]
                    if not contacts:
                        continue
                    shared = [signal['points'][i] for i, eid in zip((0,-1), ends) if eid and
                              any(eid == other.get(key) and signal['points'][i] == other['points'][j]
                                  for j, key in ((0,'from'),(-1,'to')))]
                    if any(p not in shared for p in contacts):
                        hits.add(other.get('id') or other['owner'])
                        break
        if hits:
            report.add('CONTROL_SIGNAL_COLLISION', 'WARN', '控制信号与线条、文字或图形重叠或相交',
                       '调整信号路径及相邻标注。', [signal['id'], *sorted(hits)[:8]])
        obstacles.append(signal)
    return True


def frame_text(frame, field):
    value = frame.get(field, '')
    if not isinstance(value, str) or len(value) > 500:
        raise ValueError('图签字段无效')
    text = value.strip()
    return '' if text in ('待填写', '待定', '待补充', '-', '未知') else text


def flag_annotation_contacts(report, clean):
    """Report geometry only: a decorative stroke never becomes a process edge."""
    comparisons = 0
    emitted = 0

    def incomplete():
        report.add('ANNOTATION_CHECK_INCOMPLETE', 'ERROR',
                   '自由线条几何检查超过处理上限，结果未完整列出',
                   '拆分图页或简化线条后重新检查。')

    def contact(a, b, c, d):
        if seg_intersection(a, b, c, d) is not None:
            return True
        # Include exact endpoint touches and collinear overlap, without inferring a connection.
        return any(point_seg_dist(p, x, y)[0] <= 1e-6
                   for p, x, y in ((a, c, d), (b, c, d), (c, a, b), (d, a, b)))

    def overlapping_run(a, b, c, d):
        dx, dy = b[0] - a[0], b[1] - a[1]
        length = math.hypot(dx, dy)
        if length <= 1e-6:
            return False
        ux, uy = dx / length, dy / length
        if any(abs((p[0] - a[0]) * uy - (p[1] - a[1]) * ux) > 1e-6 for p in (c, d)):
            return False
        cpos, dpos = ((p[0] - a[0]) * ux + (p[1] - a[1]) * uy for p in (c, d))
        return min(length, max(cpos, dpos)) - max(0, min(cpos, dpos)) > 1e-6

    for annotation_index, annotation in enumerate(clean['annotations']):
        segments = list(zip(annotation['points'], annotation['points'][1:]))
        closed = annotation['points'][0] == annotation['points'][-1]
        self_contact = False
        for i, (a, b) in enumerate(segments):
            for j in range(i + 1, len(segments)):
                comparisons += 1
                if comparisons > ANNOTATION_COMPARISON_LIMIT:
                    incomplete()
                    return
                c, d = segments[j]
                adjacent = j == i + 1 or (closed and i == 0 and j == len(segments) - 1)
                # Adjacent segments normally share an endpoint. Only an actual
                # overlapping run, including at the closing point, is a concern.
                if (overlapping_run(a, b, c, d) if adjacent else contact(a, b, c, d)):
                    self_contact = True
                    break
            if self_contact:
                break
        if self_contact:
            if emitted >= ANNOTATION_FINDING_LIMIT:
                incomplete()
                return
            report.add('ANNOTATION_SELF_CONTACT', 'WARN', '自由线条自身接触',
                       '核对线条是否有意交叉或重合；相交不代表工艺连接。', [annotation['id']])
            emitted += 1
        for node in clean['nodes']:
            x, y, width, height = node['bbox']
            if width <= 0 or height <= 0:
                continue
            inset = min(1.0, width * 0.05, height * 0.05)
            rect = [x + inset, y + inset, width - 2 * inset, height - 2 * inset]
            hit = False
            inside_length = 0.0
            for a, b in segments:
                comparisons += 1
                if comparisons > ANNOTATION_COMPARISON_LIMIT:
                    incomplete()
                    return
                inside_length += seg_inside_rect_len(a, b, rect)
                if inside_length > 2.0:
                    hit = True
                    break
            if hit:
                if emitted >= ANNOTATION_FINDING_LIMIT:
                    incomplete()
                    return
                report.add('ANNOTATION_NODE_CONTACT', 'WARN', '自由线条进入对象包围框',
                           '核对实际轮廓和线条用途；不据此推断工艺连接。', [annotation['id'], node['id']])
                emitted += 1
        for edge in clean['edges']:
            hit = False
            for a, b in segments:
                for c, d in zip(edge['points'], edge['points'][1:]):
                    comparisons += 1
                    if comparisons > ANNOTATION_COMPARISON_LIMIT:
                        incomplete()
                        return
                    if contact(a, b, c, d):
                        hit = True
                        break
                if hit:
                    break
            if hit:
                if emitted >= ANNOTATION_FINDING_LIMIT:
                    incomplete()
                    return
                report.add('ANNOTATION_PIPE_CONTACT', 'WARN', '自由线条与物流接触',
                           '核对相交或重合；不得仅凭接触推断工艺连接。', [annotation['id'], edge['id']])
                emitted += 1
        for other in clean['annotations'][annotation_index + 1:]:
            hit = False
            for a, b in segments:
                for c, d in zip(other['points'], other['points'][1:]):
                    comparisons += 1
                    if comparisons > ANNOTATION_COMPARISON_LIMIT:
                        incomplete()
                        return
                    if contact(a, b, c, d):
                        hit = True
                        break
                if hit:
                    break
            if hit:
                if emitted >= ANNOTATION_FINDING_LIMIT:
                    incomplete()
                    return
                report.add('ANNOTATION_ANNOTATION_CONTACT', 'WARN', '自由线条相互接触',
                           '核对线条用途；相交或重合不代表工艺连接。', [annotation['id'], other['id']])
                emitted += 1
        for index, label in enumerate(clean['labels']):
            if label.get('annotation_owner') == annotation['id']:
                continue
            rect = label['bbox']
            if rect[2] <= 0 or rect[3] <= 0:
                continue
            inside_length = 0.0
            for a, b in segments:
                comparisons += 1
                if comparisons > ANNOTATION_COMPARISON_LIMIT:
                    incomplete()
                    return
                inside_length += seg_inside_rect_len(a, b, rect)
                if inside_length > 2.0:
                    break
            if inside_length > 2.0:
                if emitted >= ANNOTATION_FINDING_LIMIT:
                    incomplete()
                    return
                report.add('ANNOTATION_LABEL_CONTACT', 'WARN', '自由线条进入文字包围框',
                           '核对文字与线条是否遮挡；包围框接触可能是有意安排。', [annotation['id'], f'label{index}'])
                emitted += 1


def flag_incomplete_junctions(report, clean):
    """Only use explicitly declared edge endpoints; geometry never creates a connection."""
    for node in (n for n in clean['nodes'] if n.get('kind') == 'junction'):
        incoming = [edge['id'] for edge in clean['edges'] if edge.get('to') == node['id']]
        outgoing = [edge['id'] for edge in clean['edges'] if edge.get('from') == node['id']]
        if not incoming and not outgoing:
            report.add('JUNCTION_UNCONNECTED', 'ERROR', '连接点没有显式连接物流',
                       '根据明确工艺数据连接或删除该连接点，不得仅凭线路相交推断连接。', [node['id']])
        elif not incoming or not outgoing:
            report.add('JUNCTION_MISSING_DIRECTION', 'ERROR', '连接点缺少进入或流出物流',
                       '核对明确的入口、出口及工艺依据；数据不全时保持待定。', [node['id']])


def flag_unrelated_junction_crossings(report, clean):
    """Upstream suppresses crossings near junctions regardless of actual edge membership."""
    diagonal = math.hypot(clean['canvas']['width'], clean['canvas']['height'])
    tolerance = max(1e-6, 0.002 * diagonal)
    junction_tolerance = 3 * max(2 * tolerance, 0.006 * diagonal)
    emitted = 0
    comparisons = 0

    def incomplete():
        report.add('JUNCTION_CHECK_INCOMPLETE', 'ERROR',
                   '连接点附近的检查超过处理上限，结果未完整列出',
                   '拆分图页或简化线路后重新检查；不能据此认定布局通过。')

    def collinear_overlap(a, b, c, d, center, marker_radius, both_connected):
        dx, dy = b[0] - a[0], b[1] - a[1]
        length = math.hypot(dx, dy)
        if length < 1e-9:
            return None
        ux, uy = dx / length, dy / length
        # Use a tight geometric tolerance; nearby parallel lines are not merged.
        if max(abs((p[0] - a[0]) * uy - (p[1] - a[1]) * ux) for p in (c, d)) > 1e-6:
            return None
        cpos = (c[0] - a[0]) * ux + (c[1] - a[1]) * uy
        dpos = (d[0] - a[0]) * ux + (d[1] - a[1]) * uy
        low, high = max(0, min(cpos, dpos)), min(length, max(cpos, dpos))
        if high - low <= 3 * tolerance:
            return None
        start, end = (a[0] + low * ux, a[1] + low * uy), (a[0] + high * ux, a[1] + high * uy)
        if point_seg_dist(center, start, end)[0] > junction_tolerance:
            return None
        if both_connected and max(math.dist(center, start), math.dist(center, end)) <= marker_radius:
            return None
        return ((start[0] + end[0]) / 2, (start[1] + end[1]) / 2)

    for node in (n for n in clean['nodes'] if n.get('kind') == 'junction'):
        x, y, width, height = node['bbox']
        center = (x + width / 2, y + height / 2)
        marker_radius = max(width, height) / 2 + 2
        nearby = []
        for edge in clean['edges']:
            for side, point in (('from', edge['points'][0]), ('to', edge['points'][-1])):
                if edge.get(side) == node['id'] and math.dist(point, center) > marker_radius:
                    if emitted >= JUNCTION_FINDING_LIMIT:
                        incomplete()
                        return
                    report.add('JUNCTION_ENDPOINT_MISMATCH', 'ERROR',
                               '声明连接点的物流端点未落在连接点图元上',
                               '修正管线端点，并核对工艺连接与图面一致。',
                               [node['id'], edge['id']], point)
                    emitted += 1
            segments = [(a, b) for a, b in zip(edge['points'], edge['points'][1:])
                        if point_seg_dist(center, a, b)[0] <= junction_tolerance]
            if not segments:
                continue
            connected = node['id'] in (edge.get('from'), edge.get('to'))
            nearby.append((edge, segments, connected))
            if not connected and any(point_seg_dist(center, a, b)[0] <= marker_radius for a, b in segments):
                if emitted >= JUNCTION_FINDING_LIMIT:
                    incomplete()
                    return
                report.add('JUNCTION_UNRELATED_CROSSING', 'ERROR',
                           '未连接的物流穿过连接点图元，图面可能误读为连接',
                           '移动无关物流或连接点；不得仅凭图面交叉推定工艺连接。',
                           [node['id'], edge['id']], center)
                emitted += 1
        for index, (first, first_segments, first_connected) in enumerate(nearby):
            for second, second_segments, second_connected in nearby[index + 1:]:
                crossing = None
                both_connected = first_connected and second_connected
                for a, b in first_segments:
                    for c, d in second_segments:
                        comparisons += 1
                        if comparisons > JUNCTION_COMPARISON_LIMIT:
                            incomplete()
                            return
                        point = seg_intersection(a, b, c, d)
                        if (point is not None and math.dist(point, center) <= junction_tolerance
                                and (not both_connected or math.dist(point, center) > marker_radius)):
                            crossing = point
                            break
                        crossing = collinear_overlap(a, b, c, d, center, marker_radius, both_connected)
                        if crossing is not None:
                            break
                    if crossing is not None:
                        break
                if crossing is not None:
                    if emitted >= JUNCTION_FINDING_LIMIT:
                        incomplete()
                        return
                    report.add('JUNCTION_UNRELATED_CROSSING', 'ERROR',
                               '连接点附近有另一处交叉或重叠，不能仅按距离视为已连接',
                               '调整线路并核对明确的端点关系。',
                               [node['id'], first['id'], second['id']], crossing)
                    emitted += 1


PID_GEOMETRY_CODES = {'BOX_OVERLAP', 'BOX_TOUCH', 'LABEL_LABEL', 'LABEL_BOX', 'LABEL_LINE',
                      'LINE_THROUGH_BOX', 'LINE_OVERLAP', 'CROSSING', 'OUTSIDE_CANVAS', 'TEXT_TOO_SMALL'}


def run(spec):
    validate(spec)
    kind = spec.get('kind', 'pfd')
    if kind not in ('pfd', 'pid'):
        raise ValueError('不支持的图种')
    # Never accept client-provided waivers or options; this is a layout check, not engineering approval.
    clean = {'name': '当前画布', 'kind': kind}
    source_canvas = spec['canvas']
    requested_width = source_canvas.get('intended_width_mm', 420)
    requested_height = source_canvas.get('intended_height_mm')
    effective_width = min(requested_width, requested_height * source_canvas['width'] / source_canvas['height']) if requested_height is not None else requested_width
    if not math.isfinite(effective_width) or effective_width <= 0:
        raise ValueError('等比缩放后的图面宽度无效')
    clean['canvas'] = {'width': source_canvas['width'], 'height': source_canvas['height'],
                       'unit': 'px', 'intended_width_mm': effective_width}
    clean['nodes'] = [{k: n[k] for k in ('id', 'kind', 'tag', 'bbox', 'bound_stream', 'bound_unit', 'pipe_center') if k in n} for n in spec['nodes']]
    for node in clean['nodes']:
        if node.get('kind') in ('pfd-valve', 'pfd-instrument'):
            node.update(allow_unconnected=True, no_tag=True)  # Checked as attachments below, not equipment endpoints.
    clean['edges'] = [{k: e[k] for k in ('id', 'from', 'to', 'points', 'arrow_end', 'stream') if k in e} for e in spec['edges']]
    clean['annotations'] = [{k: annotation[k] for k in ('id', 'points') if k in annotation}
                            for annotation in spec.get('annotations', [])]
    clean['labels'] = [{k: label[k] for k in ('text', 'bbox', 'font_size', 'kind', 'owner', 'annotation_owner', 'edge_owner', 'node_role') if k in label}
                       for label in spec['labels']]
    clean['port_leads'] = [{k: lead[k] for k in ('owner', 'points')} for lead in spec.get('port_leads', [])]
    clean['control_leads'] = [{k: edge[k] for k in ('id', 'to', 'bound_stream', 'bound_unit', 'points') if k in edge}
                              for edge in spec.get('control_leads', [])]
    clean['control_signals'] = [{k: edge[k] for k in ('id', 'from', 'to', 'points', 'arrow_end') if k in edge}
                                for edge in spec.get('control_signals', [])]
    if kind == 'pfd':
        frame = spec.get('frame', {})
        if not isinstance(frame, dict):
            raise ValueError('图签无效')
        clean['title'] = frame_text(frame, 'title')
        source, status = frame_text(frame, 'source'), frame_text(frame, 'status')
        clean['footer'] = f'{source} · {status}' if source and status else ''
    report = check_spec(clean)
    if kind == 'pid':
        # These schematic edges include annotations. Do not treat their style or
        # intersection as an asserted process/signal connection or flow direction.
        report.findings = [f for f in report.findings if f.get('code') in PID_GEOMETRY_CODES]
        edges_by_id = {edge['id']: edge for edge in clean['edges']}
        allowed = {(node['bound_stream'], node['id']) for node in clean['nodes']
                   if node.get('kind') == 'pfd-valve' and control_on_pipe(node, edges_by_id[node['bound_stream']])}
        report.findings = [finding for finding in report.findings
                           if not (finding.get('code') == 'LINE_THROUGH_BOX' and tuple(finding.get('objects', [])) in allowed)]
        recalibrate_control_box_gaps(report, clean)
        flag_unrelated_box_crossings(report, clean)
        result = report.to_dict()
        result['metrics'].update(requested_content_width_mm=requested_width, requested_content_height_mm=requested_height,
                                 effective_content_width_mm=effective_width)
        result.update(status='INCOMPLETE', score=None,
                      scope='仅检查有限的包围框、线段和文字几何；不检查拓扑、仪表回路、端口、线型、流向、图框或工程语义。')
        return result
    edges_by_id = {edge['id']: edge for edge in clean['edges']}
    allowed = {(node['bound_stream'], node['id']) for node in clean['nodes']
               if node.get('kind') == 'pfd-valve' and control_on_pipe(node, edges_by_id[node['bound_stream']])}
    report.findings = [finding for finding in report.findings
                       if not (finding.get('code') == 'LINE_THROUGH_BOX' and tuple(finding.get('objects', [])) in allowed)]
    recalibrate_control_box_gaps(report, clean)
    flag_unrelated_box_crossings(report, clean)
    flag_annotation_contacts(report, clean)
    flag_incomplete_junctions(report, clean)
    flag_unrelated_junction_crossings(report, clean)
    flag_ambiguous_stream_labels(report, clean)
    unit_port_complete = flag_unit_name_port_contacts(report, clean)
    control_count = flag_control_geometry(report, clean)
    checked = signal_contacts(report, clean)
    result = report.to_dict()
    result['metrics'].update(requested_content_width_mm=requested_width, requested_content_height_mm=requested_height,
                             effective_content_width_mm=effective_width, label_association_checked=True,
                             unit_port_labels_checked='port_leads' in spec,
                             unit_port_labels_complete='port_leads' in spec and unit_port_complete,
                             pfd_control_bindings_checked=control_count,
                             frame_title_present=bool(clean['title']), frame_footer_present=bool(clean['footer']),
                             control_signals=len(clean['control_signals']),
                             control_signal_crossings_checked=checked)
    result['scope'] = '检查图签字段是否填写、控制对象绑定及信号线几何。实际接管、测点与控制逻辑须工程审核。'
    return result


if __name__ == '__main__':
    try:
        print(json.dumps(run(json.load(sys.stdin)), ensure_ascii=False, allow_nan=False))
    except Exception:
        print(json.dumps({'error': '布局检查无法处理当前图形，请检查图元数量和坐标'}))
