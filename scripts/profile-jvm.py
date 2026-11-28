#!/usr/bin/env python3
"""Record JFR CPU/allocation samples separately from latency benchmarks (JDK 17+)."""
import argparse
from collections import defaultdict
import hashlib
import json
import os
from pathlib import Path
import platform
import shutil
import subprocess
import uuid

root = Path(__file__).resolve().parent.parent
parser = argparse.ArgumentParser()
parser.add_argument('--label', required=True)
parser.add_argument('--libs', type=Path, default=root / 'demo/build/install/demo/lib')
parser.add_argument('--cases', nargs='+', choices=['render', 'render-rotate', 'verify', 'export', 'state-read', 'state-noop'],
                    default=['render', 'render-rotate', 'state-read'])
args = parser.parse_args()
java = Path(shutil.which('java')).resolve()
jfr = java.parent / 'jfr'
if not jfr.is_file() and os.uname().sysname == 'Darwin':
    jfr = Path(subprocess.check_output(['/usr/libexec/java_home'], text=True).strip()) / 'bin/jfr'
if not jfr.is_file():
    raise SystemExit('A JDK with the jfr command is required')
run = root / 'work/profiling' / (args.label + '-' + uuid.uuid4().hex[:8])
run.mkdir(parents=True)
classes = run / 'classes'; classes.mkdir()
cp = os.pathsep.join(str(p.resolve()) for p in sorted(args.libs.glob('*.jar')))
if not cp:
    raise SystemExit('Build :demo:installDist first')
subprocess.run(['javac', '--release', '17', '-cp', cp, '-d', str(classes), str(root / 'scripts/PerformanceProbe.java')], check=True)
cp = str(classes) + os.pathsep + cp
fixtures = root / 'work/performance/fixtures'
if not (fixtures / '12mp.jpg').exists():
    subprocess.run(['java', '-Djava.awt.headless=true', '-cp', cp, 'PerformanceProbe', 'fixture', str(fixtures), str(run)], check=True)

def method(frame):
    m = frame['method']
    return m['type']['name'].replace('/', '.') + '.' + m['name']

reports = []
for case in args.cases:
    recording = run / (case + '.jfr')
    cmd = ['java', '-Xms64m', '-Xmx768m', '-Djava.awt.headless=true',
           f'-XX:StartFlightRecording=settings=profile,filename={recording},dumponexit=true',
           '-cp', cp, 'PerformanceProbe', case, str(fixtures), str(run / case)]
    result = subprocess.run(cmd, text=True, capture_output=True, timeout=180)
    (run / (case + '.log')).write_text(result.stdout + result.stderr)
    if result.returncode:
        raise SystemExit(result.stdout + result.stderr)
    printed = subprocess.run([str(jfr), 'print', '--json', '--events',
                              'jdk.ExecutionSample,jdk.ObjectAllocationSample,jdk.GarbageCollection', str(recording)],
                             capture_output=True, text=True, check=True)
    events = json.loads(printed.stdout)['recording']['events']
    cpu = defaultdict(int); allocations = defaultdict(int); gc = 0
    for event in events:
        values = event['values']; frames = (values.get('stackTrace') or {}).get('frames', [])
        if event['type'] == 'jdk.ExecutionSample' and frames:
            cpu[method(frames[0])] += 1
        elif event['type'] == 'jdk.ObjectAllocationSample':
            project = next((method(f) for f in frames if f['method']['type']['name'].startswith('dev/aicamera/')), None)
            owner = project or (method(frames[0]) if frames else 'unknown')
            kind = values['objectClass']['name']
            allocations[owner + ' -> ' + kind] += values['weight']
        elif event['type'] == 'jdk.GarbageCollection':
            gc += 1
    report = {'case': case, 'cpuTopFrames': sorted(cpu.items(), key=lambda x: -x[1])[:15],
              'weightedAllocationSamples': sorted(allocations.items(), key=lambda x: -x[1])[:20], 'gcEvents': gc}
    reports.append(report)
    print(json.dumps(report, indent=2), flush=True)
summary = {'label': args.label, 'platform': platform.platform(),
           'java': subprocess.run(['java', '-version'], text=True, capture_output=True).stderr.splitlines()[0],
           'libraries': {p.name: hashlib.sha256(p.read_bytes()).hexdigest() for p in sorted(args.libs.glob('*.jar'))},
           'scope': 'JFR samples include startup and warmup; weights are estimates, not exact allocation totals. Do not use profiled timings as benchmark results.',
           'reports': reports}
(run / 'summary.json').write_text(json.dumps(summary, indent=2) + '\n')
(run.parent / (args.label + '.json')).write_text(json.dumps(summary, indent=2) + '\n')
print('Saved', run)
