"""End-to-end DWG writeback smoke test against an explicitly isolated server.

Set ASPEN_TEST_URL, ASPEN_TEST_ALLOW_WRITES=1, ASPEN_PID_TEST_DRAWING,
ASPEN_PID_TEST_VERSION, and pass the capture created by verify-pid-cad-capture.mjs.
This creates a new drawing version and must never target the user's main server.
"""
import base64
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
from io import StringIO
from urllib.parse import urlparse
from urllib.request import Request, urlopen

import ezdxf

sys.path.insert(0, str(Path(__file__).resolve().parent))
import dxf_exchange as exchange

origin = os.environ.get('ASPEN_TEST_URL', '').rstrip('/')
parsed = urlparse(origin)
if (parsed.hostname not in ('localhost', '127.0.0.1') or parsed.port in (None, 3188)
        or os.environ.get('ASPEN_TEST_ALLOW_WRITES') != '1'):
    raise SystemExit('需要明确允许写入的隔离本机测试服务')
capture = json.loads(Path(sys.argv[1]).read_text())
snapshot, manifest = capture['snapshot'], capture['manifest']
drawing_id = os.environ['ASPEN_PID_TEST_DRAWING']
version = int(os.environ['ASPEN_PID_TEST_VERSION'])
converter = ['dotnet', 'scripts/dwg_converter/bin/Release/net8.0/AspenDwgConverter.dll']


def call(command, value):
    process = subprocess.run(command, input=json.dumps(value), text=True, capture_output=True, check=True, timeout=90)
    result = json.loads(process.stdout)
    if result.get('error'):
        raise RuntimeError(result['error'])
    return result


def post(path, value):
    request = Request(origin + path, data=json.dumps(value).encode(), headers={'Content-Type': 'application/json'})
    with urlopen(request, timeout=120) as response:
        return json.load(response)


context = {'drawing_id': drawing_id, 'version': version}
export = post('/api/dwg/export', {**context, 'rendered': manifest})
assert export['verified'] and export['dwg_version'] == 'AC1024'
read = call(converter, {'operation': 'read', 'base64': export['base64']})
restored = call([sys.executable, 'scripts/dxf_exchange.py'],
                {'operation': 'restore-dwg', **context, 'snapshot': {},
                 'base64': read['base64'], 'entity_xdata': read['entity_xdata']})
projection = ezdxf.read(StringIO(base64.b64decode(restored['base64']).decode()))
meta = next(exchange.xdata(e) for e in projection.modelspace() if exchange.xdata(e)[:1] == ['META'])
export_id = meta[-1].split(':', 1)[1]
doc = exchange.build_pid(snapshot, drawing_id, version, manifest, export_id)
test_kind = os.environ.get('ASPEN_CAD_TEST_KIND', 'control')
if test_kind == 'station-tag':
    station = snapshot['pid']['pump_stations'][0]
    target = [ 'STATION_TAG', station['unit_id'], 'A-check' ]
    tag = next(e for sheet in doc.layouts for e in sheet.query('TEXT') if exchange.xdata(e) == target)
    expected = 'NRV-REVIEW-01'
    tag.dxf.text = expected
elif test_kind == 'relief':
    valve = next(e for e in doc.modelspace().query('INSERT') if e.get_attrib_text('OID') == 'pid-relief:candidate-column-relief')
    old_offset = next(u for u in snapshot['pid']['utilities'] if u['id'] == 'candidate-column-relief')['valve_offset']
    expected = {'x': old_offset['x'] + 20, 'y': old_offset['y'] + 10}
    valve.translate(20, -10, 0)
elif test_kind == 'control':
    valve = next(e for e in doc.modelspace().query('INSERT') if e.get_attrib_text('OID') == 'pid:cws-control')
    route = [exchange.point(p) for p in manifest['anchor_routes']['utility:candidate-cws']]
    old_anchor = next(item for item in snapshot['pid']['items'] if item['id'] == 'cws-control')['pfd_anchor']['distance']
    expected = .55 if abs(old_anchor - .55) > .01 else .45
    _, center, _ = exchange.anchored_point(route, expected, 0)
    valve.translate(center[0] - 48 - valve.dxf.insert.x, center[1] + 50 - valve.dxf.insert.y, 0)
elif test_kind == 'route':
    all_paths = {}
    for entity in doc.modelspace():
        identity = exchange.xdata(entity)
        if len(identity) == 3 and identity[0] == 'PID_PATH' and identity[1].startswith('stream:'):
            all_paths.setdefault(identity[1], []).append(entity)
    candidates = [(name, paths[0], exchange.plain_pid_polyline(paths[0])) for name, paths in all_paths.items()
                  if len(paths) == 1 and exchange.plain_pid_polyline(paths[0])]
    choice = next(((name, line, points, i) for name, line, points in candidates
                   for i, (a, b) in enumerate(zip(points, points[1:])) if abs(a[0]-b[0]) > 120), None)
    if not choice:
        raise RuntimeError('测试图没有足够长的单段正交工艺管线')
    edge_id, line, points, index = choice
    a, b = points[index:index+2]
    direction = 1 if b[0] > a[0] else -1
    points[index+1:index+1] = [[a[0]+30*direction, a[1]], [a[0]+30*direction, a[1]+30],
                               [b[0]-30*direction, b[1]+30], [b[0]-30*direction, b[1]]]
    line.vertices.clear()
    line.append_vertices(points)
    expected = edge_id
elif test_kind == 'connection':
    edge_id = 'stream:feed-heated'
    paths = [e for e in doc.modelspace() if exchange.xdata(e)[:2] == ['PID_PATH', edge_id]]
    if len(paths) != 1 or not exchange.plain_pid_polyline(paths[0]):
        raise RuntimeError('测试接管不是可验证的单段正交管线')
    line = paths[0]
    points = exchange.plain_pid_polyline(line)
    graph = exchange.layout(snapshot, 'pid')
    node = next(n for n in graph['nodes'] if n['id'] == 'unit:column-01')
    port = next(p for p in node['ports']['items'] if p['id'] == 'port:column-01:reserve')
    target = [node['x'] + port['args']['x'], -(node['y'] + port['args']['y'])]
    points[-1] = target
    if abs(points[-2][0]-target[0]) > exchange.TOL and abs(points[-2][1]-target[1]) > exchange.TOL:
        points.insert(-1, [target[0], points[-2][1]])
    if exchange.close(points[-2], points[-1]):
        points.pop(-2)
    line.vertices.clear()
    line.append_vertices(points)
    expected = {'unit_id': 'column-01', 'port_id': 'reserve'}
else:
    raise ValueError('不支持的 CAD 测试类型')
if os.environ.get('ASPEN_CAD_TEST_INHERITED_LAYERS') == '1':
    # Simulate CAD editors that explicitly write the layer inherited from the
    # containing INSERT onto its attributes, without changing their geometry.
    for insert in doc.modelspace().query('INSERT'):
        for attrib in insert.attribs:
            if attrib.dxf.layer == '0':
                attrib.dxf.layer = insert.dxf.layer
out = StringIO(); doc.write(out)
dwg = call(converter, {'base64': base64.b64encode(out.getvalue().encode()).decode(),
                       'insert_owners': exchange.insert_owners(ezdxf.read(StringIO(out.getvalue())))})
if os.environ.get('ASPEN_CAD_TEST_OUTPUT'):
    Path(os.environ['ASPEN_CAD_TEST_OUTPUT']).write_bytes(base64.b64decode(dwg['base64']))
body = {**context, 'base64': dwg['base64']}
report = post('/api/dxf/inspect', body)
assert not report['blocked'], report['items']
assert report['file_sha256'] == hashlib.sha256(base64.b64decode(dwg['base64'])).hexdigest()
changes = [item for item in report['items'] if item['type'] != 'attribute-layer-normalization']
if test_kind == 'connection':
    assert {item['type'] for item in changes} == {'pid-connection-change', 'pid-line-bends'}, report['items']
    change = next(item for item in changes if item['type'] == 'pid-connection-change')
    bends = next(item for item in changes if item['type'] == 'pid-line-bends')
    assert change['key'] in bends['dependencies']
else:
    assert len(changes) == 1, report['items']
    change = changes[0]
if test_kind == 'station-tag':
    assert change['type'] == 'station-tag' and change['after'] == expected
elif test_kind == 'relief':
    assert change['type'] == 'pid-relief-offset' and all(abs(change['after'][k] - expected[k]) < 1e-5 for k in ('x', 'y'))
elif test_kind == 'control':
    assert change['type'] == 'control-anchor' and abs(change['after']['distance'] - expected) < 1e-5
elif test_kind == 'route':
    assert change['type'] == 'pid-line-bends' and change['key'] == f'pid-line:{expected}:bends'
else:
    assert change['after']['to'] == expected
decisions = {item['key']: ('keep' if item['type'] == 'attribute-layer-normalization' else 'accept')
             for item in report['items']}
saved = post('/api/dxf/apply', {**body, 'file_sha256': report['file_sha256'],
                                'decisions': decisions, 'reviewer': '自动化测试'})
assert saved['version'] == version + 1
with urlopen(f'{origin}/api/assets/drawing/{drawing_id}/versions/{version + 1}') as response:
    stored = json.load(response)
if test_kind == 'station-tag':
    result = next(s for s in stored['snapshot']['pid']['pump_stations'] if s['unit_id'] == target[1])['tags']['A-check']
    assert result == expected
elif test_kind == 'relief':
    result = next(u for u in stored['snapshot']['pid']['utilities'] if u['id'] == 'candidate-column-relief')['valve_offset']
    assert all(abs(result[k] - expected[k]) < 1e-5 for k in ('x', 'y'))
elif test_kind == 'control':
    result = next(i for i in stored['snapshot']['pid']['items'] if i['id'] == 'cws-control')['pfd_anchor']
    assert abs(result['distance'] - expected) < 1e-5
elif test_kind == 'route':
    result = stored['snapshot']['pid_routes'][expected]
    assert result == change['after']
    assert expected[len('stream:'):] in stored['snapshot']['case']['drawing_rules']['pid_cad_route_streams']
else:
    result = next(s for s in stored['snapshot']['case']['streams'] if s['id'] == 'feed-heated')['to']
    assert result == expected
    assert stored['snapshot']['case']['provenance']['review_status'] == 'unreviewed'
    scale = exchange.layout(snapshot, 'pid')['cad_pid_scale']
    for oid, position in manifest['nodes'].items():
        if oid.startswith(('unit:', 'boundary:')):
            saved_position = stored['snapshot']['positions'][oid]
            assert abs(saved_position['x'] * scale - position['x']) < 1e-5
            assert abs(saved_position['y'] - position['y']) < 1e-5
print(json.dumps({'status': 'PASS', 'version': version + 1, 'kind': test_kind, 'position': result}, ensure_ascii=False))
