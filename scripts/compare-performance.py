#!/usr/bin/env python3
"""Compare isolated JVM probes, refusing fixture or output mismatches."""
import argparse
import json
from pathlib import Path
from statistics import mean

parser = argparse.ArgumentParser()
parser.add_argument('before', type=Path)
parser.add_argument('after', type=Path)
parser.add_argument('--output', type=Path, required=True)
args = parser.parse_args()
before, after = [json.loads(p.read_text()) for p in (args.before, args.after)]
for key in ('platform', 'java', 'fixtureSha256', 'fixtures', 'forks'):
    if before[key] != after[key]:
        raise SystemExit(f'Incompatible benchmark {key}')

cases = {r['case'] for r in before['results']}
if cases != {r['case'] for r in after['results']}:
    raise SystemExit('Benchmark cases differ')
comparison = []
for case in sorted(cases):
    groups = [[r for r in data['results'] if r['case'] == case] for data in (before, after)]
    if any(len(group) != before['forks'] for group in groups):
        raise SystemExit(f'Incomplete forks: {case}')
    if len({r['result'] for group in groups for r in group}) != 1:
        raise SystemExit(f'Output mismatch: {case}')
    if len({r['samples'] for group in groups for r in group}) != 1:
        raise SystemExit(f'Sample count mismatch: {case}')
    row = {'case': case, 'outputMatches': True, 'samplesPerFork': groups[0][0]['samples']}
    for field in ('medianMs', 'allocatedBytesPerOp', 'sampledPeakHeapBytes', 'processPeakRssBytes', 'stateBytes'):
        values = [mean(r[field] for r in group) if all(r[field] is not None for r in group) else None for group in groups]
        row[field] = {'before': values[0], 'after': values[1],
                      'reductionPercent': 100 * (1 - values[1] / values[0]) if values[0] and values[1] is not None else None}
    comparison.append(row)
def version(data):
    return next((name[5:-4] for name in data['libraries'] if name.startswith('core-') and name.endswith('.jar')), 'unknown')

result = {'baselineVersion': version(before), 'optimizedVersion': version(after),
          'aggregation': 'Arithmetic mean of per-fork medians; even sample counts use upper median. Allocation/heap/RSS are per-fork arithmetic means.',
          'comparison': comparison, 'before': before, 'after': after}
args.output.parent.mkdir(parents=True, exist_ok=True)
args.output.write_text(json.dumps(result, indent=2) + '\n')
print(json.dumps(comparison, indent=2))
