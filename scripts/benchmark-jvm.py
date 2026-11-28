#!/usr/bin/env python3
"""Fixed-input, isolated-process desktop benchmark; never claims Android camera performance."""
from pathlib import Path
import argparse,hashlib,json,os,platform,re,subprocess,time,uuid
root=Path(__file__).resolve().parent.parent
p=argparse.ArgumentParser()
p.add_argument('--label',required=True)
p.add_argument('--libs',type=Path,default=root/'demo/build/install/demo/lib')
p.add_argument('--forks',type=int,default=2)
a=p.parse_args()
assert 1<=a.forks<=5
base=root/'work/performance';base.mkdir(parents=True,exist_ok=True)
run=base/(a.label+'-'+uuid.uuid4().hex[:8]);run.mkdir()
libs=a.libs.resolve();classpath=os.pathsep.join(str(v) for v in sorted(libs.glob('*.jar')))
assert classpath,'Build :demo:installDist first'
classes=run/'classes';classes.mkdir()
subprocess.run(['javac','--release','17','-cp',classpath,'-d',str(classes),str(root/'scripts/PerformanceProbe.java')],check=True)
cp=str(classes)+os.pathsep+classpath
fixtures=base/'fixtures'
if not (fixtures/'12mp.jpg').exists():
    subprocess.run(['java','-Djava.awt.headless=true','-cp',cp,'PerformanceProbe','fixture',str(fixtures),str(run)],check=True)
results=[]
for case in ['render','render-rotate','verify','export','state-read','state-noop']:
    for fork in range(a.forks):
        cmd=['java','-Xms64m','-Xmx768m','-Djava.awt.headless=true','-cp',cp,'PerformanceProbe',case,str(fixtures),str(run/(case+'-'+str(fork)))]
        if platform.system()=='Darwin':cmd=['/usr/bin/time','-l',*cmd]
        r=subprocess.run(cmd,cwd=root,text=True,capture_output=True,timeout=120)
        assert r.returncode==0,r.stdout+r.stderr
        result=json.loads(r.stdout)
        rss=re.search(r'(\d+)\s+maximum resident set size',r.stderr)
        result.update(fork=fork,processPeakRssBytes=int(rss.group(1)) if rss else None)
        results.append(result)
        print(a.label,case,fork,'median',result['medianMs'],'ms','allocated',result['allocatedBytesPerOp'],flush=True)
summary={'label':a.label,'platform':platform.platform(),'java':subprocess.run(['java','-version'],text=True,capture_output=True).stderr.splitlines()[0],
'fixtureSha256':hashlib.sha256((fixtures/'12mp.jpg').read_bytes()).hexdigest(),'fixtures':'seeded noise, 4000x3000 JPEG, orientation 1/6',
'forks':a.forks,'results':results,'scope':'desktop JVM only; allocations exclude native memory; sampled heap uses 2ms polling; RSS includes warmup',
'libraries':{v.name:hashlib.sha256(v.read_bytes()).hexdigest() for v in sorted(libs.glob('*.jar'))}}
(run/'results.json').write_text(json.dumps(summary,indent=2)+'\n')
(base/(a.label+'.json')).write_text(json.dumps(summary,indent=2)+'\n')
print('Saved',run/'results.json')
