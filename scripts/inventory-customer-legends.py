#!/usr/bin/env python3
"""Inventory CADCraft DXF inspection copies without inferring symbol meaning."""
import argparse
import collections
import hashlib
import json
from pathlib import Path

import ezdxf


def inventory(path):
    data = path.read_bytes()
    doc = ezdxf.readfile(path)
    model = doc.modelspace()
    uses = collections.Counter(entity.dxf.name for entity in model.query('INSERT'))
    blocks = []
    for block in doc.blocks:
        if block.name.startswith('*'):
            continue
        blocks.append({'name': block.name, 'entity_count': len(block),
                       'modelspace_insert_count': uses[block.name],
                       'entity_types': dict(collections.Counter(e.dxftype() for e in block))})
    return {'file': path.name, 'sha256': hashlib.sha256(data).hexdigest(),
            'modelspace_entity_count': len(model), 'audit_error_count': len(doc.audit().errors),
            'layouts': doc.layout_names(), 'blocks': blocks,
            'status': 'inspection copy; source correspondence, scope, geometry and ports unverified'}


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('files', nargs='+', type=Path)
    parser.add_argument('--output', required=True, type=Path)
    args = parser.parse_args()
    result = {'format': 'customer-legend-inventory/v1',
              'note': 'Named blocks only; unblocked geometry and anonymous blocks are not inventoried.',
              'files': [inventory(path) for path in args.files]}
    with args.output.open('x', encoding='utf-8') as out:
        json.dump(result, out, ensure_ascii=False, indent=2)
        out.write('\n')


if __name__ == '__main__':
    main()
