#!/usr/bin/env python3
"""Summarize an explicitly exported metrics ZIP. No pictures, keys, or remote calls are read."""
import argparse,json,math,zipfile
from collections import defaultdict
from pathlib import Path
p=argparse.ArgumentParser()
p.add_argument('archive',type=Path)
p.add_argument('--output',type=Path,required=True)
p.add_argument('--latest-run',action='store_true')
a=p.parse_args()
rows=[]
with zipfile.ZipFile(a.archive) as z:
    scope=json.loads(z.read('scope.json')) if 'scope.json' in z.namelist() else {}
    for name in z.namelist():
        if name.startswith('performance-') and name.endswith('.jsonl'):
            if z.getinfo(name).file_size>1024*1024:raise SystemExit('Unexpectedly large metrics file')
            rows.extend(json.loads(line) for line in z.read(name).decode().splitlines() if line.strip())
if a.latest_run and rows:
    selected=max(rows,key=lambda r:r.get('elapsedNs',0)).get('runId')
    rows=[r for r in rows if r.get('runId')==selected]
    scope['selectedRunId']=selected
def stats(values):
    values=sorted(values)
    return {'count':len(values),'min':values[0] if values else None,'max':values[-1] if values else None,
            'p05':values[math.ceil(len(values)*.05)-1] if len(values)>=20 else None,
            'p50':values[math.ceil(len(values)*.5)-1] if len(values)>=3 else None,
            'p95':values[math.ceil(len(values)*.95)-1] if len(values)>=20 else None}
samples=sorted([r for r in rows if r.get('type')=='resource_sample'],key=lambda r:(r.get('runId',''),r.get('elapsedNs',0)))
memory=[r for r in rows if r.get('type')=='memory_sample' or r.get('type')=='resource_sample' and 'memory' in r]
shots=defaultdict(dict)
for r in sorted(rows,key=lambda r:(r.get('runId',''),r.get('elapsedNs',0))):
    if r.get('captureId') and r.get('type') in ('shutter','published'):
        shots[(r.get('runId'),r['captureId'])].setdefault(r['type'],r['elapsedNs'])
latencies=[(s['published']-s['shutter'])/1e6 for s in shots.values() if 'published' in s and 'shutter' in s and s['published']>=s['shutter']]
fps=[r['submittedFps'] for r in samples if 'submittedFps' in r]
gaps=[(b['elapsedNs']-a['elapsedNs'])/1e6 for a,b in zip(samples,samples[1:]) if a.get('runId')==b.get('runId')]
result={'scope':scope,'events':len(rows),'samples':len(samples),
        'sampledPssKb':stats([r['memory']['totalPssKb'] for r in memory]),
        'samplingCostMs':stats([r['samplingCostNs']/1e6 for r in samples]),
        'fullMemorySamplingCostMs':stats([r['samplingCostNs']/1e6 for r in memory]),
        'fullMemorySamples':len(memory),
        'gpuSubmittedFps':stats(fps),
        'fractionOfSamplesBelow24SubmittedFps':sum(v<24 for v in fps)/len(fps) if fps else None,
        'maximumResourceSampleGapMs':max(gaps) if gaps else None,
        'writeErrorsCumulativeMax':max([r.get('writeErrors',0) for r in rows],default=0),
        'shutterToPublicationMs':stats(latencies),
        'unpairedShutters':sum('shutter' in s and 'published' not in s for s in shots.values()),
        'publicationsWithoutShutter':sum('published' in s and 'shutter' not in s for s in shots.values()),
        'cloudAcceptedReplyMs':stats([r['durationNs']/1e6 for r in rows if r.get('type')=='cloud_reply']),
        'cloudRequests':sum(r.get('type')=='cloud_request' for r in rows),
        'cloudDiscards':sum(r.get('type')=='cloud_discard' for r in rows),
        'cloudErrors':sum(r.get('type')=='cloud_error' for r in rows),
        'droppedEventsCumulativeMax':max([r.get('droppedEvents',0) for r in rows],default=0),
        'limitations':['Percentiles are omitted below 3 samples (p50) or 20 samples (p95)','PSS is sampled, not an exact transient peak','GPU submission throughput is not presented screen fps',
                       'No claim about Redmi or model quality follows from this summary']}
a.output.write_text(json.dumps(result,ensure_ascii=False,indent=2)+'\n')
print(a.output)
