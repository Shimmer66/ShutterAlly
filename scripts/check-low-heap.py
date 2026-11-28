#!/usr/bin/env python3
"""Compare fixed 12MP renders under constrained JVM heaps; not an Android memory test."""
import argparse
import json
import os
from pathlib import Path
import subprocess
import uuid

root = Path(__file__).resolve().parent.parent
parser = argparse.ArgumentParser()
parser.add_argument('--baseline-libs', required=True, type=Path)
parser.add_argument('--optimized-libs', type=Path, default=root / 'demo/build/install/demo/lib')
parser.add_argument('--heap-mb', nargs='+', type=int, default=[128, 192])
parser.add_argument('--output', type=Path, default=root / 'work/low-heap.json')
args = parser.parse_args()
if any(h < 64 or h > 768 for h in args.heap_mb):
    parser.error('Heaps must be between 64 and 768 MiB')
run = root / 'work/low-heap' / uuid.uuid4().hex[:8]
classes = run / 'classes'; classes.mkdir(parents=True)
libs = {'baseline': args.baseline_libs, 'optimized': args.optimized_libs}
classpath = {label: os.pathsep.join(str(p.resolve()) for p in sorted(directory.glob('*.jar')))
             for label, directory in libs.items()}
if not all(classpath.values()):
    raise SystemExit('Missing runtime JARs')
subprocess.run(['javac', '--release', '17', '-cp', classpath['baseline'], '-d', str(classes),
                str(root / 'scripts/PerformanceProbe.java')], check=True)
fixtures = root / 'work/performance/fixtures'
if not (fixtures / '12mp.jpg').exists():
    raise SystemExit('Run the regular benchmark to prepare fixed fixtures first')
results = []
for heap in args.heap_mb:
    for case in ('render', 'render-rotate'):
        for label, cp in classpath.items():
            cmd = ['java', '-Xms64m', f'-Xmx{heap}m', '-Djava.awt.headless=true', '-cp',
                   str(classes) + os.pathsep + cp, 'PerformanceProbe', case, str(fixtures),
                   str(run / f'{label}-{case}-{heap}')]
            try:
                result = subprocess.run(cmd, text=True, capture_output=True, timeout=120)
            except subprocess.TimeoutExpired:
                results.append({'version': label, 'case': case, 'maxHeapMiB': heap,
                                'exitCode': 124, 'outOfMemory': False, 'timedOut': True})
                print(label, case, heap, 'MiB TIMED OUT', flush=True)
                continue
            entry = {'version': label, 'case': case, 'maxHeapMiB': heap, 'exitCode': result.returncode,
                     'outOfMemory': 'java.lang.OutOfMemoryError' in result.stderr}
            if result.returncode == 0:
                entry['result'] = json.loads(result.stdout)['result']
            else:
                entry['error'] = result.stderr[-2000:]
            results.append(entry)
            print(label, case, heap, 'MiB', 'OK' if result.returncode == 0 else 'FAILED', flush=True)
for case in ('render', 'render-rotate'):
    hashes = {r['result'] for r in results if r['case'] == case and r['exitCode'] == 0}
    if len(hashes) > 1:
        raise SystemExit(f'Inconsistent successful outputs: {case}')
summary = {'scope': 'Desktop JVM heap limits only. Two warmups and five measured renders per process, unique outputs. Does not model native/camera memory or sustained Android use.',
           'results': results, 'allOptimizedSucceeded': all(r['exitCode'] == 0 for r in results if r['version'] == 'optimized')}
args.output.parent.mkdir(parents=True, exist_ok=True)
args.output.write_text(json.dumps(summary, indent=2) + '\n')
print('Saved', args.output)
