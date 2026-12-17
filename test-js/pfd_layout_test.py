"""Exercise the real layout checker against structured geometry and bad inputs."""
import importlib.util
from pathlib import Path
import unittest
from unittest.mock import patch

PATH = Path(__file__).resolve().parents[1] / 'scripts' / 'pfd_layout_worker.py'
spec = importlib.util.spec_from_file_location('pfd_layout_worker', PATH)
worker = importlib.util.module_from_spec(spec)
spec.loader.exec_module(worker)


class LayoutReviewTest(unittest.TestCase):
    def setUp(self):
        self.drawing = {
            'canvas': {'width': 600, 'height': 400},
            'nodes': [{'id': 'T-101', 'kind': 'column', 'tag': 'T-101', 'bbox': [100, 100, 100, 200]},
                      {'id': 'V-101', 'kind': 'vessel', 'tag': 'V-101', 'bbox': [300, 100, 100, 200]}],
            'edges': [{'id': 'S-101', 'from': 'T-101', 'to': 'V-101', 'stream': 'S-101',
                       'points': [[200, 200], [300, 200]], 'arrow_end': True}],
            'labels': []}

    def test_frame_fields_are_checked_not_waived(self):
        def codes():
            return {f['code'] for f in worker.run(self.drawing)['findings']}
        self.drawing['frame'] = {'title': '待填写', 'status': '草稿', 'source': '  '}
        self.assertTrue({'MISSING_TITLE', 'MISSING_FOOTER'} <= codes())
        self.drawing['frame'].update(title='甲醇水', source='模拟数据')
        self.assertFalse({'MISSING_TITLE', 'MISSING_FOOTER'} & codes())
        self.drawing['frame']['status'] = ''
        self.assertIn('MISSING_FOOTER', codes())

    def test_signal_geometry_detects_detached_and_crossing_segments(self):
        self.drawing['nodes'].extend([
            {'id': 'v', 'kind': 'pfd-valve', 'bbox': [262, 182, 36, 36], 'bound_stream': 'S-101'},
            {'id': 'i', 'kind': 'pfd-instrument', 'bbox': [212, 120, 36, 36], 'bound_stream': 'S-101'}])
        self.drawing['control_leads'] = [{'id':'l', 'to':'i', 'bound_stream':'S-101', 'points':[[230,200],[230,156]]}]
        signal = {'id':'s', 'from':'i', 'to':'v', 'points':[[248,138],[280,138],[280,182]], 'arrow_end':True}
        self.drawing['control_signals'] = [signal]
        def codes():
            return {f['code'] for f in worker.run(self.drawing)['findings'] if f['code'].startswith('CONTROL_')}
        self.assertFalse(codes())
        signal['points'][0] = [260,138]
        self.assertIn('CONTROL_SIGNAL_INVALID', codes())
        signal['points'][0] = [248,138]
        self.drawing['labels'] = [{'text':'遮挡', 'bbox':[250,130,19,16], 'font_size':12}]
        self.assertIn('CONTROL_SIGNAL_COLLISION', codes())
        self.drawing['labels'] = []
        self.drawing['annotations'] = [{'id':'a', 'points':[[255,100],[255,160]]}]
        self.assertIn('CONTROL_SIGNAL_COLLISION', codes())

    def test_pfd_control_bindings_check_actual_geometry_and_keep_unrelated_crossings(self):
        self.drawing['nodes'].extend([
            {'id': 'pfd-control:v', 'kind': 'pfd-valve', 'bbox': [232, 182, 36, 36], 'bound_stream': 'S-101'},
            {'id': 'pfd-control:i', 'kind': 'pfd-instrument', 'bbox': [232, 120, 36, 36], 'bound_stream': 'S-101'}])
        self.drawing['control_leads'] = [{'id': 'lead:i', 'to': 'pfd-control:i', 'bound_stream': 'S-101',
                                          'points': [[250, 200], [250, 156]]}]
        self.drawing['control_signals'] = [{'id': 'signal', 'from': 'pfd-control:i', 'to': 'pfd-control:v',
                                           'points': [[250, 156], [250, 182]], 'arrow_end': True}]
        result = worker.run(self.drawing)
        self.assertEqual(2, result['metrics']['pfd_control_bindings_checked'])
        self.assertTrue(result['metrics']['control_signal_crossings_checked'])
        self.assertIn('CONTROL_SIGNAL_COLLISION', {f['code'] for f in result['findings']})

        self.assertFalse(any(f['code'] in ('CONTROL_OFF_PIPE', 'CONTROL_LEAD_OFF_PIPE', 'CONTROL_SIGNAL_INVALID')
                             for f in result['findings']))
        self.assertFalse(any(f['code'] in ('LINE_THROUGH_BOX', 'LINE_THROUGH_NODE_BOUNDS') and
                             f['objects'] == ['S-101', 'pfd-control:v'] for f in result['findings']))
        self.drawing['nodes'][-2]['bbox'][1] -= 12
        self.drawing['control_leads'][0]['points'][0][1] -= 12
        self.drawing['control_signals'][0]['to'] = 'unknown'
        codes = [f['code'] for f in worker.run(self.drawing)['findings']]
        self.assertIn('CONTROL_OFF_PIPE', codes)
        self.assertIn('CONTROL_LEAD_OFF_PIPE', codes)
        self.assertIn('CONTROL_SIGNAL_INVALID', codes)
        self.drawing['nodes'][-2]['bound_stream'] = 'unknown'
        with self.assertRaises(ValueError):
            worker.run(self.drawing)

    def test_pid_only_ignores_own_pipe_when_valve_is_actually_on_it(self):
        self.drawing['kind'] = 'pid'
        valve = {'id': 'pid:valve', 'kind': 'pfd-valve', 'bbox': [232, 182, 36, 36], 'bound_stream': 'S-101'}
        self.drawing['nodes'].append(valve)
        findings = worker.run(self.drawing)['findings']
        self.assertFalse(any(f['code'] in ('LINE_THROUGH_BOX', 'LINE_THROUGH_NODE_BOUNDS') and
                             f['objects'] == ['S-101', 'pid:valve'] for f in findings))
        valve['bbox'][1] += 8
        findings = worker.run(self.drawing)['findings']
        self.assertTrue(any(f['code'] in ('LINE_THROUGH_BOX', 'LINE_THROUGH_NODE_BOUNDS') and
                            f['objects'] == ['S-101', 'pid:valve'] for f in findings))

    def test_equipment_instrument_is_checked_against_equipment_not_pipe(self):
        self.drawing['nodes'].append({'id': 'pfd-control:li', 'kind': 'pfd-instrument',
                                      'bbox': [410, 120, 36, 36], 'bound_unit': 'V-101'})
        self.drawing['control_leads'] = [{'id': 'lead:li', 'to': 'pfd-control:li', 'bound_unit': 'V-101',
                                          'points': [[400, 159], [416, 147]]}]
        codes = [f['code'] for f in worker.run(self.drawing)['findings']]
        self.assertNotIn('CONTROL_LEAD_MISSING', codes)
        self.drawing['control_leads'][0]['points'][-1] = [410, 151.5]
        self.assertIn('CONTROL_LEAD_MISSING', [f['code'] for f in worker.run(self.drawing)['findings']])
        self.drawing['control_leads'][0]['points'][-1] = [416, 147]
        self.assertNotIn('CONTROL_LEAD_OFF_PIPE', codes)
        self.assertNotIn('CONTROL_LEAD_OFF_EQUIPMENT', codes)
        self.drawing['control_leads'][0]['points'][0] = [450, 145]
        self.assertIn('CONTROL_LEAD_OFF_EQUIPMENT', [f['code'] for f in worker.run(self.drawing)['findings']])
        self.drawing['nodes'][-1]['bound_stream'] = 'S-101'
        with self.assertRaises(ValueError):
            worker.run(self.drawing)

    def test_pipe_bound_control_gap_uses_control_clearance(self):
        # 画布 600×400：设备级阈值约 8.7 单位，管线对象阈值约 2.9 单位。
        self.drawing['nodes'].append(
            {'id': 'pfd-control:v', 'kind': 'pfd-valve', 'bbox': [206, 182, 36, 36], 'bound_stream': 'S-101'})
        result = worker.run(self.drawing)
        self.assertFalse(any(f['code'] == 'BOX_TOUCH' for f in result['findings']))
        self.drawing['nodes'][-1]['bbox'][0] = 202
        findings = worker.run(self.drawing)['findings']
        self.assertTrue(any(f['code'] == 'BOX_TOUCH' and 'pfd-control:v' in f.get('objects', [])
                            for f in findings))
        self.drawing['nodes'].pop()
        self.drawing['nodes'][1]['bbox'][0] = 206
        result = worker.run(self.drawing)
        self.assertTrue(any(f['code'] == 'BOX_TOUCH' and set(f.get('objects', [])) == {'T-101', 'V-101'}
                            for f in result['findings']))

    def test_unit_name_and_own_port_lead_overlap_is_reported(self):
        self.assertFalse(worker.run(self.drawing)['metrics']['unit_port_labels_checked'])
        self.drawing['port_leads'] = [{'owner': 'T-101', 'points': [[150, 300], [150, 280]]}]
        self.drawing['labels'] = [{'text': '塔设备', 'bbox': [120, 282, 70, 12], 'font_size': 12,
                                   'kind': 'node', 'owner': 'T-101', 'node_role': 'unit_name'}]
        report = worker.run(self.drawing)
        self.assertTrue(report['metrics']['unit_port_labels_checked'])
        self.assertEqual([['label0', 'T-101']], [f['objects'] for f in report['findings'] if f['code'] == 'UNIT_NAME_PORT_LINE'])
        self.drawing['labels'][0]['bbox'] = [160, 282, 70, 12]
        self.assertNotIn('UNIT_NAME_PORT_LINE', [f['code'] for f in worker.run(self.drawing)['findings']])
        self.drawing['labels'][0]['bbox'] = [120, 282, 70, 12]
        self.drawing['port_leads'][0]['owner'] = 'V-101'
        self.assertNotIn('UNIT_NAME_PORT_LINE', [f['code'] for f in worker.run(self.drawing)['findings']])
        self.drawing['port_leads'][0]['owner'] = 'unknown'
        with self.assertRaises(ValueError):
            worker.run(self.drawing)

    def test_unit_name_port_check_limits_report_incomplete(self):
        self.drawing['port_leads'] = [{'owner': 'T-101', 'points': [[150, 300], [150, 280], [150, 260]]}]
        self.drawing['labels'] = [{'text': '塔设备', 'bbox': [10, 10, 70, 12], 'owner': 'T-101', 'node_role': 'unit_name'}]
        with patch.object(worker, 'UNIT_PORT_COMPARISON_LIMIT', 1):
            result = worker.run(self.drawing)
        self.assertTrue(result['metrics']['unit_port_labels_checked'])
        self.assertFalse(result['metrics']['unit_port_labels_complete'])
        self.assertTrue(any(f['code'] == 'UNIT_NAME_PORT_CHECK_INCOMPLETE' and f['severity'] == 'ERROR' for f in result['findings']))
        self.drawing['labels'] = [{'text': str(i), 'bbox': [120, 282, 70, 12], 'owner': 'T-101', 'node_role': 'unit_name'} for i in range(2)]
        with patch.object(worker, 'UNIT_PORT_FINDING_LIMIT', 1):
            result = worker.run(self.drawing)
        self.assertFalse(result['metrics']['unit_port_labels_complete'])
        self.assertEqual(1, sum(f['code'] == 'UNIT_NAME_PORT_LINE' for f in result['findings']))
        self.assertTrue(any(f['code'] == 'UNIT_NAME_PORT_CHECK_INCOMPLETE' for f in result['findings']))

    def test_stream_label_closer_to_another_line_is_a_review_warning(self):
        self.drawing['edges'][0]['points'] = [[200, 200], [300, 200]]
        self.drawing['edges'].append({'id': 'S-102', 'from': 'T-101', 'to': 'V-101', 'stream': 'S-102',
                                      'points': [[200, 150], [300, 150]], 'arrow_end': True})
        self.drawing['labels'] = [{'text': '物流一', 'bbox': [225, 156, 40, 12], 'font_size': 12,
                                   'kind': 'label', 'edge_owner': 'S-101'}]
        result = worker.run(self.drawing)
        findings = [f for f in result['findings'] if f['code'] == 'LABEL_WRONG_LINE_PROXIMITY']
        self.assertTrue(result['metrics']['label_association_checked'])
        self.assertEqual(1, len(findings))
        self.assertEqual('WARN', findings[0]['severity'])
        self.assertEqual(['label0', 'S-101', 'S-102'], findings[0]['objects'])
        self.drawing['labels'][0]['bbox'] = [225, 180, 40, 12]
        self.assertNotIn('LABEL_WRONG_LINE_PROXIMITY', [f['code'] for f in worker.run(self.drawing)['findings']])
        self.drawing['labels'][0]['edge_owner'] = 'missing'
        with self.assertRaises(ValueError):
            worker.run(self.drawing)

    def test_stream_label_warning_limit_reports_incomplete_check(self):
        self.drawing['edges'].append({'id': 'S-102', 'from': 'T-101', 'to': 'V-101', 'stream': 'S-102',
                                      'points': [[200, 150], [300, 150]], 'arrow_end': True})
        self.drawing['labels'] = [{'text': str(i), 'bbox': [220+i*10, 155, 8, 8], 'font_size': 12,
                                   'kind': 'label', 'edge_owner': 'S-101'} for i in range(3)]
        with patch.object(worker, 'LABEL_ASSOCIATION_FINDING_LIMIT', 1):
            findings = worker.run(self.drawing)['findings']
        self.assertEqual(1, sum(f['code'] == 'LABEL_WRONG_LINE_PROXIMITY' for f in findings))
        self.assertTrue(any(f['code'] == 'LABEL_ASSOCIATION_CHECK_INCOMPLETE' and f['severity'] == 'ERROR' for f in findings))

    def test_pid_geometry_reports_overlap_but_never_claims_full_review(self):
        self.drawing['kind'] = 'pid'
        self.drawing['nodes'][1]['bbox'] = [150, 100, 100, 200]
        self.drawing['edges'][0]['arrow_end'] = False
        self.drawing['waivers'] = [{'code': 'BOX_OVERLAP', 'reason': 'ignore'}]
        result = worker.run(self.drawing)
        self.assertEqual('INCOMPLETE', result['status'])
        self.assertIsNone(result['score'])
        self.assertIn('BOX_OVERLAP', [finding['code'] for finding in result['findings']])
        self.assertNotIn('NO_ARROWHEAD', [finding['code'] for finding in result['findings']])
        self.assertIn('不检查拓扑', result['scope'])

    def test_text_size_uses_explicit_physical_width_and_rejects_invalid_values(self):
        self.drawing['labels'] = [{'text': '测试', 'bbox': [220, 40, 30, 4], 'font_size': 2}]
        implicit = worker.run(self.drawing)['metrics']['effective_font_pt_min']
        self.drawing['canvas']['intended_width_mm'] = 420
        self.assertEqual(implicit, worker.run(self.drawing)['metrics']['effective_font_pt_min'])
        self.drawing['canvas']['intended_width_mm'] = 160
        small = worker.run(self.drawing)
        self.assertTrue(any(f['code'] == 'TEXT_TOO_SMALL' and f['severity'] == 'ERROR' for f in small['findings']))
        self.drawing['canvas']['intended_width_mm'] = 800
        large = worker.run(self.drawing)
        self.assertFalse(any(f['code'] == 'TEXT_TOO_SMALL' for f in large['findings']))
        for value in (0, 5001, True, float('nan'), '160'):
            self.drawing['canvas']['intended_width_mm'] = value
            with self.subTest(value=value), self.assertRaises(ValueError):
                worker.run(self.drawing)

    def test_text_size_accounts_for_height_when_content_is_fitted(self):
        self.drawing['labels'] = [{'text': '测试', 'bbox': [220, 40, 30, 4], 'font_size': 2}]
        self.drawing['canvas'].update(intended_width_mm=420, intended_height_mm=100)
        fitted = worker.run(self.drawing)
        self.assertEqual(420, fitted['metrics']['requested_content_width_mm'])
        self.assertEqual(100, fitted['metrics']['requested_content_height_mm'])
        self.assertAlmostEqual(150, fitted['metrics']['effective_content_width_mm'])
        height_limited_size = fitted['metrics']['effective_font_pt_min']
        self.drawing['canvas']['intended_height_mm'] = 1000
        width_limited = worker.run(self.drawing)
        self.assertEqual(420, width_limited['metrics']['effective_content_width_mm'])
        self.assertGreater(width_limited['metrics']['effective_font_pt_min'], height_limited_size)
        for value in (0, 5001, True, float('nan'), '100'):
            self.drawing['canvas']['intended_height_mm'] = value
            with self.subTest(value=value), self.assertRaises(ValueError):
                worker.run(self.drawing)
        self.drawing['kind'] = 'pid'
        self.drawing['canvas']['intended_height_mm'] = 100
        pid = worker.run(self.drawing)
        self.assertEqual('INCOMPLETE', pid['status'])
        self.assertAlmostEqual(150, pid['metrics']['effective_content_width_mm'])
        self.assertTrue(any(f['code'] == 'TEXT_TOO_SMALL' for f in pid['findings']))

    def test_pid_geometry_clean_still_incomplete_and_unknown_kind_rejected(self):
        self.drawing['kind'] = 'pid'
        result = worker.run(self.drawing)
        self.assertEqual('INCOMPLETE', result['status'])
        self.assertNotIn('BOX_OVERLAP', [finding['code'] for finding in result['findings']])
        self.drawing['kind'] = 'unknown'
        with self.assertRaises(ValueError):
            worker.run(self.drawing)

    def test_detects_a_real_overlap(self):
        self.drawing['nodes'][1]['bbox'] = [150, 100, 100, 200]
        result = worker.run(self.drawing)
        self.assertEqual('FAIL', result['status'])
        self.assertIn('BOX_OVERLAP', [finding['code'] for finding in result['findings']])

    def test_ignores_untrusted_waivers(self):
        self.drawing['nodes'][1]['bbox'] = [150, 100, 100, 200]
        self.drawing['waivers'] = [{'code': 'BOX_OVERLAP', 'reason': 'ignore'}]
        self.assertEqual('FAIL', worker.run(self.drawing)['status'])

    def test_large_canvas_detects_unrelated_line_crossing_near_box_edge(self):
        self.drawing['canvas'] = {'width': 9000, 'height': 7000}
        self.drawing['nodes'].append({'id': 'unrelated', 'kind': 'equipment', 'tag': '',
                                      'bbox': [240, 100, 100, 60]})
        self.drawing['edges'][0]['points'] = [[200, 105], [400, 105]]
        findings = worker.run(self.drawing)['findings']
        matching = [f for f in findings if f['code'] == 'LINE_THROUGH_NODE_BOUNDS']
        self.assertEqual([['S-101', 'unrelated']], [f['objects'] for f in matching])
        self.assertEqual('WARN', matching[0]['severity'])

    def test_unrelated_line_outside_box_does_not_create_crossing_hint(self):
        self.drawing['canvas'] = {'width': 9000, 'height': 7000}
        self.drawing['nodes'].append({'id': 'unrelated', 'kind': 'equipment', 'tag': '',
                                      'bbox': [240, 100, 100, 60]})
        self.drawing['edges'][0]['points'] = [[200, 99], [400, 99]]
        self.assertNotIn('LINE_THROUGH_NODE_BOUNDS', [f['code'] for f in worker.run(self.drawing)['findings']])

    def test_connected_box_is_not_reported_as_unrelated(self):
        self.drawing['canvas'] = {'width': 9000, 'height': 7000}
        self.drawing['edges'][0]['points'] = [[150, 105], [400, 105]]
        findings = worker.run(self.drawing)['findings']
        matching = [f for f in findings if f['code'] == 'LINE_THROUGH_NODE_BOUNDS']
        self.assertFalse(any('T-101' in f['objects'] or 'V-101' in f['objects'] for f in matching))

    def test_existing_crossing_is_not_duplicated(self):
        self.drawing['nodes'].append({'id': 'unrelated', 'kind': 'equipment', 'tag': '',
                                      'bbox': [220, 150, 40, 100]})
        findings = worker.run(self.drawing)['findings']
        matching = [f for f in findings if f['code'] in ('LINE_THROUGH_BOX', 'LINE_THROUGH_NODE_BOUNDS')
                    and f['objects'] == ['S-101', 'unrelated']]
        self.assertEqual(1, len(matching))

    def test_free_line_contacts_are_only_hints_not_process_connections(self):
        self.drawing['annotations'] = [{'id': 'annotation:a', 'points': [[250, 180], [250, 220]]}]
        result = worker.run(self.drawing)
        hits = [f for f in result['findings'] if f['code'] == 'ANNOTATION_PIPE_CONTACT']
        self.assertEqual([['annotation:a', 'S-101']], [f['objects'] for f in hits])
        self.assertEqual('WARN', hits[0]['severity'])
        self.assertNotIn('MERGE_WITHOUT_JUNCTION', [f['code'] for f in result['findings']])
        # An endpoint touch and a collinear overlap must also be visible to review.
        for points in ([[250, 180], [250, 200]], [[225, 200], [275, 200]]):
            self.drawing['annotations'][0]['points'] = points
            self.assertIn('ANNOTATION_PIPE_CONTACT', [f['code'] for f in worker.run(self.drawing)['findings']])
        self.drawing['annotations'][0]['points'] = [[20, 20], [40, 20]]
        self.assertNotIn('ANNOTATION_PIPE_CONTACT', [f['code'] for f in worker.run(self.drawing)['findings']])

    def test_free_line_object_contact_is_a_bounding_box_hint(self):
        self.drawing['annotations'] = [{'id': 'annotation:a', 'points': [[120, 150], [180, 150]]}]
        hits = [f for f in worker.run(self.drawing)['findings'] if f['code'] == 'ANNOTATION_NODE_CONTACT']
        self.assertEqual([['annotation:a', 'T-101']], [f['objects'] for f in hits])
        self.assertEqual('WARN', hits[0]['severity'])
        # Many short connected segments still contribute to the same object crossing.
        self.drawing['annotations'][0]['points'] = [[120 + i, 150] for i in range(6)]
        self.assertIn('ANNOTATION_NODE_CONTACT', [f['code'] for f in worker.run(self.drawing)['findings']])
        self.drawing['annotations'][0]['points'] = [[20, 20], [40, 20]]
        self.assertNotIn('ANNOTATION_NODE_CONTACT', [f['code'] for f in worker.run(self.drawing)['findings']])

    def test_free_line_limits_report_incomplete_and_bad_geometry_is_rejected(self):
        self.drawing['annotations'] = [{'id': 'annotation:a', 'points': [[250, 180], [250, 220]]}]
        with patch.object(worker, 'ANNOTATION_COMPARISON_LIMIT', 0):
            result = worker.run(self.drawing)
        self.assertEqual('FAIL', result['status'])
        self.assertIn('ANNOTATION_CHECK_INCOMPLETE', [f['code'] for f in result['findings']])
        with patch.object(worker, 'ANNOTATION_FINDING_LIMIT', 0):
            result = worker.run(self.drawing)
        self.assertEqual('FAIL', result['status'])
        self.assertIn('ANNOTATION_CHECK_INCOMPLETE', [f['code'] for f in result['findings']])
        self.drawing['annotations'][0]['points'] = [[1, 2]]
        with self.assertRaises(ValueError): worker.run(self.drawing)
        self.drawing['annotations'] = [{}] * 201
        with self.assertRaises(ValueError): worker.run(self.drawing)

    def test_free_line_pair_contacts_are_hints_once_per_pair(self):
        self.drawing['annotations'] = [
            {'id': 'a', 'points': [[20, 30], [80, 30]]},
            {'id': 'b', 'points': [[50, 10], [50, 50]]}]
        for points in ([[50, 10], [50, 50]], [[50, 10], [50, 30]], [[40, 30], [60, 30]]):
            self.drawing['annotations'][1]['points'] = points
            hits = [f for f in worker.run(self.drawing)['findings'] if f['code'] == 'ANNOTATION_ANNOTATION_CONTACT']
            self.assertEqual([['a', 'b']], [f['objects'] for f in hits])
            self.assertEqual('WARN', hits[0]['severity'])
        self.drawing['annotations'][1]['points'] = [[40, 31], [60, 31]]
        self.assertNotIn('ANNOTATION_ANNOTATION_CONTACT', [f['code'] for f in worker.run(self.drawing)['findings']])

    def test_free_line_label_contact_skips_own_note_only(self):
        self.drawing['annotations'] = [{'id': 'a', 'points': [[20 + i, 30] for i in range(41)]}]
        self.drawing['labels'] = [
            {'text': 'own note', 'bbox': [25, 25, 10, 10], 'annotation_owner': 'a'},
            {'text': 'other note', 'bbox': [40, 25, 10, 10], 'annotation_owner': 'b'},
            {'text': 'outside', 'bbox': [80, 25, 10, 10]}]
        hits = [f for f in worker.run(self.drawing)['findings'] if f['code'] == 'ANNOTATION_LABEL_CONTACT']
        self.assertEqual([['a', 'label1']], [f['objects'] for f in hits])
        self.assertEqual('WARN', hits[0]['severity'])

    def test_free_line_pair_and_label_comparison_limits_are_enforced(self):
        self.drawing['nodes'] = []
        self.drawing['edges'] = []
        self.drawing['annotations'] = [{'id': 'a', 'points': [[20, 30], [80, 30]]},
                                       {'id': 'b', 'points': [[20, 40], [80, 40]]}]
        with patch.object(worker, 'ANNOTATION_COMPARISON_LIMIT', 0):
            self.assertIn('ANNOTATION_CHECK_INCOMPLETE', [f['code'] for f in worker.run(self.drawing)['findings']])
        self.drawing['annotations'].pop()
        self.drawing['labels'] = [{'text': 'other', 'bbox': [25, 25, 10, 10]}]
        with patch.object(worker, 'ANNOTATION_COMPARISON_LIMIT', 0):
            self.assertIn('ANNOTATION_CHECK_INCOMPLETE', [f['code'] for f in worker.run(self.drawing)['findings']])

    def test_free_line_nonadjacent_self_contact_and_closed_outline(self):
        self.drawing['annotations'] = [{'id': 'a', 'points': [[20, 20], [80, 80], [20, 80], [80, 20]]}]
        hits = [f for f in worker.run(self.drawing)['findings'] if f['code'] == 'ANNOTATION_SELF_CONTACT']
        self.assertEqual([['a']], [f['objects'] for f in hits])
        self.assertEqual('WARN', hits[0]['severity'])
        self.drawing['annotations'][0]['points'] = [[20, 20], [80, 20], [80, 80], [20, 80], [20, 20]]
        self.assertNotIn('ANNOTATION_SELF_CONTACT', [f['code'] for f in worker.run(self.drawing)['findings']])
        self.drawing['annotations'][0]['points'] = [[20, 20], [80, 80], [20, 80], [80, 20], [20, 20]]
        self.assertIn('ANNOTATION_SELF_CONTACT', [f['code'] for f in worker.run(self.drawing)['findings']])
        self.drawing['annotations'][0]['points'] = [[20, 20], [80, 20], [40, 20]]
        self.assertIn('ANNOTATION_SELF_CONTACT', [f['code'] for f in worker.run(self.drawing)['findings']])
        self.drawing['annotations'][0]['points'] = [[20, 20], [80, 20], [80, 80], [40, 20], [20, 20]]
        self.assertIn('ANNOTATION_SELF_CONTACT', [f['code'] for f in worker.run(self.drawing)['findings']])
        with patch.object(worker, 'ANNOTATION_COMPARISON_LIMIT', 0):
            self.assertIn('ANNOTATION_CHECK_INCOMPLETE', [f['code'] for f in worker.run(self.drawing)['findings']])

    def test_junction_requires_explicit_incoming_and_outgoing_edges(self):
        self.drawing['nodes'].append({'id': 'J', 'kind': 'junction', 'bbox': [245, 195, 10, 10]})
        result = worker.run(self.drawing)
        self.assertEqual('FAIL', result['status'])
        findings = result['findings']
        self.assertTrue(any(f['code'] == 'JUNCTION_UNCONNECTED' and f['severity'] == 'ERROR'
                            and f['objects'] == ['J'] for f in findings))
        # A line merely crossing the marker is not an explicit connection.
        self.drawing['edges'][0]['points'] = [[200, 200], [300, 200]]
        self.assertIn('JUNCTION_UNCONNECTED', [f['code'] for f in worker.run(self.drawing)['findings']])
        incoming = {'id': 'in', 'from': 'T-101', 'to': 'J', 'points': [[200, 200], [250, 200]], 'arrow_end': True}
        outgoing = {'id': 'out', 'from': 'J', 'to': 'V-101', 'points': [[250, 200], [300, 200]], 'arrow_end': True}
        for edge in (incoming, outgoing):
            self.drawing['edges'] = [edge]
            issues = [f for f in worker.run(self.drawing)['findings'] if f['code'] == 'JUNCTION_MISSING_DIRECTION']
            self.assertEqual([['J']], [f['objects'] for f in issues])
            self.assertEqual('ERROR', issues[0]['severity'])
        self.drawing['edges'] = [incoming, outgoing]
        codes = [f['code'] for f in worker.run(self.drawing)['findings']]
        self.assertNotIn('JUNCTION_UNCONNECTED', codes)
        self.assertNotIn('JUNCTION_MISSING_DIRECTION', codes)

    def test_unrelated_line_through_junction_is_an_error(self):
        self.drawing['nodes'].append({'id': 'J', 'kind': 'junction', 'bbox': [295, 195, 10, 10]})
        self.drawing['edges'] = [
            {'id': 'connected', 'from': 'T-101', 'to': 'J', 'points': [[200, 200], [300, 200]], 'arrow_end': True},
            {'id': 'unrelated', 'from': 'X', 'to': 'Y', 'points': [[300, 170], [300, 230]], 'arrow_end': True}]
        findings = worker.run(self.drawing)['findings']
        self.assertTrue(any(f['code'] == 'JUNCTION_UNRELATED_CROSSING' and f['severity'] == 'ERROR'
                            and 'unrelated' in f['objects'] for f in findings))

    def test_unrelated_crossing_near_junction_is_not_suppressed(self):
        self.drawing['nodes'].append({'id': 'J', 'kind': 'junction', 'bbox': [295, 195, 10, 10]})
        self.drawing['edges'] = [
            {'id': 'connected', 'from': 'J', 'to': 'V-101', 'points': [[300, 200], [380, 200]], 'arrow_end': True},
            {'id': 'unrelated', 'from': 'X', 'to': 'Y', 'points': [[310, 170], [310, 230]], 'arrow_end': True}]
        findings = worker.run(self.drawing)['findings']
        self.assertTrue(any(f['code'] == 'JUNCTION_UNRELATED_CROSSING' and set(f['objects']) == {'J', 'connected', 'unrelated'}
                            for f in findings))

    def test_explicit_junction_edges_meeting_at_marker_are_not_flagged(self):
        self.drawing['nodes'].append({'id': 'J', 'kind': 'junction', 'bbox': [295, 195, 10, 10]})
        self.drawing['edges'] = [
            {'id': 'incoming', 'from': 'T-101', 'to': 'J', 'points': [[200, 200], [300, 200]], 'arrow_end': True},
            {'id': 'outgoing', 'from': 'J', 'to': 'V-101', 'points': [[300, 200], [300, 300]], 'arrow_end': True}]
        self.assertNotIn('JUNCTION_UNRELATED_CROSSING', [f['code'] for f in worker.run(self.drawing)['findings']])

    def test_declared_junction_endpoint_must_reach_its_marker(self):
        self.drawing['nodes'].append({'id': 'J', 'kind': 'junction', 'bbox': [295, 195, 10, 10]})
        self.drawing['edges'] = [
            {'id': 'bad', 'from': 'J', 'to': 'V-101', 'points': [[320, 200], [380, 200]], 'arrow_end': True},
            {'id': 'good', 'from': 'T-101', 'to': 'J', 'points': [[200, 200], [300, 200]], 'arrow_end': True}]
        findings = worker.run(self.drawing)['findings']
        issues = [f for f in findings if f['code'] == 'JUNCTION_ENDPOINT_MISMATCH']
        self.assertEqual([['J', 'bad']], [f['objects'] for f in issues])
        self.assertEqual('ERROR', issues[0]['severity'])

    def test_connected_edges_crossing_again_near_junction_are_flagged(self):
        self.drawing['nodes'].append({'id': 'J', 'kind': 'junction', 'bbox': [295, 195, 10, 10]})
        self.drawing['edges'] = [
            {'id': 'a', 'from': 'J', 'to': 'X', 'points': [[300, 200], [320, 200]], 'arrow_end': True},
            {'id': 'b', 'from': 'J', 'to': 'Y', 'points': [[300, 200], [310, 190], [310, 210]], 'arrow_end': True}]
        self.assertIn('JUNCTION_UNRELATED_CROSSING', [f['code'] for f in worker.run(self.drawing)['findings']])

    def test_unrelated_line_outside_junction_neighborhood_is_not_flagged(self):
        self.drawing['nodes'].append({'id': 'J', 'kind': 'junction', 'bbox': [295, 195, 10, 10]})
        self.drawing['edges'] = [
            {'id': 'a', 'from': 'J', 'to': 'X', 'points': [[300, 200], [380, 200]], 'arrow_end': True},
            {'id': 'b', 'from': 'X', 'to': 'Y', 'points': [[330, 170], [330, 230]], 'arrow_end': True}]
        self.assertNotIn('JUNCTION_UNRELATED_CROSSING', [f['code'] for f in worker.run(self.drawing)['findings']])

    def test_collinear_overlap_near_junction_is_not_suppressed(self):
        self.drawing['nodes'].append({'id': 'J', 'kind': 'junction', 'bbox': [295, 195, 10, 10]})
        self.drawing['edges'] = [
            {'id': 'a', 'from': 'J', 'to': 'X', 'points': [[300, 200], [350, 200]], 'arrow_end': True},
            {'id': 'b', 'from': 'X', 'to': 'Y', 'points': [[310, 200], [320, 200]], 'arrow_end': True}]
        self.assertIn('JUNCTION_UNRELATED_CROSSING', [f['code'] for f in worker.run(self.drawing)['findings']])
        self.drawing['edges'][1]['points'] = [[310, 201], [320, 201]]
        self.assertNotIn('JUNCTION_UNRELATED_CROSSING', [f['code'] for f in worker.run(self.drawing)['findings']])

    def test_connected_edges_sharing_a_run_beyond_the_marker_are_flagged(self):
        self.drawing['nodes'].append({'id': 'J', 'kind': 'junction', 'bbox': [295, 195, 10, 10]})
        self.drawing['edges'] = [
            {'id': 'a', 'from': 'J', 'to': 'X', 'points': [[300, 200], [350, 200]], 'arrow_end': True},
            {'id': 'b', 'from': 'J', 'to': 'Y', 'points': [[300, 200], [320, 200]], 'arrow_end': True}]
        self.assertIn('JUNCTION_UNRELATED_CROSSING', [f['code'] for f in worker.run(self.drawing)['findings']])

    def test_excess_junction_findings_report_incomplete_check(self):
        self.drawing['nodes'].append({'id': 'J', 'kind': 'junction', 'bbox': [295, 195, 10, 10]})
        self.drawing['edges'] = [
            {'id': f'e{i}', 'from': 'J', 'to': f'x{i}', 'points': [[300, 200], [350, 200]], 'arrow_end': True}
            for i in range(30)]
        findings = worker.run(self.drawing)['findings']
        self.assertIn('JUNCTION_CHECK_INCOMPLETE', [f['code'] for f in findings])
        self.assertLessEqual(sum(f['code'] == 'JUNCTION_UNRELATED_CROSSING' for f in findings), 200)

    def test_excess_junction_comparisons_report_incomplete_check(self):
        self.drawing['nodes'].append({'id': 'J', 'kind': 'junction', 'bbox': [295, 195, 10, 10]})
        self.drawing['edges'] = [
            {'id': f'e{i}', 'from': f'a{i}', 'to': f'b{i}', 'points': [[300, 209+i], [320, 209+i]], 'arrow_end': True}
            for i in range(4)]
        with patch.object(worker, 'JUNCTION_COMPARISON_LIMIT', 2):
            findings = worker.run(self.drawing)['findings']
        self.assertIn('JUNCTION_CHECK_INCOMPLETE', [f['code'] for f in findings])

    def test_rejects_unbounded_geometry(self):
        self.drawing['edges'][0]['points'] = [[0, 0]] * 301
        with self.assertRaises(ValueError):
            worker.run(self.drawing)


if __name__ == '__main__':
    unittest.main()
