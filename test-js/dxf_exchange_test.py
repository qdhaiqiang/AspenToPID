"""验证逐项 DXF 审核、受控设备移动、依赖和保守的连接处理。"""
from io import StringIO
import copy
from pathlib import Path
import json
import sys
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parent.parent / 'scripts'))
import dxf_exchange as exchange


class ExchangeTest(unittest.TestCase):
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

    def test_customer_vector_is_not_silently_exported_as_rectangle(self):
        snapshot = copy.deepcopy(self.snapshot)
        symbol = next(s for s in snapshot['symbols'] if s['kind'] == 'heat-exchanger')
        symbol['shape'] = 'customer-vector'
        with self.assertRaisesRegex(ValueError, '不能可靠导出 DXF'):
            exchange.build(snapshot, 'drawing-1', 1)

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
