"""验证逐项 DXF 审核、受控设备移动、依赖和保守的连接处理。"""
from io import StringIO
import base64
import copy
from pathlib import Path
import json
import math
import subprocess
import shutil
import sys
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parent.parent / 'scripts'))
import dxf_exchange as exchange
import dwg_verify
import ezdxf


class ExchangeTest(unittest.TestCase):
    def test_instrument_lead_seam_is_paired_at_the_intersection(self):
        from cad_paper import match_at
        lead = [('pid-lead:pressure', 10, 20, 110, 70)]
        self.assertIsNone(match_at(40, [], lead))
        self.assertEqual(match_at(40, [], lead, allow_diagonal_leads=True), [('pid-lead:pressure', 35, 1)])
        self.assertEqual(match_at(40, [], [('pid-lead:pressure', 110,70,10,20)], allow_diagonal_leads=True),
                         [('pid-lead:pressure', 35, -1)])
        self.assertIsNone(match_at(40, [], [('stream:feed', 10,20,110,70)], allow_diagonal_leads=True))
        self.assertIsNone(match_at(40, [(37,10,47,25)], lead, allow_diagonal_leads=True))

    def test_native_solid_hatch_repeated_origin_seed_and_changed_seed(self):
        doc = ezdxf.new()
        def symbol(seeds):
            e = doc.modelspace().add_hatch()
            e.paths.add_polyline_path([(0,0), (0,4), (8,0)], is_closed=True)
            if seeds:
                e.set_seed_points(seeds)
            return dwg_verify.entity_signature(e, doc.dxfversion)
        self.assertEqual(symbol([]), symbol([(0,0), (0,0)]))
        self.assertNotEqual(symbol([]), symbol([(0,0), (1,2)]))

    def test_matrix_cell_edited_after_native_handle_renumbering(self):
        def drawing(value, renumber=False):
            doc = ezdxf.new()
            doc.appids.new(exchange.APP)
            sheet = doc.layouts.new('PLOT-PID-004')
            if renumber:
                # Consume an unrelated handle without changing the plotted sheet.
                doc.modelspace().add_point((0, 0))
            cell = sheet.add_text(value, dxfattribs={'insert': (10, 10)})
            cell.set_xdata(exchange.APP, [(1000, s) for s in
                           ['INTERLOCK_CELL', 'level-low', 'pump', 'feed-pump', 'stop']])
            return doc
        base = drawing('X')
        findings = []
        exchange.compare_plot_sheets(base, drawing('—', True), findings,
                                     {'pid': {}, 'case': {'units': [], 'streams': []}})
        self.assertEqual([i['type'] for i in findings], ['interlock-effect'])
        self.assertEqual(findings[0]['before']['effect'], {'kind':'pump', 'id':'feed-pump', 'action':'stop'})
        self.assertIs(findings[0]['after'], False)
        self.assertEqual(findings[0]['actions'], ['accept','keep'])

    @classmethod
    def setUpClass(cls):
        case = json.loads(Path('fixtures/synthetic/fine-methanol-water.json').read_text())
        kinds = ['distillation-column', 'heat-exchanger', 'pump', 'vessel', 'other']
        cls.snapshot = {'case': case, 'symbols': [{'id': k, 'kind': k, 'name': k, 'shape': 'rect',
                                                  'color': '#ffffff', 'source': 'test'} for k in kinds],
                        'mapping': {k: k for k in kinds}, 'positions': {'unit:column-01': {'x': 310, 'y': 40}},
                        'routes': {}}

    def document(self):
        return exchange.build(self.snapshot, 'drawing-1', 1)

    def test_print_pages_isolate_line_and_fill_styles(self):
        import re
        import cad_paper
        import ezdxf
        from ezdxf.fonts import fonts

        doc = ezdxf.new()
        for index, layer in enumerate(('PID-UTILITY', 'PID-RELIEF'), 1):
            doc.layers.new(layer)
            paper = cad_paper.drawing_layout(doc, f'PLOT-PID-{index:03}')
            paper.add_lwpolyline([(20, 20), (50, 20), (50, 35)], dxfattribs={'layer': layer})
            paper.add_solid([(20, 40), (30, 40), (25, 45)])
        # This geometry test works with the installed fallback font on any OS.
        face = fonts.find_font_face(fonts.font_manager.fallback_font_name())
        with patch.object(fonts.font_manager, 'has_font', return_value=True), patch.object(fonts, 'find_font_face', return_value=face):
            book = cad_paper.printable_book(doc, 'Plot')
            native = list(cad_paper.plot_page_images(doc))
        self.assertEqual([name for name, _ in native], ['PLOT-PID-001', 'PLOT-PID-002'])
        self.assertEqual([data for _, data in native], re.findall(r'src="data:image/svg\+xml;base64,([^"]+)"', book))
        pages = [base64.b64decode(data).decode() for data in re.findall(r'src="data:image/svg\+xml;base64,([^"]+)"', book)]
        self.assertEqual(len(pages), 2)
        self.assertNotIn('<svg', book)
        self.assertIn('#0e795c', pages[0])
        self.assertIn('#985a16', pages[1])

    def test_plot_projected_angles_and_legend_are_checked(self):
        doc = self.document()
        ins = doc.modelspace().query('INSERT')[0]
        ins.dxf.rotation = -90
        old, _ = exchange.collect(doc, comparable_angles=True)
        ins.dxf.rotation = 270
        self.assertEqual(old, exchange.collect(doc, comparable_angles=True)[0])
        ins.dxf.rotation = 90
        self.assertNotEqual(old, exchange.collect(doc, comparable_angles=True)[0])
        import cad_paper
        sheets = cad_paper.add_plot_layouts(doc, self.snapshot, 1, exchange.xdata, 'PFD')
        self.assertEqual(sheets[0]['title'], '图例与符号')
        self.assertEqual(len(doc.layouts.get(sheets[0]['sheet']).query('INSERT')), sheets[0]['symbols'])
        sheet = doc.layouts.get(next(s['sheet'] for s in sheets if 'window' in s))
        before = cad_paper.plot_signature(doc)
        viewport = next(vp for vp in sheet.query('VIEWPORT') if vp.dxf.id != 1)
        viewport.dxf.view_height *= 1.1
        self.assertNotEqual(before, cad_paper.plot_signature(doc))

    def test_cross_page_cut_avoids_equipment_and_matches_both_ends(self):
        import cad_paper
        boxes = [(0,0,180,200),(1700,0,1880,200),(3500,0,3680,200)]
        segments = [('feed',180,100,1700,100),('product',1880,140,3500,140)]
        pages = cad_paper.partition(boxes,segments)
        self.assertGreater(len(pages),1)
        for left,right in zip(pages,pages[1:]):
            self.assertEqual(left['right'],right['left'])
            self.assertEqual(left['right_matches'],right['left_matches'])
            self.assertTrue(left['right_matches'])
            self.assertFalse(any(a<left['right']<c for a,_,c,_ in boxes))

    def test_inherited_attribute_layer_normalization_preserves_other_edits(self):
        original = {'layer': 'PFD-EQUIPMENT', 'attribs': [
            {'tag': 'OID', 'layer': '0'}, {'tag': 'NAME', 'layer': '0'}]}
        cad = copy.deepcopy(original)
        cad['attribs'][0]['layer'] = 'PFD-EQUIPMENT'
        cad['attribs'][1]['layer'] = 'OTHER'
        normalized, changed = exchange.normalize_inherited_pid_attributes(original, cad)
        self.assertTrue(changed)
        self.assertEqual(normalized['attribs'][0]['layer'], '0')
        self.assertEqual(normalized['attribs'][1]['layer'], 'OTHER')
        self.assertEqual(cad['attribs'][0]['layer'], 'PFD-EQUIPMENT')

    def test_cad_normalization_only_accepts_equivalent_polyline_and_aligned_text(self):
        doc = exchange.ezdxf.new('R2010')
        model = doc.modelspace()
        poly = model.add_polyline2d([(0, 0), (40, 20)])
        lightweight = model.add_lwpolyline([(0, 0), (40, 20)])
        self.assertTrue(exchange.same_pid_entity(poly, lightweight, doc.dxfversion, doc.dxfversion))
        lightweight[1] = (41, 20)
        self.assertFalse(exchange.same_pid_entity(poly, lightweight, doc.dxfversion, doc.dxfversion))
        before = model.add_text('PIC', dxfattribs={'height': 10}).set_placement((38, -20), align=exchange.TextEntityAlignment.MIDDLE_CENTER)
        after = before.copy()
        after.dxf.insert = (27, -25, 0)  # CAD recalculates this point for centered text.
        self.assertTrue(exchange.same_pid_entity(before, after, doc.dxfversion, doc.dxfversion))
        after.dxf.align_point = (39, -20, 0)
        self.assertFalse(exchange.same_pid_entity(before, after, doc.dxfversion, doc.dxfversion))

    def test_equipment_instrument_exports_on_equipment_and_tracks_move(self):
        snapshot = copy.deepcopy(self.snapshot)
        next(s for s in snapshot['symbols'] if s['id'] == 'distillation-column')['shape'] = 'pfd-column'
        tap = {'unit_id': 'column-01', 'side': 'right', 'fraction': .5, 'dx': 100, 'dy': 0}
        snapshot['pid'] = {'items': [{'id': 'li', 'kind': 'instrument', 'stream_id': 'feed', 'function': '设备液位测点',
                                    'status': 'proposed', 'position': None, 'equipment_anchor': tap}], 'signals': []}
        def positions(s):
            doc = exchange.build(s, 'drawing-1', 1, allow_crossings=True)
            ins = next(e for e in doc.modelspace().query('INSERT') if e.get_attrib_text('OID') == 'pfd-control:li')
            lead = next(e for e in doc.modelspace().query('LWPOLYLINE') if exchange.xdata(e)[:2] == ['LEADER', 'li'])
            return tuple(ins.dxf.insert)[:2], list(lead.get_points('xy'))[0]
        control, source = positions(snapshot)
        self.assertAlmostEqual(control[0] - source[0], 100)
        moved = copy.deepcopy(snapshot); moved['positions']['unit:column-01']['x'] += 40
        control2, source2 = positions(moved)
        self.assertAlmostEqual(control2[0] - control[0], 40)
        self.assertAlmostEqual(source2[0] - source[0], 40)
        with self.assertRaisesRegex(ValueError, '暂不支持差异回写'):
            exchange.require_round_trip_support(snapshot)
        manifest = self.captured(exchange.build(snapshot, 'drawing-1', 1, allow_crossings=True))
        export_id = '9eebfdde-97b3-464c-a373-b0a81ee3208f'
        doc = exchange.build(snapshot, 'drawing-1', 1, manifest, export_id)
        instrument = next(e for e in doc.modelspace().query('INSERT') if exchange.xdata(e)[:2] == ['CONTROL', 'li'])
        instrument.translate(20, -15, 0)
        out = StringIO(); doc.write(out)
        report = exchange.inspect(snapshot, 'drawing-1', 1, out.getvalue().encode(), manifest, export_id)
        change = next(item for item in report['items'] if item['type'] == 'equipment-control-anchor')
        self.assertEqual(change['after']['unit_id'], 'column-01')
        self.assertAlmostEqual(change['after']['dx'], 120)
        self.assertAlmostEqual(change['after']['dy'], 15)
        decisions = {item['key']: ('accept' if item['type'] == 'equipment-control-anchor' else 'keep') for item in report['items']}
        result = exchange.apply_decisions(snapshot, report, decisions, 'reviewer', report['file_sha256'], manifest)
        self.assertEqual(result['snapshot']['pid']['items'][0]['equipment_anchor'], change['after'])

    @staticmethod
    def captured(doc):
        objects, problems = exchange.collect(doc)
        assert not problems
        path = lambda points: ' '.join(('M' if i == 0 else 'L') + f' {x} {-y}' for i, (x, y) in enumerate(points))
        lines = {oid: value['points'] for (kind, oid), value in objects.items() if kind == 'line'}
        return {'version': 2, 'streams': {oid: path(points) for oid, points in lines.items()},
                'anchor_routes': {oid: [{'x': x, 'y': -y} for x, y in points] for oid, points in lines.items()},
                'controls': {oid: {'x': value['point'][0], 'y': -value['point'][1]}
                             for (kind, oid), value in objects.items() if kind == 'control'},
                'leads': {oid: path(value['points']) for (kind, oid), value in objects.items() if kind == 'control-leader'},
                'signals': {oid: path(value['points'][:3]) for (kind, oid), value in objects.items() if kind == 'control-signal'}}

    def test_rendered_routes_are_preserved_and_checked_against_saved_endpoints(self):
        manifest = self.captured(self.document())
        stream_id = next(iter(manifest['streams']))
        points = manifest['anchor_routes'][stream_id]
        points.insert(1, {'x': points[0]['x'] + 10, 'y': points[0]['y'] + 20})
        manifest['streams'][stream_id] = ' '.join(('M' if i == 0 else 'L') + f" {p['x']} {p['y']}" for i, p in enumerate(points))
        doc = exchange.build(self.snapshot, 'drawing-1', 1, manifest, '9eebfdde-97b3-464c-a373-b0a81ee3208f')
        objects, _ = exchange.collect(doc)
        self.assertEqual(objects['line', stream_id]['points'], [[p['x'], -p['y']] for p in points])
        bad = copy.deepcopy(manifest)
        bad['streams'][stream_id] += ' C 0 0 1 1 2 2'
        with self.assertRaisesRegex(ValueError, '端点|锚点路线'):
            exchange.build(self.snapshot, 'drawing-1', 1, bad)
        bad = copy.deepcopy(manifest)
        bad['streams'][stream_id] = 'M 99999 99999 L 99998 99998'
        with self.assertRaisesRegex(ValueError, '端点'):
            exchange.build(self.snapshot, 'drawing-1', 1, bad)

    def test_rendered_crossing_curves_export_exactly_and_do_not_silently_roundtrip(self):
        snapshot = copy.deepcopy(self.snapshot)
        manifest = self.captured(exchange.build(snapshot, 'drawing-1', 1))
        stream_id = next(key for key, pts in manifest['anchor_routes'].items()
                         if any(math.dist((a['x'], a['y']), (b['x'], b['y'])) > 40 for a, b in zip(pts, pts[1:])))
        pts = manifest['anchor_routes'][stream_id]
        index = next(i for i, (a, b) in enumerate(zip(pts, pts[1:])) if math.dist((a['x'], a['y']), (b['x'], b['y'])) > 40)
        segments = [f"M {pts[0]['x']} {pts[0]['y']}"]
        for i, (a, b) in enumerate(zip(pts, pts[1:])):
            if i == index:
                dx, dy = b['x']-a['x'], b['y']-a['y']; length = math.hypot(dx, dy)
                nx, ny = -5*dy/length, 5*dx/length
                segments.append(f"C {a['x']+dx/3+nx} {a['y']+dy/3+ny} {a['x']+2*dx/3+nx} {a['y']+2*dy/3+ny} {b['x']} {b['y']}")
            else:
                segments.append(f"L {b['x']} {b['y']}")
        manifest['streams'][stream_id] = ' '.join(segments)
        snapshot['case']['drawing_rules'] = {'crossing_style': 'jump'}
        export_id = '9eebfdde-97b3-464c-a373-b0a81ee3208f'
        doc = exchange.build(snapshot, 'drawing-1', 1, manifest, export_id)
        objects, problems = exchange.collect(doc)
        self.assertFalse(problems)
        self.assertEqual(objects['line', stream_id]['graphics']['invisible'], 1)
        self.assertTrue(any(kind == 'stream-part' and oid.startswith(stream_id + ':') for kind, oid in objects))
        out = StringIO(); doc.write(out)
        report = exchange.inspect(snapshot, 'drawing-1', 1, out.getvalue().encode(), manifest, export_id)
        self.assertEqual([], report['items'])
        if shutil.which('dotnet') and Path('scripts/dwg_converter/bin/Release/net8.0/AspenDwgConverter.dll').exists():
            encoded = base64.b64encode(out.getvalue().encode()).decode()
            source = exchange.ezdxf.read(StringIO(out.getvalue()))
            converted = subprocess.run(['dotnet', 'scripts/dwg_converter/bin/Release/net8.0/AspenDwgConverter.dll'],
                input=json.dumps({'base64': encoded, 'insert_owners': exchange.insert_owners(source)}),
                text=True, capture_output=True, timeout=30, check=True)
            data = json.loads(converted.stdout)
            self.assertNotIn('error', data)
            self.assertTrue(dwg_verify.verify(encoded, data['roundtrip_dxf'], data['entity_xdata'])['verified'])

    def test_rendered_crossing_gap_is_preserved_as_separate_visible_segments(self):
        snapshot = copy.deepcopy(self.snapshot)
        manifest = self.captured(exchange.build(snapshot, 'drawing-1', 1))
        stream_id = next(key for key, pts in manifest['anchor_routes'].items()
                         if any(math.dist((a['x'], a['y']), (b['x'], b['y'])) > 40 for a, b in zip(pts, pts[1:])))
        pts = manifest['anchor_routes'][stream_id]
        index = next(i for i, (a, b) in enumerate(zip(pts, pts[1:])) if math.dist((a['x'], a['y']), (b['x'], b['y'])) > 40)
        parts = [f"M {pts[0]['x']} {pts[0]['y']}"]
        for i, (a, b) in enumerate(zip(pts, pts[1:])):
            if i == index:
                dx, dy = b['x']-a['x'], b['y']-a['y']; length = math.hypot(dx, dy)
                x, y = (a['x']+b['x'])/2, (a['y']+b['y'])/2
                parts.append(f"L {x-4*dx/length} {y-4*dy/length} M {x+4*dx/length} {y+4*dy/length}")
            parts.append(f"L {b['x']} {b['y']}")
        manifest['streams'][stream_id] = ' '.join(parts)
        snapshot['case']['drawing_rules'] = {'crossing_style': 'gap'}
        doc = exchange.build(snapshot, 'drawing-1', 1, manifest, '9eebfdde-97b3-464c-a373-b0a81ee3208f')
        objects, problems = exchange.collect(doc)
        self.assertFalse(problems)
        self.assertGreaterEqual(sum(kind == 'stream-part' and oid.startswith(stream_id + ':') for kind, oid in objects), 2)
        out = StringIO(); doc.write(out)
        report = exchange.inspect(snapshot, 'drawing-1', 1, out.getvalue().encode(), manifest,
                                  '9eebfdde-97b3-464c-a373-b0a81ee3208f')
        self.assertEqual([], report['items'])

    def test_bound_valve_move_can_be_reviewed_and_preserves_stream_binding(self):
        snapshot = copy.deepcopy(self.snapshot)
        snapshot['pid'] = {'items': [
            {'id': 'v1', 'kind': 'valve', 'stream_id': 'feed', 'function': '进料阀', 'status': 'proposed',
             'pfd_anchor': {'distance': .7, 'offset': 0}}], 'signals': []}
        manifest = self.captured(exchange.build(snapshot, 'drawing-1', 1))
        export_id = '9eebfdde-97b3-464c-a373-b0a81ee3208f'
        doc = exchange.build(snapshot, 'drawing-1', 1, manifest, export_id)
        objects, _ = exchange.collect(doc)
        line = objects['line', 'feed']['points']
        control = next(e for e in doc.modelspace().query('INSERT') if exchange.xdata(e)[:2] == ['CONTROL', 'v1'])
        _, new_position, _ = exchange.anchored_point(line, .6, 0)
        old_position = objects['control', 'v1']['point']
        control.translate(new_position[0] - old_position[0], new_position[1] - old_position[1], 0)
        out = StringIO(); doc.write(out)
        report = exchange.inspect(snapshot, 'drawing-1', 1, out.getvalue().encode(), manifest, export_id)
        item = next(i for i in report['items'] if i['type'] == 'control-anchor')
        self.assertAlmostEqual(item['after']['distance'], .6, places=7)
        result = exchange.apply_decisions(snapshot, report, {i['key']: 'accept' for i in report['items']},
                                          'reviewer', report['file_sha256'], manifest)
        valve = result['snapshot']['pid']['items'][0]
        self.assertEqual(valve['stream_id'], 'feed')
        self.assertAlmostEqual(valve['pfd_anchor']['distance'], .6, places=7)

    def test_revised_line_keeps_valve_binding_and_uses_explicit_cad_vertices(self):
        snapshot = copy.deepcopy(self.snapshot)
        snapshot['pid'] = {'items': [{'id': 'v1', 'kind': 'valve', 'stream_id': 'feed', 'function': '进料阀',
                                      'status': 'proposed', 'pfd_anchor': {'distance': .7, 'offset': 0}}], 'signals': []}
        manifest = self.captured(exchange.build(snapshot, 'drawing-1', 1))
        export_id = '9eebfdde-97b3-464c-a373-b0a81ee3208f'
        doc = exchange.build(snapshot, 'drawing-1', 1, manifest, export_id)
        line = next(e for e in doc.modelspace().query('LWPOLYLINE') if exchange.xdata(e) == ['STREAM', 'feed'])
        a, b = list(line.get_points('xy'))[0], list(line.get_points('xy'))[-1]
        edited = [a, (a[0] + 25, a[1]), (a[0] + 25, a[1] + 40),
                  (b[0] - 25, a[1] + 40), (b[0] - 25, b[1]), b]
        line.set_points(edited, format='xy')
        out = StringIO(); doc.write(out)
        report = exchange.inspect(snapshot, 'drawing-1', 1, out.getvalue().encode(), manifest, export_id)
        self.assertEqual([i['type'] for i in report['items']], ['line-bends'])
        result = exchange.apply_decisions(snapshot, report, {report['items'][0]['key']: 'accept'}, 'reviewer',
                                          report['file_sha256'], manifest)['snapshot']
        self.assertEqual(result['case']['drawing_rules']['cad_route_streams'], ['feed'])
        self.assertEqual(result['routes']['stream:feed'], [{'x': x, 'y': -y} for x, y in edited[1:-1]])
        self.assertEqual(result['pid']['items'][0]['pfd_anchor'], {'distance': .7, 'offset': 0})

    def test_pid_export_includes_candidate_symbols_and_actual_paths(self):
        snapshot = copy.deepcopy(self.snapshot)
        snapshot['pid'] = {'items': [
            {'id': 'v1', 'kind': 'valve', 'stream_id': 'feed', 'function': '隔离阀候选', 'status': 'proposed'},
            {'id': 'i1', 'kind': 'instrument', 'stream_id': 'feed', 'function': '压力测点候选', 'status': 'proposed'}],
            'signals': [{'id': 's1', 'source_id': 'i1', 'target_id': 'v1', 'state': 'draft'}]}
        graph = exchange.layout(snapshot, 'pid')
        nodes = {n['id']: n for n in graph['nodes']}
        def end(terminal):
            if 'cell' not in terminal:
                return terminal['x'], terminal['y']
            node = nodes[terminal['cell']]
            port = next((p for p in node.get('ports', {}).get('items', []) if p['id'] == terminal.get('port')), None)
            if port:
                return node['x'] + port['args']['x'], node['y'] + port['args']['y']
            return node['x'] + node['width']/2, node['y'] + node['height']/2
        edges = {}
        for edge in graph['edges']:
            a, b = end(edge['source']), end(edge['target'])
            edges[edge['id']] = f'M {a[0]} {a[1]} L {b[0]} {b[1]}'
        manifest = {'version': 3, 'kind': 'pid', 'nodes': {k: {'x': n['x'], 'y': n['y']} for k, n in nodes.items()}, 'edges': edges}
        doc = exchange.build_pid(snapshot, 'drawing-1', 1, manifest, '9eebfdde-97b3-464c-a373-b0a81ee3208f')
        ids = {entity.get_attrib_text('OID') for entity in doc.modelspace().query('INSERT')}
        self.assertTrue({'pid:v1', 'pid:i1', 'pid:legend'} <= ids)
        exported = [exchange.xdata(e) for e in doc.modelspace() if exchange.xdata(e)[:1] == ['PID_PATH']]
        self.assertEqual({x[1] for x in exported}, set(edges))
        self.assertIn('signal:s1', {x[1] for x in exported})
        measured = copy.deepcopy(manifest)
        measured['labels'] = {}
        for edge in graph['edges']:
            measured['labels'][edge['id']] = [
                {'kind': 'text', 'text': str(attrs['text']).replace('\n', ' '),
                 'x': 150 + i * 50, 'y': 200, 'w': 45, 'h': 10}
                for i, attrs in enumerate(
                    attrs for label in edge.get('labels', [])
                    for key, attrs in label.get('attrs', {}).items()
                    if key in ('label', 'sub') and attrs.get('text'))]
        stream_edge = next(e for e in graph['edges'] if e['data']['entityKind'] == 'stream')
        measured['labels'][stream_edge['id']].extend([
            {'kind': 'rect', 'x': 170, 'y': 190, 'w': 90, 'h': 34, 'fill': True, 'stroke': True},
            {'kind': 'line', 'x1': 200, 'y1': 190, 'x2': 200, 'y2': 180}])
        measured_doc = exchange.build_pid(snapshot, 'drawing-1', 1, measured)
        self.assertIsNone(measured_doc.aspen_line_equipment_total)
        self.assertIsNone(measured_doc.aspen_line_crossing_total)
        captured = [e for e in measured_doc.modelspace() if exchange.xdata(e)[:1] == ['PID_WEB_LABEL']]
        self.assertTrue(any(e.dxftype() == 'LWPOLYLINE' for e in captured))
        self.assertTrue(any(e.dxftype() == 'LINE' for e in captured))
        text = next(e for e in captured if e.dxftype() == 'TEXT' and exchange.xdata(e)[1] == stream_edge['id'])
        self.assertAlmostEqual(text.dxf.align_point.x, 172.5)
        self.assertAlmostEqual(text.dxf.align_point.y, -205)
        bad_labels = copy.deepcopy(measured)
        bad_labels['labels'][stream_edge['id']][0]['text'] = '错误物流'
        with self.assertRaisesRegex(ValueError, '标注与保存版本不一致'):
            exchange.build_pid(snapshot, 'drawing-1', 1, bad_labels)
        bad = copy.deepcopy(manifest)
        bad['nodes']['pid:v1']['x'] += 100
        with self.assertRaisesRegex(ValueError, '位置'):
            exchange.build_pid(snapshot, 'drawing-1', 1, bad)

    def test_pid_frame_uses_saved_sheet_fields_and_surrounds_content(self):
        doc = exchange.ezdxf.new('R2010', setup=True)
        doc.appids.new(exchange.APP)
        doc.modelspace().add_line((100, -100), (900, -400))
        snapshot = {'drawing_book': {'active_id': 'p2', 'project': {'project_name': '甲醇水测试项目',
                     'project_number': 'P-001', 'company': '示例设计单位', 'discipline': '工艺'},
                    'sheets': [{'id': 'p1', 'kind': 'pfd'}, {'id': 'p2', 'kind': 'pid',
                    'title': '塔顶冷凝系统', 'drawing_number': 'PID-002', 'revision': 'A'}]}}
        self.assertEqual([], exchange.add_pid_frame(doc, snapshot))
        lines = [e for e in doc.modelspace().query('LWPOLYLINE') if exchange.xdata(e) == ['PID_SHEET', 'frame']]
        self.assertEqual(1, len(lines))
        points = list(lines[0].get_points('xy'))
        self.assertLess(min(p[0] for p in points), 100); self.assertGreater(max(p[0] for p in points), 900)
        self.assertLess(min(p[1] for p in points), -400); self.assertGreater(max(p[1] for p in points), -100)
        texts = {tuple(exchange.xdata(e)): e.dxf.text for e in doc.modelspace().query('TEXT') if exchange.xdata(e)}
        self.assertEqual('塔顶冷凝系统', texts['PID_SHEET_TEXT', 'title'])
        self.assertEqual('PID-002', texts['PID_SHEET_TEXT', 'value-图号'])
        self.assertEqual('2 / 2', texts['PID_SHEET_TEXT', 'value-图页'])
        self.assertEqual('待填写', texts['PID_SHEET_TEXT', 'value-业主'])
        self.assertEqual('P&ID · 草稿待工程审核', texts['PID_SHEET_TEXT', 'review-status'])

    def test_pid_export_validates_inline_items_against_actual_pipe(self):
        snapshot = copy.deepcopy(self.snapshot)
        snapshot['pid'] = {'items': [
            {'id': 'v1', 'kind': 'valve', 'stream_id': 'feed', 'function': '进料阀', 'status': 'proposed',
             'position': None, 'pfd_anchor': {'distance': .05, 'offset': 0}},
            {'id': 'i1', 'kind': 'instrument', 'stream_id': 'feed', 'function': '流量测点', 'status': 'proposed',
             'position': None, 'pfd_anchor': {'distance': .3, 'offset': -40}}], 'signals': []}
        graph = exchange.layout(snapshot, 'pid')
        nodes = {n['id']: n for n in graph['nodes']}
        def end(terminal):
            if 'cell' not in terminal:
                return terminal['x'], terminal['y']
            node = nodes[terminal['cell']]
            port = next((p for p in node.get('ports', {}).get('items', []) if p['id'] == terminal.get('port')), None)
            return ((node['x'] + port['args']['x'], node['y'] + port['args']['y']) if port
                    else (node['x'] + node['width']/2, node['y'] + node['height']/2))
        feed = next(e for e in graph['edges'] if e['id'] == 'stream:feed')
        a, b = end(feed['source']), end(feed['target'])
        route = [a, (a[0], a[1] + 200), (b[0], a[1] + 200), b]
        cad_route = [(x, -y) for x, y in route]
        bases = {}
        for item in snapshot['pid']['items']:
            base, center, _ = exchange.anchored_point(cad_route, item['pfd_anchor']['distance'], item['pfd_anchor']['offset'])
            cx, cy = (48, 50) if item['kind'] == 'valve' else (38, 32)
            nodes['pid:' + item['id']]['x'] = center[0] - cx
            nodes['pid:' + item['id']]['y'] = -center[1] - cy
            bases[item['id']] = (base[0], -base[1])
        edges = {}
        for edge in graph['edges']:
            if edge['id'] == 'stream:feed':
                points = route
            elif edge['id'] == 'pid-lead:i1':
                points = [bases['i1'], end(edge['target'])]
            else:
                points = [end(edge['source']), end(edge['target'])]
            edges[edge['id']] = ' '.join(('M' if i == 0 else 'L') + f' {x} {y}' for i, (x, y) in enumerate(points))
        manifest = {'version': 3, 'kind': 'pid', 'nodes': {k: {'x': n['x'], 'y': n['y']} for k, n in nodes.items()},
                    'edges': edges, 'anchor_routes': {'feed': [{'x': x, 'y': y} for x, y in route]}}
        doc = exchange.build_pid(snapshot, 'drawing-1', 1, manifest)
        ids = {entity.get_attrib_text('OID') for entity in doc.modelspace().query('INSERT')}
        self.assertTrue({'pid:v1', 'pid:i1'} <= ids)
        valve = next(e for e in doc.modelspace().query('INSERT') if e.get_attrib_text('OID') == 'pid:v1')
        self.assertTrue(list(doc.blocks[valve.dxf.name].query('SPLINE POLYLINE LWPOLYLINE')))
        bad = copy.deepcopy(manifest); bad['nodes']['pid:v1']['x'] += 10
        with self.assertRaisesRegex(ValueError, '尚未与当前物流同步'):
            exchange.build_pid(snapshot, 'drawing-1', 1, bad)
        bad = copy.deepcopy(manifest); bad['anchor_routes']['feed'][1]['y'] += 100
        with self.assertRaisesRegex(ValueError, '锚点与图面不一致'):
            exchange.build_pid(snapshot, 'drawing-1', 1, bad)
        export_id = '9eebfdde-97b3-464c-a373-b0a81ee3208f'
        doc = exchange.build_pid(snapshot, 'drawing-1', 1, manifest, export_id)
        baseline = StringIO(); doc.write(baseline)
        self.assertFalse(exchange.inspect(snapshot, 'drawing-1', 1, baseline.getvalue().encode(), manifest, export_id)['items'])
        valve = next(e for e in doc.modelspace().query('INSERT') if e.get_attrib_text('OID') == 'pid:v1')
        _, center, _ = exchange.anchored_point(cad_route, .1, 0)
        valve.translate(center[0] - 48 - valve.dxf.insert.x, center[1] + 50 - valve.dxf.insert.y, 0)
        out = StringIO(); doc.write(out)
        report = exchange.inspect(snapshot, 'drawing-1', 1, out.getvalue().encode(), manifest, export_id)
        self.assertFalse(report['blocked'], report['items'])
        change = next(item for item in report['items'] if item['type'] == 'control-anchor')
        self.assertAlmostEqual(.1, change['after']['distance'], places=5)
        result = exchange.apply_decisions(snapshot, report, {change['key']: 'accept'}, 'reviewer', report['file_sha256'], manifest)
        self.assertEqual(change['after'], result['snapshot']['pid']['items'][0]['pfd_anchor'])
        if shutil.which('dotnet') and Path('scripts/dwg_converter/bin/Release/net8.0/AspenDwgConverter.dll').exists():
            payload = out.getvalue().encode()
            converter = ['dotnet', 'scripts/dwg_converter/bin/Release/net8.0/AspenDwgConverter.dll']
            def call(args, value):
                process = subprocess.run(args, input=json.dumps(value), text=True, capture_output=True, check=True)
                answer = json.loads(process.stdout)
                self.assertNotIn('error', answer)
                return answer
            converted = call(converter, {'base64': base64.b64encode(payload).decode(),
                                         'insert_owners': exchange.insert_owners(exchange.ezdxf.read(StringIO(out.getvalue())))})
            read = call(converter, {'operation': 'read', 'base64': converted['base64']})
            restored = call([sys.executable, 'scripts/dxf_exchange.py'],
                            {'operation': 'restore-dwg', 'snapshot': {}, 'drawing_id': 'x', 'version': 1,
                             'base64': read['base64'], 'entity_xdata': read['entity_xdata']})
            dwg_report = exchange.inspect(snapshot, 'drawing-1', 1, base64.b64decode(restored['base64']), manifest, export_id)
            self.assertFalse(dwg_report['blocked'], dwg_report['items'])
            dwg_change = next(item for item in dwg_report['items'] if item['type'] == 'control-anchor')
            self.assertEqual(change['after'], dwg_change['after'])
        # A modified pipe cannot silently be accepted as an unrelated valve move.
        line = next(e for e in doc.modelspace() if exchange.xdata(e)[:2] == ['PID_PATH', 'stream:feed'])
        line.translate(20, 0, 0)
        out = StringIO(); doc.write(out)
        self.assertTrue(exchange.inspect(snapshot, 'drawing-1', 1, out.getvalue().encode(), manifest, export_id)['blocked'])
        doc = exchange.build_pid(snapshot, 'drawing-1', 1, manifest, export_id)
        line = next(e for e in doc.modelspace() if exchange.xdata(e)[:2] == ['PID_PATH', 'stream:feed'])
        for vertex in line.vertices[1:-1]:
            vertex.dxf.location = (vertex.dxf.location.x, vertex.dxf.location.y - 20, 0)
        out = StringIO(); doc.write(out)
        report = exchange.inspect(snapshot, 'drawing-1', 1, out.getvalue().encode(), manifest, export_id)
        self.assertFalse(report['blocked'], report['items'])
        bend = next(item for item in report['items'] if item['type'] == 'pid-line-bends')
        result = exchange.apply_decisions(snapshot, report, {bend['key']: 'accept'}, 'reviewer', report['file_sha256'], manifest)
        self.assertEqual(result['snapshot']['pid_routes']['stream:feed'], bend['after'])
        self.assertAlmostEqual(bend['after'][0]['x'], route[1][0] / 1.7)
        doc = exchange.build_pid(snapshot, 'drawing-1', 1, manifest, export_id)
        unit = next(e for e in doc.modelspace().query('INSERT') if e.get_attrib_text('OID') == 'unit:column-01')
        expected = {'x': (unit.dxf.insert.x + 17) / 1.7, 'y': -unit.dxf.insert.y + 30}
        unit.translate(17, -30, 0)
        out = StringIO(); doc.write(out)
        report = exchange.inspect(snapshot, 'drawing-1', 1, out.getvalue().encode(), manifest, export_id)
        self.assertFalse(report['blocked'], report['items'])
        moved = next(item for item in report['items'] if item['type'] == 'pid-node-position')
        result = exchange.apply_decisions(snapshot, report, {moved['key']: 'accept'}, 'reviewer', report['file_sha256'], manifest)
        self.assertAlmostEqual(expected['x'], result['snapshot']['positions']['unit:column-01']['x'])
        self.assertAlmostEqual(expected['y'], result['snapshot']['positions']['unit:column-01']['y'])

    def test_pid_writeback_reconstructs_bends_adjacent_to_unchanged_jump(self):
        snapshot = copy.deepcopy(self.snapshot)
        snapshot['pid'] = {'items': [], 'signals': []}
        graph = exchange.layout(snapshot, 'pid')
        nodes = {n['id']: n for n in graph['nodes']}
        def end(terminal):
            if 'cell' not in terminal:
                return terminal['x'], terminal['y']
            node = nodes[terminal['cell']]
            port = next((p for p in node.get('ports', {}).get('items', []) if p['id'] == terminal.get('port')), None)
            return ((node['x'] + port['args']['x'], node['y'] + port['args']['y']) if port
                    else (node['x'] + node['width']/2, node['y'] + node['height']/2))
        edges = {}
        for edge in graph['edges']:
            a, b = end(edge['source']), end(edge['target'])
            if edge['id'] == 'stream:feed':
                x, y = a
                # The jump chord must lie on the route's centreline.
                edges[edge['id']] = (f'M {x} {y} L {x+20} {y} '
                    f'C {x+20} {y-4} {x+22} {y-6} {x+26} {y-6} '
                    f'C {x+30} {y-6} {x+32} {y-4} {x+32} {y} '
                    f'L {x+40} {y} L {x+40} {y+100} L {b[0]} {y+100} L {b[0]} {b[1]}')
            else:
                edges[edge['id']] = f'M {a[0]} {a[1]} L {b[0]} {b[1]}'
        manifest = {'version': 3, 'kind': 'pid', 'nodes': {k: {'x': n['x'], 'y': n['y']} for k, n in nodes.items()}, 'edges': edges}
        export_id = '9eebfdde-97b3-464c-a373-b0a81ee3208f'
        doc = exchange.build_pid(snapshot, 'drawing-1', 1, manifest, export_id)
        pieces = [e for e in doc.modelspace() if exchange.xdata(e)[:2] == ['PID_PATH', 'stream:feed']]
        self.assertEqual(['POLYLINE', 'SPLINE', 'POLYLINE'], [e.dxftype() for e in pieces])
        line = pieces[-1]
        line.vertices[2].dxf.location = (line.vertices[2].dxf.location.x, line.vertices[2].dxf.location.y - 20, 0)
        line.vertices[3].dxf.location = (line.vertices[3].dxf.location.x, line.vertices[3].dxf.location.y - 20, 0)
        out = StringIO(); doc.write(out)
        report = exchange.inspect(snapshot, 'drawing-1', 1, out.getvalue().encode(), manifest, export_id)
        self.assertFalse(report['blocked'], report['items'])
        change = next(item for item in report['items'] if item['type'] == 'pid-line-bends')
        saved = exchange.apply_decisions(snapshot, report, {change['key']: 'accept'}, 'reviewer', report['file_sha256'], manifest)
        self.assertEqual(change['after'], saved['snapshot']['pid_routes']['stream:feed'])
        self.assertEqual(['feed'], saved['snapshot']['case']['drawing_rules']['pid_cad_route_streams'])
        if shutil.which('dotnet') and Path('scripts/dwg_converter/bin/Release/net8.0/AspenDwgConverter.dll').exists():
            def call(command, payload):
                process = subprocess.run(command, input=json.dumps(payload), text=True, capture_output=True, check=True, timeout=60)
                response = json.loads(process.stdout)
                self.assertNotIn('error', response)
                return response
            converter = ['dotnet', 'scripts/dwg_converter/bin/Release/net8.0/AspenDwgConverter.dll']
            encoded = base64.b64encode(out.getvalue().encode()).decode()
            cad = call(converter, {'base64': encoded, 'insert_owners': exchange.insert_owners(exchange.ezdxf.read(StringIO(out.getvalue())))})
            read = call(converter, {'operation': 'read', 'base64': cad['base64']})
            restored = call([sys.executable, 'scripts/dxf_exchange.py'], {'operation': 'restore-dwg', 'snapshot': {},
                'drawing_id': 'x', 'version': 1, 'base64': read['base64'], 'entity_xdata': read['entity_xdata']})
            dwg_report = exchange.inspect(snapshot, 'drawing-1', 1, base64.b64decode(restored['base64']), manifest, export_id)
            self.assertFalse(dwg_report['blocked'], dwg_report['items'])
            self.assertEqual(change['after'], next(i for i in dwg_report['items'] if i['type'] == 'pid-line-bends')['after'])
        # Moving the curve itself does not establish a new crossing and must not be silently accepted.
        pieces[1].translate(4, 0, 0)
        out = StringIO(); doc.write(out)
        self.assertTrue(exchange.inspect(snapshot, 'drawing-1', 1, out.getvalue().encode(), manifest, export_id)['blocked'])

    def test_pid_endpoint_change_requires_a_unique_free_compatible_port(self):
        snapshot = copy.deepcopy(self.snapshot)
        column = next(u for u in snapshot['case']['units'] if u['id'] == 'column-01')
        column['ports'].append({'id': 'reserve', 'direction': 'in'})
        snapshot['pid'] = {'items': [], 'signals': []}
        graph = exchange.layout(snapshot, 'pid')
        nodes = {n['id']: n for n in graph['nodes']}
        def end(terminal):
            if 'cell' not in terminal:
                return terminal['x'], terminal['y']
            node = nodes[terminal['cell']]
            port = next((p for p in (node.get('ports') or {}).get('items', []) if p['id'] == terminal.get('port')), None)
            return ((node['x'] + port['args']['x'], node['y'] + port['args']['y']) if port
                    else (node['x'] + node['width']/2, node['y'] + node['height']/2))
        edges = {}
        for edge in graph['edges']:
            a, b = end(edge['source']), end(edge['target'])
            edges[edge['id']] = f'M {a[0]} {a[1]} L {b[0]} {a[1]} L {b[0]} {b[1]}'
        manifest = {'version': 3, 'kind': 'pid', 'nodes': {k: {'x': n['x'], 'y': n['y']} for k, n in nodes.items()}, 'edges': edges}
        export_id = '9eebfdde-97b3-464c-a373-b0a81ee3208f'
        doc = exchange.build_pid(snapshot, 'drawing-1', 1, manifest, export_id)
        line = next(e for e in doc.modelspace() if exchange.xdata(e)[:2] == ['PID_PATH', 'stream:feed'])
        node = nodes['unit:column-01']
        port = next(p for p in node['ports']['items'] if p['id'] == 'port:column-01:reserve')
        point = (node['x'] + port['args']['x'], -(node['y'] + port['args']['y']))
        line.vertices[-1].dxf.location = (*point, 0)
        out = StringIO(); doc.write(out)
        report = exchange.inspect(snapshot, 'drawing-1', 1, out.getvalue().encode(), manifest, export_id)
        self.assertFalse(report['blocked'], report['items'])
        change = next(i for i in report['items'] if i['type'] == 'pid-connection-change')
        self.assertEqual({'unit_id': 'column-01', 'port_id': 'reserve'}, change['after']['to'])
        bends = next(i for i in report['items'] if i['type'] == 'pid-line-bends')
        self.assertIn(change['key'], bends['dependencies'])
        if shutil.which('dotnet') and Path('scripts/dwg_converter/bin/Release/net8.0/AspenDwgConverter.dll').exists():
            def call(command, payload):
                process = subprocess.run(command, input=json.dumps(payload), text=True, capture_output=True, check=True, timeout=60)
                response = json.loads(process.stdout)
                self.assertNotIn('error', response)
                return response
            converter = ['dotnet', 'scripts/dwg_converter/bin/Release/net8.0/AspenDwgConverter.dll']
            cad = call(converter, {'base64': base64.b64encode(out.getvalue().encode()).decode(),
                                   'insert_owners': exchange.insert_owners(exchange.ezdxf.read(StringIO(out.getvalue())))})
            read = call(converter, {'operation': 'read', 'base64': cad['base64']})
            restored = call([sys.executable, 'scripts/dxf_exchange.py'], {'operation': 'restore-dwg', 'snapshot': {},
                'drawing_id': 'x', 'version': 1, 'base64': read['base64'], 'entity_xdata': read['entity_xdata']})
            dwg_report = exchange.inspect(snapshot, 'drawing-1', 1, base64.b64decode(restored['base64']), manifest, export_id)
            self.assertFalse(dwg_report['blocked'], dwg_report['items'])
            self.assertEqual(change['after'], next(i for i in dwg_report['items'] if i['type'] == 'pid-connection-change')['after'])
        with self.assertRaisesRegex(ValueError, '同时采纳'):
            exchange.apply_decisions(snapshot, report, {change['key']: 'keep', bends['key']: 'accept'}, 'reviewer', report['file_sha256'], manifest)
        result = exchange.apply_decisions(snapshot, report, {i['key']: 'accept' for i in report['items']},
                                          'reviewer', report['file_sha256'], manifest)['snapshot']
        self.assertEqual(change['after']['to'], next(s for s in result['case']['streams'] if s['id'] == 'feed')['to'])
        self.assertEqual('unreviewed', result['case']['provenance']['review_status'])
        regenerated = exchange.layout(result, 'pid')
        for node in regenerated['nodes']:
            if node.get('data', {}).get('entityKind') in ('unit', 'boundary'):
                self.assertAlmostEqual(manifest['nodes'][node['id']]['x'], node['x'])
                self.assertAlmostEqual(manifest['nodes'][node['id']]['y'], node['y'])
        regenerated_feed = next(e for e in regenerated['edges'] if e['id'] == 'stream:feed')
        self.assertEqual('port:column-01:reserve', regenerated_feed['target']['port'])
        self.assertEqual('normal', regenerated_feed['router']['name'])
        old_nodes, _ = exchange.collect(doc)
        graph_nodes = {n['id']: n for n in graph['nodes']}
        occupied = nodes['unit:exchanger-01']
        occupied_port = next(p for p in occupied['ports']['items'] if p['id'] == 'port:exchanger-01:in')
        occupied_point = (occupied['x'] + occupied_port['args']['x'], -(occupied['y'] + occupied_port['args']['y']))
        self.assertIsNone(exchange.candidate_pid_port(snapshot, graph_nodes, old_nodes, old_nodes, 'feed', 'to', occupied_point))
        self.assertIsNone(exchange.candidate_pid_port(snapshot, graph_nodes, old_nodes, old_nodes, 'feed', 'from', point))
        ambiguous = copy.deepcopy(snapshot)
        next(u for u in ambiguous['case']['units'] if u['id'] == 'column-01')['ports'].append({'id': 'duplicate', 'direction': 'in'})
        duplicate_graph = copy.deepcopy(graph_nodes)
        duplicate_port = copy.deepcopy(port); duplicate_port['id'] = 'port:column-01:duplicate'
        duplicate_graph['unit:column-01']['ports']['items'].append(duplicate_port)
        self.assertIsNone(exchange.candidate_pid_port(ambiguous, duplicate_graph, old_nodes, old_nodes, 'feed', 'to', point))
        # A point not on a recognized port cannot silently create a connection.
        line.vertices[-1].dxf.location = (point[0] + 30, point[1], 0)
        out = StringIO(); doc.write(out)
        self.assertTrue(exchange.inspect(snapshot, 'drawing-1', 1, out.getvalue().encode(), manifest, export_id)['blocked'])

    @unittest.skipUnless(shutil.which('dotnet') and Path('scripts/dwg_converter/bin/Release/net8.0/AspenDwgConverter.dll').exists(),
                         '需要已构建的 DWG 转换器和 dotnet')
    def test_dwg_reopens_with_bound_controls_and_rejects_geometry_or_identity_loss(self):
        snapshot = copy.deepcopy(self.snapshot)
        snapshot['pid'] = {'items': [{'id': 'v1', 'kind': 'valve', 'stream_id': 'feed', 'function': '进料阀',
                                      'status': 'proposed', 'pfd_anchor': {'distance': .7, 'offset': 0}}], 'signals': []}
        manifest = self.captured(exchange.build(snapshot, 'drawing-1', 1))
        source = exchange.build(snapshot, 'drawing-1', 1, manifest, '9eebfdde-97b3-464c-a373-b0a81ee3208f')
        out = StringIO(); source.write(out)
        encoded = base64.b64encode(out.getvalue().encode()).decode()
        source = exchange.ezdxf.read(StringIO(out.getvalue()))
        request = {'base64': encoded, 'insert_owners': exchange.insert_owners(source)}
        process = subprocess.run(['dotnet', 'scripts/dwg_converter/bin/Release/net8.0/AspenDwgConverter.dll'],
                                 input=json.dumps(request), text=True, capture_output=True, timeout=30, check=True)
        result = json.loads(process.stdout)
        self.assertNotIn('error', result)
        verified = dwg_verify.verify(encoded, result['roundtrip_dxf'], result['entity_xdata'])
        self.assertTrue(verified['verified'])
        self.assertGreater(verified['insert_attributes'], 0)
        changed = copy.deepcopy(result['entity_xdata'])
        handle = next(k for k, values in changed.items() if values[:1] == ['CONTROL'])
        changed[handle][1] = 'different-control'
        with self.assertRaisesRegex(ValueError, '绑定数据'):
            dwg_verify.verify(encoded, result['roundtrip_dxf'], changed)
        converted = exchange.ezdxf.read(StringIO(base64.b64decode(result['roundtrip_dxf']).decode()))
        block = next(b for b in converted.blocks if b.name.startswith('PFD_CONTROL_'))
        circle = next((e for e in block if e.dxftype() == 'POLYLINE'), None)
        self.assertIsNotNone(circle)
        circle.vertices[0].dxf.location = (9999, 9999, 0)
        bad = StringIO(); converted.write(bad)
        with self.assertRaisesRegex(ValueError, '图块内部几何'):
            dwg_verify.verify(encoded, base64.b64encode(bad.getvalue().encode()).decode(), result['entity_xdata'])

    def inspect(self, doc, version=1):
        out = StringIO()
        doc.write(out)
        return exchange.inspect(self.snapshot, 'drawing-1', version, out.getvalue().encode())

    def apply(self, report, decisions, reviewer=''):
        return exchange.apply_decisions(self.snapshot, report, decisions, reviewer, report['file_sha256'])

    def move_column(self, doc, dx=20, dy=-30, move_lines=True):
        node = next(e for e in doc.modelspace().query('INSERT') if e.get_attrib_text('OID') == 'unit:column-01')
        node.translate(dx, dy, 0)
        if move_lines:
            streams = {x['id']: x for x in self.snapshot['case']['streams']}
            for line in doc.modelspace().query('LWPOLYLINE'):
                stream = streams[exchange.xdata(line)[1]]
                points = list(line.get_points('xy'))
                for side, index in [('from', 0), ('to', -1)]:
                    endpoint = stream[side]
                    if endpoint and endpoint['unit_id'] == 'column-01':
                        points[index] = (points[index][0] + dx, points[index][1] + dy)
                line.set_points(points, format='xy')
        return node

    def test_unknown_and_branch_topologies_are_rejected_before_export_or_apply(self):
        for model in (
            dict(self.snapshot['case'], schema_version='0.3.0', junctions=[]),
            dict(self.snapshot['case'], schema_version='9.0.0'),
            dict(self.snapshot['case'], junctions=[]),
        ):
            candidate = {**self.snapshot, 'case': model}
            with self.subTest(version=model.get('schema_version')):
                with self.assertRaisesRegex(ValueError, '暂不支持'):
                    exchange.build(candidate, 'drawing-1', 1)
                with self.assertRaisesRegex(ValueError, '暂不支持'):
                    exchange.inspect(candidate, 'drawing-1', 1, b'')
                with self.assertRaisesRegex(ValueError, '暂不支持'):
                    exchange.apply_decisions(candidate, {}, {}, '', '')
        invalid = copy.deepcopy(self.snapshot)
        invalid['case']['streams'][0]['to'] = {'junction_id': 'j1', 'port_id': 'in'}
        with self.assertRaisesRegex(ValueError, '未知物流端点'):
            exchange.require_supported_topology(invalid)
        mixed = copy.deepcopy(self.snapshot)
        mixed['case']['streams'][0]['to']['junction_id'] = 'j1'
        with self.assertRaisesRegex(ValueError, '未知物流端点'):
            exchange.require_supported_topology(mixed)
        exchange.require_supported_topology(self.snapshot)

    def test_pfd_controls_are_not_silently_dropped_by_dxf(self):
        snapshot = copy.deepcopy(self.snapshot)
        snapshot['pid'] = {'items': [{'id': 'valve', 'status': 'proposed',
                                     'pfd_anchor': {'distance': 0.5, 'offset': 0}}]}
        for operation in (lambda: exchange.build(snapshot, 'drawing-1', 1),
                          lambda: exchange.inspect(snapshot, 'drawing-1', 1, b''),
                          lambda: exchange.apply_decisions(snapshot, {}, {}, '', '')):
            with self.assertRaisesRegex(ValueError, '管线绑定阀门'):
                operation()

    def test_pfd_controls_export_as_editable_bound_blocks_and_signal(self):
        snapshot = copy.deepcopy(self.snapshot)
        snapshot['pid'] = {'items': [
            {'id': 'v1', 'kind': 'valve', 'stream_id': 'feed', 'function': '进料阀', 'status': 'proposed',
             'pfd_anchor': {'distance': .7, 'offset': 0}},
            {'id': 'i1', 'kind': 'instrument', 'stream_id': 'feed', 'function': '流量控制', 'symbol_code': 'FIC',
             'status': 'proposed', 'pfd_anchor': {'distance': .3, 'offset': -85}},
            {'id': 'rejected', 'kind': 'valve', 'stream_id': 'feed', 'function': '弃用阀', 'status': 'rejected',
             'pfd_anchor': {'distance': .5, 'offset': 0}}],
            'signals': [{'id': 's1', 'source_id': 'i1', 'target_id': 'v1', 'state': 'draft'}]}
        doc = exchange.build(snapshot, 'drawing-1', 1)
        output = StringIO(); doc.write(output)
        imported = exchange.ezdxf.read(StringIO(output.getvalue()))
        objects, problems = exchange.collect(imported)
        self.assertEqual([], problems)
        self.assertIn(('control', 'v1'), objects)
        self.assertIn(('control', 'i1'), objects)
        self.assertNotIn(('control', 'rejected'), objects)
        self.assertEqual(['CONTROL', 'v1', 'feed', 'valve', '0.7', '0', 'proposed', '', ''],
                         objects['control', 'v1']['binding'])
        self.assertEqual(['SIGNAL', 's1', 'i1', 'v1', 'draft'], objects['control-signal', 's1']['binding'])
        self.assertEqual(['LEADER', 'i1', 'feed'], objects['control-leader', 'i1']['binding'])
        self.assertIn(('flow-arrow', 'feed'), objects)
        self.assertEqual(['FLOW_ARROW', 'feed'], objects['flow-arrow', 'feed']['binding'])
        line = objects['line', 'feed']['points']
        base, center, _ = exchange.anchored_point(line, .7, 0)
        self.assertTrue(exchange.close(center, objects['control', 'v1']['point'][:2]))
        base, center, _ = exchange.anchored_point(line, .3, -85)
        self.assertTrue(exchange.close(center, objects['control', 'i1']['point'][:2]))
        signal_end = objects['control-signal', 's1']['points'][2]
        valve = objects['control', 'v1']
        theta = math.radians(valve['rotation'])
        self.assertTrue(exchange.close(signal_end, [valve['point'][0] - 28 * math.sin(theta), valve['point'][1] + 28 * math.cos(theta)]))
        for oid in ('v1', 'i1'):
            block = imported.blocks[objects['control', oid]['block']]
            self.assertIn('WIPEOUT', [entity.dxftype() for entity in block])
            self.assertTrue(any(entity.dxftype() in ('LWPOLYLINE', 'POLYLINE', 'SPLINE', 'CIRCLE') for entity in block))
        with self.assertRaisesRegex(ValueError, '暂不支持差异回写'):
            exchange.inspect(snapshot, 'drawing-1', 1, output.getvalue().encode())

    def test_invalid_pfd_control_is_never_silently_omitted(self):
        snapshot = copy.deepcopy(self.snapshot)
        snapshot['pid'] = {'items': [{'id': 'v1', 'kind': 'valve', 'stream_id': 'missing', 'function': '阀门',
                                      'status': 'proposed', 'pfd_anchor': {'distance': .5, 'offset': 0}}], 'signals': []}
        with self.assertRaisesRegex(ValueError, '物流'):
            exchange.build(snapshot, 'drawing-1', 1)

    def test_unit_specific_symbol_is_used_for_cad_block(self):
        snapshot = copy.deepcopy(self.snapshot)
        snapshot['symbols'].append({'id': 'heat-ellipse', 'kind': 'heat-exchanger', 'name': '换热器',
                                    'shape': 'ellipse', 'color': '#ffffff', 'source': 'test'})
        snapshot['case']['drawing_rules'] = {'unit_symbols': {'exchanger-01': {'symbol_id': 'heat-ellipse', 'source_reference': '客户图例'}}}
        doc = exchange.build(snapshot, 'drawing-1', 1)
        insert = next(e for e in doc.modelspace().query('INSERT') if e.get_attrib_text('OID') == 'unit:exchanger-01')
        self.assertEqual('P0_UNIT_ELLIPSE', insert.dxf.name)
        snapshot['case']['drawing_rules']['unit_symbols']['exchanger-01']['symbol_id'] = 'missing'
        with self.assertRaisesRegex(ValueError, '图例不存在'):
            exchange.build(snapshot, 'drawing-1', 1)

    def test_unused_unsupported_library_entry_does_not_block_export(self):
        snapshot = copy.deepcopy(self.snapshot)
        unused = next(symbol for symbol in snapshot['symbols'] if symbol['id'] == 'other')
        unused['shape'] = 'path'; unused['path'] = 'M 1 1 L 2 2'
        self.assertTrue(exchange.build(snapshot, 'drawing-1', 1))

    def test_unit_specific_customer_legend_exports_its_frozen_geometry(self):
        snapshot = copy.deepcopy(self.snapshot)
        js = "const s=require('./src/cljs/aspen_to_pid/frontend/customer-symbols-v2.js').symbols; process.stdout.write(JSON.stringify(s.find(x=>x.name==='换热器（简图）1').geometry))"
        geometry = json.loads(subprocess.check_output(['node', '-e', js], text=True))
        symbol = {'id': 'chosen-customer-hx', 'kind': 'heat-exchanger', 'name': '客户换热器', 'shape': 'customer-vector',
                  'color': '#ffffff', 'source': '客户图例', 'vector_snapshot': geometry}
        snapshot['symbols'].append(symbol)
        snapshot['case']['drawing_rules'] = {'unit_symbols': {'exchanger-01': {'symbol_id': symbol['id'], 'source_reference': '客户图例'}}}
        doc = exchange.build(snapshot, 'drawing-1', 1)
        insert = next(e for e in doc.modelspace().query('INSERT') if e.get_attrib_text('OID') == 'unit:exchanger-01')
        self.assertTrue(insert.dxf.name.startswith('PFD_UNIT_'))
        geometry_entities = [e for e in doc.blocks[insert.dxf.name] if e.dxftype() in ('SPLINE', 'POLYLINE', 'HATCH')]
        self.assertTrue(geometry_entities)
        self.assertTrue(any(not e.dxf.hasattr('true_color') for e in geometry_entities))

    def test_drawing_notes_are_exported_and_not_silently_imported(self):
        snapshot = copy.deepcopy(self.snapshot)
        snapshot['annotations'] = [
            {'id': 'notice', 'kind': 'text', 'position': {'x': 20, 'y': 30}, 'text': '候选方案待确认'},
            {'id': 'sketch', 'kind': 'polyline', 'points': [{'x': 20, 'y': 50}, {'x': 40, 'y': 50}], 'note': '草绘'}]
        doc = exchange.build(snapshot, 'drawing-1', 1)
        text = next(e for e in doc.modelspace().query('TEXT') if exchange.xdata(e)[:1] == ['NOTE_TEXT'])
        self.assertEqual('候选方案待确认', text.dxf.text)
        line = next(e for e in doc.modelspace().query('LWPOLYLINE') if exchange.xdata(e)[:1] == ['NOTE_LINE'])
        self.assertEqual(['NOTE_LINE', 'sketch', '草绘'], exchange.xdata(line))
        text.dxf.text = '外部修改'
        output = StringIO(); doc.write(output)
        report = exchange.inspect(snapshot, 'drawing-1', 1, output.getvalue().encode())
        finding = next(item for item in report['items'] if item['key'] == 'note:notice')
        self.assertEqual(['keep'], finding['actions'])

    def test_auto_label_avoids_equipment_and_line_when_space_exists(self):
        points = [(0., 0.), (300., 0.)]
        occupied = [(80., 5., 220., 45.)]
        location, collisions = exchange.automatic_label_anchor(points, 'FEED', 'T: 298 K', occupied, [points])
        self.assertEqual(0, collisions)
        self.assertFalse(exchange.segment_touches_box(points[0], points[1], occupied[-1]))
        self.assertFalse(exchange.rectangles_touch(occupied[0], occupied[-1]))

    def test_cad_route_check_reports_equipment_crossings_and_line_contacts(self):
        graph = {'nodes': [{'id': 'unit:block', 'x': 40, 'y': -20, 'width': 20, 'height': 40}]}
        streams = [{'id': 'one', 'from': None, 'to': {'unit_id': 'u1', 'port_id': 'p'}},
                   {'id': 'two', 'from': None, 'to': {'unit_id': 'u2', 'port_id': 'p'}}]
        routes = {'one': [(0., 0.), (100., 0.)], 'two': [(70., -50.), (70., 50.)]}
        equipment, crossings = exchange.check_export_routes(graph, streams, routes, False)
        self.assertEqual([{'stream_id': 'one', 'node_id': 'unit:block'}], equipment)
        self.assertEqual([['one', 'two']], crossings)
        self.assertEqual(([], []), exchange.check_export_routes(graph, streams, routes, True))
        self.assertTrue(exchange.segments_touch((0, 0), (10, 0), (5, 0), (15, 0)))
        self.assertFalse(exchange.segments_touch((0, 0), (10, 0), (11, 0), (15, 0)))

    def test_saved_web_label_offset_keeps_its_side_in_cad_coordinates(self):
        snapshot = copy.deepcopy(self.snapshot)
        snapshot['label_offsets'] = {'stream:feed': {'distance': .5, 'offset': 30}}
        doc = exchange.build(snapshot, 'drawing-1', 1)
        objects, _ = exchange.collect(doc)
        points = objects['line', 'feed']['points']
        expected = exchange.label_anchor(points, .5, -30)
        self.assertTrue(exchange.close(expected, objects['label', 'feed']['point']))

    def test_explicit_and_historical_crossing_conventions_are_not_lost(self):
        for style in ('gap', 'jump', 'unknown'):
            snapshot = copy.deepcopy(self.snapshot)
            snapshot['case']['drawing_rules'] = {'crossing_style': style}
            with self.subTest(style=style), self.assertRaisesRegex(ValueError, '跨线弧或断线让行'):
                exchange.require_supported_topology(snapshot)
        historical = copy.deepcopy(self.snapshot)
        historical['case']['provenance']['source_reference'] = 'sha256:70e660a6398b56d5f035f0ad50c4f993fc2c45bdd1e6ffb7031ef9b36a29d484'
        historical['case']['engineering_basis'] = {'layout_constraints': 'L-011：两条不相连管线几何交叉时严格复用模板/PFD.dwg的断线让行表达'}
        with self.assertRaisesRegex(ValueError, '跨线弧或断线让行'):
            exchange.require_supported_topology(historical)

    def test_customer_vector_is_not_silently_exported_as_rectangle(self):
        snapshot = copy.deepcopy(self.snapshot)
        symbol = next(s for s in snapshot['symbols'] if s['kind'] == 'heat-exchanger')
        symbol['shape'] = 'customer-vector'
        with self.assertRaisesRegex(ValueError, '无法可靠导出 DXF'):
            exchange.build(snapshot, 'drawing-1', 1)

    def test_customer_vector_uses_editable_curves_fills_and_text(self):
        snapshot = copy.deepcopy(self.snapshot)
        symbol = next(s for s in snapshot['symbols'] if s['kind'] == 'heat-exchanger')
        symbol['shape'] = 'customer-vector'
        symbol['vector_snapshot'] = {'schema_version': 'customer-vector-v1', 'width': 144, 'height': 74,
                                     'elements': [
                                         {'kind': 'path', 'd': 'M 10 20 C 20 10 30 10 40 20', 'fill': 'none', 'stroke': 'ink', 'source_color': '#000000'},
                                         {'kind': 'path', 'd': 'M 50 10 L 70 20 L 50 30 Z', 'fill': 'ink', 'stroke': 'none', 'source_color': '#000000'},
                                         {'kind': 'text', 'text': 'FC', 'font_size': 8, 'transform': [1, 0, 0, 1, 70, 30], 'source_color': '#ff0000'}]}
        doc = exchange.build(snapshot, 'customer-vector', 1)
        insert = next(e for e in doc.modelspace().query('INSERT') if e.get_attrib_text('OID') == 'unit:exchanger-01')
        block = doc.blocks[insert.dxf.name]
        self.assertEqual(1, len(block.query('SPLINE')))
        self.assertEqual(1, len(block.query('HATCH')))
        self.assertEqual('FC', list(block.query('TEXT'))[0].dxf.text)
        self.assertEqual(0xc32c2c, list(block.query('TEXT'))[0].dxf.true_color)
        out = StringIO(); doc.write(out)
        self.assertEqual([], exchange.inspect(snapshot, 'customer-vector', 1, out.getvalue().encode())['items'])
        doc.styles.get('ASPEN_ARIAL').dxf.font = 'other.ttf'
        out = StringIO(); doc.write(out)
        changed = exchange.inspect(snapshot, 'customer-vector', 1, out.getvalue().encode())
        self.assertTrue(any(item['type'] == 'text-style-changed' and item['classification'] == 'blocked' for item in changed['items']))

    def test_customer_vector_rejects_unsupported_geometry_instead_of_approximating(self):
        with self.assertRaisesRegex(ValueError, '不支持的路径命令'):
            exchange.customer_paths('M 0 0 A 10 10 0 0 0 10 10')
        doc = exchange.ezdxf.new()
        block = doc.blocks.new('unsafe')
        geometry = {'schema_version': 'customer-vector-v1', 'width': 144, 'height': 74,
                    'elements': [{'kind': 'text', 'text': 'FC', 'font_size': 8,
                                  'transform': [1, 0.5, 0, 1, 0, 0], 'source_color': '#000000'}]}
        with self.assertRaisesRegex(ValueError, '文字变换'):
            exchange.render_customer_vector(block, geometry, '')

    def test_all_built_in_customer_vectors_survive_dxf_serialization(self):
        raw = subprocess.check_output(['node', '-e',
            "process.stdout.write(JSON.stringify(require('./src/cljs/aspen_to_pid/frontend/customer-symbols-v2.js').symbols))"], text=True)
        symbols = json.loads(raw)
        self.assertTrue(symbols)
        doc = exchange.ezdxf.new('R2010', setup=True)
        for index, symbol in enumerate(symbols):
            exchange.render_customer_vector(doc.blocks.new(f'CUSTOMER_{index}'), symbol['geometry'], '')
        output = StringIO(); doc.write(output)
        readback = exchange.ezdxf.read(StringIO(output.getvalue()))
        for index, symbol in enumerate(symbols):
            name = f'CUSTOMER_{index}'
            self.assertEqual(exchange.block_signature(doc, name), exchange.block_signature(readback, name), symbol['name'])

    def test_engineering_blocks_keep_explicit_top_and_bottom_ports(self):
        snapshot = copy.deepcopy(self.snapshot)
        snapshot['case'] = json.loads(Path('fixtures/synthetic/continuous-methanol-water-demo.json').read_text())
        for symbol in snapshot['symbols']:
            symbol['shape'] = {'distillation-column': 'pfd-column', 'heat-exchanger': 'pfd-exchanger',
                               'pump': 'pfd-pump', 'vessel': 'pfd-vessel', 'other': 'rect'}[symbol['kind']]
        doc = exchange.build(snapshot, 'engineering', 1)
        tower = next(e for e in doc.modelspace().query('INSERT') if e.get_attrib_text('OID') == 'unit:column-01')
        self.assertTrue(tower.dxf.name.startswith('PFD_UNIT_'))
        self.assertEqual('T-101', tower.get_attrib_text('TAG'))
        lines = {exchange.xdata(e)[1]: e for e in doc.modelspace().query('LWPOLYLINE')}
        top = list(lines['overhead'].get_points('xy'))[0]
        bottom = list(lines['bottom-draw'].get_points('xy'))[0]
        self.assertEqual((tower.dxf.insert.x + 72, tower.dxf.insert.y), tuple(top))
        self.assertEqual((tower.dxf.insert.x + 72, tower.dxf.insert.y - 200), tuple(bottom))
        out = StringIO(); doc.write(out)
        self.assertEqual([], exchange.inspect(snapshot, 'engineering', 1, out.getvalue().encode())['items'])

    def test_dxf_uses_fixed_geometry_instead_of_current_predefined_geometry(self):
        snapshot = copy.deepcopy(self.snapshot)
        symbol = next(s for s in snapshot['symbols'] if s['kind'] == 'distillation-column')
        symbol['shape'] = 'pfd-column'
        frozen = copy.deepcopy(exchange.ENGINEERING_SYMBOLS['pfd-column'])
        frozen['paths'][0][0][0] += 1
        symbol['geometry_snapshot'] = {'schema_version': 'pfd-symbol-v1', 'shape': 'pfd-column', 'definition': frozen}
        current = copy.deepcopy(exchange.ENGINEERING_SYMBOLS['pfd-column'])
        current['paths'][0][0][0] += 7
        with patch.dict(exchange.ENGINEERING_SYMBOLS, {'pfd-column': current}):
            doc = exchange.build(snapshot, 'fixed-geometry', 1)
        tower = next(e for e in doc.modelspace().query('INSERT') if e.get_attrib_text('OID') == 'unit:column-01')
        block_lines = list(doc.blocks[tower.dxf.name].query('LWPOLYLINE'))
        block_line = block_lines[0]
        self.assertEqual(frozen['paths'][0][0][0], list(block_line.get_points('xy'))[0][0])
        node = next(n for n in exchange.layout(snapshot)['nodes'] if n['id'] == 'unit:column-01')
        actual_leads = [[tuple(p) for p in line.get_points('xy')] for line in block_lines[len(frozen['paths']):]]
        expected_leads = [[(x, -y) for x, y in port['lead']] for port in node['data']['portPositions']]
        self.assertEqual(expected_leads, actual_leads)

    def test_tall_column_dxf_uses_full_height_without_changing_old_blocks(self):
        snapshot = copy.deepcopy(self.snapshot)
        snapshot['case'] = json.loads(Path('fixtures/synthetic/continuous-methanol-water-demo.json').read_text())
        for symbol in snapshot['symbols']:
            symbol['shape'] = {'distillation-column': 'pfd-column-tall', 'heat-exchanger': 'pfd-exchanger',
                               'pump': 'pfd-pump', 'vessel': 'pfd-vessel', 'other': 'rect'}[symbol['kind']]
        doc = exchange.build(snapshot, 'tall-column', 1)
        tower = next(e for e in doc.modelspace().query('INSERT') if e.get_attrib_text('OID') == 'unit:column-01')
        stream = next(e for e in doc.modelspace().query('LWPOLYLINE') if exchange.xdata(e)[1] == 'bottom-draw')
        self.assertEqual((tower.dxf.insert.x + 72, tower.dxf.insert.y - 470), tuple(list(stream.get_points('xy'))[0]))
        out = StringIO(); doc.write(out)
        self.assertEqual([], exchange.inspect(snapshot, 'tall-column', 1, out.getvalue().encode())['items'])

    def test_saved_label_position_projects_to_dxf_route(self):
        self.assertEqual((50.0, 20.0), exchange.label_anchor([(0, 0), (100, 0)], 0.5, 20))
        snapshot = copy.deepcopy(self.snapshot)
        snapshot['label_offsets'] = {'stream:cooled': {'distance': 0.7, 'offset': 120}}
        doc = exchange.build(snapshot, 'drawing-1', 1)
        label = next(e for e in doc.modelspace().query('TEXT') if exchange.xdata(e) == ['LABEL', 'cooled'])
        baseline = self.document()
        old = next(e for e in baseline.modelspace().query('TEXT') if exchange.xdata(e) == ['LABEL', 'cooled'])
        self.assertNotEqual(tuple(label.dxf.insert), tuple(old.dxf.insert))
        out = StringIO(); doc.write(out)
        self.assertEqual([], exchange.inspect(snapshot, 'drawing-1', 1, out.getvalue().encode())['items'])

    def test_unmodified_and_controlled_bends(self):
        doc = self.document()
        unchanged = self.inspect(doc)
        self.assertEqual([], unchanged['items'])
        self.assertEqual('not-guaranteed', unchanged['geometry_fidelity']['web_route'])
        line = list(doc.modelspace().query('LWPOLYLINE'))[0]
        points = list(line.get_points('xy'))
        line.set_points([points[0], (points[0][0] + 20, points[0][1] - 40), points[-1]], format='xy')
        report = self.inspect(doc)
        item = report['items'][0]
        self.assertEqual(('line-bends', 'review'), (item['type'], item['classification']))
        self.assertEqual([list(p) for p in points], item['line_geometry']['baseline'])
        self.assertEqual([list(p) for p in line.get_points('xy')], item['line_geometry']['cad'])
        self.assertIn('网页将重新走线', item['description'])
        with self.assertRaisesRegex(ValueError, '审核人'):
            self.apply(report, {item['key']: 'accept'})
        self.assertEqual(self.snapshot, self.apply(report, {item['key']: 'keep'})['snapshot'])
        result = self.apply(report, {item['key']: 'accept'}, '测试人员')
        self.assertEqual(1, len(result['snapshot']['routes']))
        self.assertEqual('accept', result['audit']['items'][0]['decision'])

    def test_export_response_describes_route_fidelity(self):
        request = {'operation': 'export', 'snapshot': self.snapshot, 'drawing_id': 'drawing-1', 'version': 1}
        output = StringIO()
        with patch('sys.stdin', StringIO(json.dumps(request))), patch('sys.stdout', output):
            exchange.main()
        result = json.loads(output.getvalue())
        self.assertEqual('not-guaranteed', result['geometry_fidelity']['web_route'])
        self.assertEqual('used-as-control-points', result['geometry_fidelity']['saved_vertices'])
        self.assertTrue(result['base64'])

    def test_baseline_fingerprint_rejects_legacy_or_changed_exporter_geometry(self):
        original = self.document()
        meta = next(entity for entity in original.modelspace().query('POINT') if exchange.xdata(entity)[:1] == ['META'])
        fingerprint = exchange.xdata(meta)[-1]
        another = self.document()
        other_meta = next(entity for entity in another.modelspace().query('POINT') if exchange.xdata(entity)[:1] == ['META'])
        self.assertEqual(fingerprint, exchange.xdata(other_meta)[-1])
        self.assertTrue(fingerprint.startswith('baseline-sha256:'))
        meta.set_xdata(exchange.APP, [(1000, 'META'), (1000, 'drawing-1'), (1000, '1')])
        legacy = self.inspect(original)
        self.assertTrue(legacy['blocked'])
        self.assertTrue(any(item['type'] == 'baseline-mismatch' for item in legacy['items']))
        # Simulate a later exporter producing different geometry for the same snapshot.
        prior_layout = exchange.layout
        def changed_layout(snapshot):
            graph = prior_layout(snapshot)
            graph['nodes'][0]['x'] += 1
            return graph
        with patch.object(exchange, 'layout', changed_layout):
            changed = self.inspect(another)
        self.assertTrue(changed['blocked'])
        self.assertTrue(any(item['type'] == 'baseline-mismatch' for item in changed['items']))

    def test_book_dxf_apply_preserves_source_custom_types_and_annotations(self):
        snapshot = copy.deepcopy(self.snapshot)
        snapshot['input_source'] = {'sha256': 'a' * 64, 'format': 'contract-json', 'size_bytes': 123}
        snapshot['equipment_types'] = [{'id': 'filter', 'label': '过滤器'}]
        snapshot['symbols'].append({'id': 'filter', 'kind': 'filter', 'name': '过滤器',
                                    'shape': 'rect', 'color': '#ffffff', 'source': 'test'})
        snapshot['mapping']['filter'] = 'filter'
        snapshot['annotations'] = [{'id': 'note-1', 'kind': 'polyline',
                                    'points': [{'x': 1, 'y': 2}, {'x': 3, 'y': 4}],
                                    'note': '待核对'}]
        original_page = copy.deepcopy(snapshot)
        sheet = lambda sid: {'id': sid, 'kind': 'pfd', 'title': sid, 'drawing_number': '',
                             'revision': '', 'scale': '', 'date': '', 'drawn_by': '',
                             'checked_by': '', 'approved_by': '', 'description': '',
                             'snapshot': copy.deepcopy(original_page)}
        snapshot['drawing_book'] = {'schema_version': '1.0.0', 'active_id': 's1',
                                    'project': {'company': '', 'project_name': '', 'project_number': '',
                                                'client': '', 'discipline': ''},
                                    'sheets': [sheet('s1'), sheet('s2')]}
        doc = exchange.build(snapshot, 'book-test', 1)
        line = list(doc.modelspace().query('LWPOLYLINE'))[0]
        points = list(line.get_points('xy'))
        line.set_points([points[0], (points[0][0] + 20, points[0][1] - 40), points[-1]], format='xy')
        out = StringIO(); doc.write(out)
        report = exchange.inspect(snapshot, 'book-test', 1, out.getvalue().encode())
        decisions = {item['key']: 'accept' for item in report['items']}
        changed = exchange.apply_decisions(snapshot, report, decisions, '测试人员', report['file_sha256'])['snapshot']
        page = changed['drawing_book']['sheets'][0]['snapshot']
        for key in ('input_source', 'equipment_types', 'annotations'):
            self.assertEqual(snapshot[key], page[key])
            self.assertEqual(changed[key], page[key])
        self.assertEqual(changed['routes'], page['routes'])
        self.assertEqual(original_page, changed['drawing_book']['sheets'][1]['snapshot'])
        self.assertEqual(original_page, snapshot['drawing_book']['sheets'][0]['snapshot'])
    def test_connected_translation_is_auto(self):
        doc = self.document()
        self.move_column(doc)
        report = self.inspect(doc)
        item = next(x for x in report['items'] if x['type'] == 'node-position')
        self.assertEqual('auto', item['classification'])
        self.assertFalse(report['blocked'])
        result = self.apply(report, {item['key']: 'accept'})
        self.assertEqual({'x': 330, 'y': 70}, result['snapshot']['positions']['unit:column-01'])
        self.assertEqual(self.snapshot['case']['streams'], result['snapshot']['case']['streams'])

    def test_detached_move_requires_explicit_review_and_preserves_topology(self):
        doc = self.document()
        self.move_column(doc, move_lines=False)
        report = self.inspect(doc)
        position = next(x for x in report['items'] if x['type'] == 'node-position')
        self.assertEqual('review', position['classification'])
        self.assertTrue(any(x['type'] == 'line-endpoint' for x in report['items']))
        decisions = {x['key']: ('accept' if x is position else 'keep') for x in report['items']}
        with self.assertRaisesRegex(ValueError, '审核人'):
            self.apply(report, decisions)
        result = self.apply(report, decisions, '工程师 A')
        self.assertEqual(self.snapshot['case']['streams'], result['snapshot']['case']['streams'])
        self.assertEqual('工程师 A', result['audit']['reviewer'])

    def test_engineering_name_requires_review_and_can_be_rejected(self):
        self.snapshot = copy.deepcopy(self.snapshot)
        self.snapshot['case']['provenance']['review_status'] = 'reviewed'
        doc = self.document()
        node = next(e for e in doc.modelspace().query('INSERT') if e.get_attrib_text('OID') == 'unit:column-01')
        node.get_attrib('NAME').dxf.text = '改名塔'
        report = self.inspect(doc)
        item = next(x for x in report['items'] if x['type'] == 'unit-name')
        with self.assertRaisesRegex(ValueError, '审核人'):
            self.apply(report, {item['key']: 'accept'})
        accepted = self.apply(report, {item['key']: 'accept'}, '工程师 A')
        rejected = self.apply(report, {item['key']: 'keep'})
        self.assertEqual('改名塔', accepted['snapshot']['case']['units'][0]['name'])
        provenance = accepted['snapshot']['case']['units'][0]['field_provenance']['name']
        self.assertEqual('imported', provenance['origin'])
        self.assertIn(report['file_sha256'], provenance['source_reference'])
        self.assertEqual('unreviewed', accepted['snapshot']['case']['provenance']['review_status'])
        self.assertEqual(self.snapshot, rejected['snapshot'])
        self.assertEqual('keep', rejected['audit']['items'][0]['decision'])

    def test_engineering_change_invalidates_confirmed_pid(self):
        self.snapshot = copy.deepcopy(self.snapshot)
        self.snapshot['pid'] = {'schema_version': '0.1.0', 'source_version': 1, 'items': [
            {'id': 'v-feed', 'kind': 'valve', 'stream_id': 'feed', 'function': '隔离阀候选',
             'tag': None, 'status': 'confirmed', 'reviewer': '工程师', 'note': '', 'position': None},
            {'id': 'i-feed', 'kind': 'instrument', 'stream_id': 'feed', 'function': '压力测点候选',
             'tag': None, 'status': 'rejected', 'reviewer': '工程师', 'note': '', 'position': None}]}
        doc = self.document()
        label = next(e for e in doc.modelspace().query('TEXT') if exchange.xdata(e)[1] == 'feed')
        label.dxf.text = '新名称'
        report = self.inspect(doc)
        item = next(x for x in report['items'] if x['type'] == 'stream-name')
        result = self.apply(report, {item['key']: 'accept'}, '工程师')
        self.assertEqual('needs-review', result['snapshot']['pid']['items'][0]['status'])
        self.assertIsNone(result['snapshot']['pid']['items'][0]['reviewer'])
        self.assertEqual('needs-review', result['snapshot']['pid']['items'][1]['status'])
        self.assertIsNone(result['snapshot']['pid']['items'][1]['reviewer'])
        self.assertEqual('confirmed', self.apply(report, {item['key']: 'keep'})['snapshot']['pid']['items'][0]['status'])

    def test_stream_name_requires_engineer_decision(self):
        doc = self.document()
        label = next(e for e in doc.modelspace().query('TEXT') if exchange.xdata(e)[1] == 'feed')
        label.dxf.text = '新的进料名称'
        report = self.inspect(doc)
        item = next(x for x in report['items'] if x['type'] == 'stream-name')
        self.assertEqual('review', item['classification'])
        result = self.apply(report, {item['key']: 'accept'}, '工程师 A')
        stream = next(x for x in result['snapshot']['case']['streams'] if x['id'] == 'feed')
        self.assertEqual('新的进料名称', stream['name'])

    def test_bend_dependencies_enforced(self):
        doc = self.document()
        self.move_column(doc)
        line = next(e for e in doc.modelspace().query('LWPOLYLINE') if exchange.xdata(e)[1] == 'feed')
        points = list(line.get_points('xy'))
        line.set_points([points[0], (points[0][0]+7, points[0][1]-9), points[-1]], format='xy')
        report = self.inspect(doc)
        decisions = {x['key']: ('keep' if x['type'] == 'node-position' else 'accept') for x in report['items']}
        with self.assertRaisesRegex(ValueError, '关联的连接或设备位置'):
            self.apply(report, decisions, '测试人员')
        decisions = {x['key']: 'accept' for x in report['items']}
        self.assertTrue(self.apply(report, decisions, '测试人员')['snapshot']['routes'])

    def test_unique_free_port_reconnection_requires_confirmation(self):
        self.snapshot = copy.deepcopy(self.snapshot)
        pump = next(u for u in self.snapshot['case']['units'] if u['id'] == 'pump-01')
        pump['ports'].append({'id': 'reserve', 'direction': 'in'})
        doc = self.document()
        node = next(e for e in doc.modelspace().query('INSERT') if e.get_attrib_text('OID') == 'unit:pump-01')
        line = next(e for e in doc.modelspace().query('LWPOLYLINE') if exchange.xdata(e)[1] == 'distillate')
        points = list(line.get_points('xy'))
        points[-1] = (node.dxf.insert.x, node.dxf.insert.y - 74 * 2 / 3)
        line.set_points(points, format='xy')
        report = self.inspect(doc)
        item = next(x for x in report['items'] if x['type'] == 'connection-change')
        self.assertEqual('review', item['classification'])
        with self.assertRaisesRegex(ValueError, '审核人'):
            self.apply(report, {item['key']: 'accept'})
        result = self.apply(report, {item['key']: 'accept'}, '工程师 A')
        stream = next(s for s in result['snapshot']['case']['streams'] if s['id'] == 'distillate')
        self.assertEqual({'unit_id': 'pump-01', 'port_id': 'reserve'}, stream['to'])
        self.assertEqual('imported', stream['field_provenance']['to']['origin'])
        self.assertEqual('unknown', stream['field_provenance']['to']['original_origin'])
        self.assertEqual(self.snapshot, self.apply(report, {item['key']: 'keep'})['snapshot'])

    def test_occupied_or_ambiguous_port_is_not_accepted(self):
        doc = self.document()
        node = next(e for e in doc.modelspace().query('INSERT') if e.get_attrib_text('OID') == 'unit:pump-01')
        line = next(e for e in doc.modelspace().query('LWPOLYLINE') if exchange.xdata(e)[1] == 'distillate')
        points = list(line.get_points('xy'))
        points[-1] = (node.dxf.insert.x, node.dxf.insert.y - 37)
        line.set_points(points, format='xy')
        report = self.inspect(doc)
        item = next(x for x in report['items'] if x['type'] == 'line-endpoint')
        self.assertEqual(['keep'], item['actions'])

    def test_reconnection_with_bends_exposes_both_full_lines(self):
        self.snapshot = copy.deepcopy(self.snapshot)
        next(u for u in self.snapshot['case']['units'] if u['id'] == 'pump-01')['ports'].append({'id': 'reserve', 'direction': 'in'})
        doc = self.document()
        node = next(e for e in doc.modelspace().query('INSERT') if e.get_attrib_text('OID') == 'unit:pump-01')
        line = next(e for e in doc.modelspace().query('LWPOLYLINE') if exchange.xdata(e)[1] == 'distillate')
        original = list(line.get_points('xy'))
        changed = [original[0], (original[0][0] + 31, original[0][1] - 22),
                   (node.dxf.insert.x, node.dxf.insert.y - 74 * 2 / 3)]
        line.set_points(changed, format='xy')
        report = self.inspect(doc)
        item = next(x for x in report['items'] if x['type'] == 'line-bends')
        self.assertEqual([list(p) for p in original], item['line_geometry']['baseline'])
        self.assertEqual([list(p) for p in changed], item['line_geometry']['cad'])
        self.assertIn('line:distillate:connection', item['dependencies'])

    def test_wrong_version_duplicate_and_altered_block_are_blocking(self):
        doc = self.document()
        original = list(doc.modelspace().query('INSERT'))[0]
        duplicate = doc.modelspace().add_blockref(original.dxf.name, (1000, 1000), dxfattribs={'layer': original.dxf.layer})
        duplicate.add_auto_attribs({'OID': original.get_attrib_text('OID'), 'NAME': 'duplicate'})
        doc.blocks['P0_UNIT_RECT'].add_line((0, 0), (4, 4))
        report = self.inspect(doc, version=2)
        kinds = {x['type'] for x in report['items']}
        self.assertTrue(report['blocked'])
        self.assertTrue({'duplicate-or-missing-id', 'block-definition-changed', 'baseline-mismatch'} <= kinds)
        with self.assertRaisesRegex(ValueError, '阻断项'):
            self.apply(report, {})

    def test_unknown_entity_and_modified_file_require_explicit_decisions(self):
        doc = self.document()
        doc.modelspace().add_circle((0, 0), 10)
        report = self.inspect(doc)
        item = report['items'][0]
        self.assertEqual(['keep'], item['actions'])
        with self.assertRaisesRegex(ValueError, '每项'):
            self.apply(report, {})
        with self.assertRaisesRegex(ValueError, '不一致'):
            exchange.apply_decisions(self.snapshot, report, {item['key']: 'keep'}, '', 'wrong-hash')
        self.assertEqual(self.snapshot, self.apply(report, {item['key']: 'keep'})['snapshot'])

    def test_line_style_change_is_not_auto(self):
        doc = self.document()
        line = list(doc.modelspace().query('LWPOLYLINE'))[0]
        points = list(line.get_points('xy'))
        line.set_points([points[0], (points[0][0] + 15, points[0][1] - 20), points[-1]], format='xy')
        line.dxf.color = 1
        report = self.inspect(doc)
        self.assertEqual(['keep'], next(x for x in report['items'] if x['type'] == 'line-unsupported')['actions'])


if __name__ == '__main__':
    unittest.main()
