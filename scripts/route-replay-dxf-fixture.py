"""Create, alter and reopen a temporary synthetic DXF for the route experiment.

This is not the product exporter and cannot verify AutoCAD compatibility.
"""
import json
from pathlib import Path
import sys
from tempfile import TemporaryDirectory

import ezdxf


def run(data):
    points = [data['source'], *data['vertices'], data['target']]
    if len(points) < 5:
        raise ValueError('experiment requires at least three intermediate vertices')
    with TemporaryDirectory(prefix='aspen-route-replay-') as directory:
        path = Path(directory) / 'synthetic.dxf'
        doc = ezdxf.new('R2010')
        doc.appids.new('ASPEN_ROUTE_EXPERIMENT')
        line = doc.modelspace().add_lwpolyline([(p['x'], -p['y']) for p in points])
        line.set_xdata('ASPEN_ROUTE_EXPERIMENT', [(1000, 'stream:overhead')])
        doc.saveas(path)
        edited = ezdxf.readfile(path)
        edge = edited.modelspace().query('LWPOLYLINE').first
        vertices = list(edge.get_points('xy'))
        vertices[2] = (vertices[2][0] + 25, vertices[2][1])
        if data['orthogonal']:
            vertices[3] = (vertices[3][0] + 25, vertices[3][1])
        edge.set_points(vertices, format='xy')
        edited.saveas(path)
        loaded = ezdxf.readfile(path).modelspace().query('LWPOLYLINE').first
        if [str(v) for code, v in loaded.get_xdata('ASPEN_ROUTE_EXPERIMENT') if code == 1000] != ['stream:overhead']:
            raise ValueError('synthetic identity lost')
        return [{'x': x, 'y': -y} for x, y in loaded.get_points('xy')]


if __name__ == '__main__':
    json.dump(run(json.load(sys.stdin)), sys.stdout)
