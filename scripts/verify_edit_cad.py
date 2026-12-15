"""Verify E-104 identity, S-112 vertices and control geometry against capture."""
import json
import math
from pathlib import Path
import re
import sys
import ezdxf


def verify_bridges(model, edges):
    """Compare each cubic control point, not just the number of entities."""
    actual = {}
    for curve in model.query('SPLINE'):
        if not curve.has_xdata('ASPEN_PID_P0'):
            continue
        identity = [pair.value for pair in curve.get_xdata('ASPEN_PID_P0')]
        if identity[0] == 'PID_PATH':
            actual.setdefault(identity[1], []).append(
                [(p[0], -p[1]) for p in curve.control_points])
    count = 0
    for key, path in edges.items():
        start = None
        points = []
        for op, data in re.findall(r'([MLC])([^MLC]+)', path):
            parts = [float(x) for x in data.replace(',', ' ').split()]
            if op == 'C':
                if not points:
                    points.append(start)
                points.extend(zip(parts[::2], parts[1::2]))
                continue
            if points:
                found = next((line for line in actual.get(key, []) if len(line) == len(points)
                              and all(math.dist(a, b) < 1e-4 for a, b in zip(line, points))), None)
                assert found is not None, (key, points)
                actual[key].remove(found)
                points = []
                count += 1
            start = tuple(parts[-2:])
        assert not points, key
    assert count > 0 and not any(actual.values()), actual
    print('Verified X6 / DXF bridges', count)


def verify(directory):
    receipt = json.loads((directory / 'receipt.json').read_text())
    assert receipt['fields']['pid'] == 'matches_preview'
    ident = None
    for kind in ['pfd', 'pid']:
        manifest = json.loads((directory / f'{kind}-manifest.json').read_text())
        captured = manifest['rendered']
        dwg = json.loads((directory / f'{kind}-dwg.json').read_text())
        assert dwg['verified'] and dwg['version'] == manifest['context']['version'] == 3
        assert receipt['drawing_id'] == manifest['context']['drawing_id'] == dwg['drawing_id']
        assert (directory / f'{kind}.dwg').read_bytes()[:6].decode() == dwg['dwg_version']
        doc = ezdxf.readfile(directory / f'{kind}.dxf')
        audit = doc.audit()
        assert not audit.errors
        model = doc.modelspace()
        if kind == 'pid':
            report = json.loads((directory / 'pid-pfd.json').read_text())
            assert report['counts']['ERROR'] == 0
            assert report['metrics']['effective_font_pt_min'] >= 5
            assert report['metrics']['crossings'] == 0 and not report['findings'], report['findings']
            verify_bridges(model, captured['edges'])
        if kind == 'pfd':
            report = json.loads((directory / 'pfd-pfd.json').read_text())
            assert report['status'] == 'PASS' and not report['waived'], report['findings']
            assert report['counts']['ERROR'] == report['counts']['WARN'] == 0
            metrics = report['metrics']
            assert metrics['frame_title_present'] and metrics['frame_footer_present']
            assert metrics['unit_port_labels_complete'] and metrics['control_signal_crossings_checked']
            assert metrics['crossings'] == 0 and metrics['effective_font_pt_min'] >= 5
            assert metrics['pfd_control_bindings_checked'] == len(captured['controls']) == 18
            assert metrics['control_signals'] == len(captured['signals']) == 4
            for key, layer in [('signals', 'SIGNAL'), ('leads', 'LEADER')]:
                wires = {e.get_xdata('ASPEN_PID_P0')[1].value: list(e.vertices_in_wcs())
                         for e in model.query('LWPOLYLINE') if e.dxf.layer == 'PFD-CONTROL-' + layer}
                assert wires.keys() == captured[key].keys()
                for oid, points in wires.items():
                    path_xy = re.findall(r'[ML]\s*([-0-9.]+)\s+([-0-9.]+)', captured[key][oid])
                    assert len(points) == len(path_xy)
                    assert all(math.dist((p.x, -p.y), (float(x), float(y))) < 1e-5
                               for p, (x, y) in zip(points, path_xy)), oid
            matches = [e for e in model.query('INSERT') if e.get_attrib_text('NAME', '').startswith('TI-')]
            (item,) = matches
            assert item.get_attrib_text('STREAM') == 'distillate-cooled'
            ident = item.get_attrib_text('OID').split(':', 1)[1]
            tag = item.get_attrib_text('NAME').split(' ')[0]
            position = captured['controls'][ident]
            path = captured['streams']['distillate-cooled']
        else:
            (item,) = [e for e in model.query('INSERT') if e.get_attrib_text('OID', '') == 'pid:' + ident]
            text = [e.dxf.text for e in doc.blocks[item.dxf.name].query('TEXT')]
            assert set(tag.split('-')) <= set(text)
            assert any('TIC-204→TV-204' in ''.join(e.dxf.text.split()) for e in model.query('TEXT'))
            position = captured['nodes']['pid:' + ident]
            path = captured['edges']['stream:distillate-cooled']
        assert math.isclose(item.dxf.insert.x, position['x']) and math.isclose(-item.dxf.insert.y, position['y'])
        coords = re.findall(r'[ML]\s*([-0-9.]+)\s+([-0-9.]+)', path)
        assert len(coords) >= 2
        vertices = [(float(x), -float(y)) for x, y in coords]
        polylines = [list(e.get_points('xy')) if e.dxftype() == 'LWPOLYLINE' else list(e.points())
                     for e in model.query('LWPOLYLINE POLYLINE') if e.dxf.layer == 'PFD-PIPING']
        assert any(len(line) == len(vertices) and all(math.dist(pt, tuple(xy)[:2]) < 1e-5
                   for pt, xy in zip(vertices, line)) for line in polylines)
        sheets = dwg['geometry_fidelity']['plot_sheets']
        assert min(p['min_model_text_mm'] for p in sheets if p.get('scale')) >= 2.5
        assert len(sheets) == len(doc.layouts) - 1
        print(kind, tag, 'S-112 vertices', len(coords), 'sheets', len(sheets),
              'min_model_text_mm', min(p['min_model_text_mm'] for p in sheets if p.get('scale')),
              'verified_objects', dwg['verified_objects'])


if __name__ == '__main__':
    verify(Path(sys.argv[1] if len(sys.argv) > 1 else 'artifacts/edit-regression'))
