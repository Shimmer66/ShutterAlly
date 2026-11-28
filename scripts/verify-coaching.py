#!/usr/bin/env python3
"""Verify actual JVM coaching/media behavior in fresh workspaces, optionally local models."""
from pathlib import Path
import argparse,json,re,subprocess,uuid,xml.etree.ElementTree as ET

root=Path(__file__).resolve().parent.parent
parser=argparse.ArgumentParser()
parser.add_argument('--skip-build',action='store_true')
parser.add_argument('--with-models',action='store_true')
parser.add_argument('--image',type=Path,help='Local test image for optional CPU models; never uploaded')
parser.add_argument('--face-image',type=Path,help='Optional local face fixture to check face-feature extraction')
args=parser.parse_args()
if args.with_models and not args.image:parser.error('--with-models requires --image')
if not args.skip_build:subprocess.run([str(root/'gradlew'),'-Psdkless=true','test',':demo:installDist',':demo:distZip','--console=plain'],cwd=root,check=True)
cli=root/'demo/build/install/demo/bin/demo';base=root/'work'/('coaching-verification-'+uuid.uuid4().hex[:8]);base.mkdir(parents=True)
results=[]
def invoke(name,extra=(),save=True):
    workspace=base/name
    run=subprocess.run([str(cli),'coach','--workspace',str(workspace),*extra],cwd=root,text=True,capture_output=True,timeout=60)
    assert run.returncode==0,run.stdout+run.stderr
    report=json.loads(run.stdout)
    assert report['humanPhotoQualityValidated'] is False and report['usesRealCamera'] is False
    assert (workspace/'coach-preview.html').is_file()
    if save:results.append({'name':name,'passed':True,'captureResult':report['captureResult'],'deviceCalls':report['deviceCalls'],'visiblePhotoCount':report['visiblePhotoCount'],'workspace':str(workspace)})
    return report

manual=invoke('guidance-only')
assert manual['deviceCalls']==0 and manual['captureResult']=='NOT_REQUESTED'
auto=invoke('auto',['--auto','--expression','GENTLE_SMILE'])
assert auto['captureResult']=='SAVED' and auto['deviceCalls']==auto['visiblePhotoCount']==1
assert 'EXPRESSION' in [e['state']['phase'] for e in auto['events']]
assert auto['finalState']['phase']=='CAPTURED'
recovered=subprocess.run([str(cli),'recover','--workspace',str(base/'auto')],cwd=root,text=True,capture_output=True,timeout=45)
assert recovered.returncode==0,recovered.stdout+recovered.stderr
assert json.loads(recovered.stdout)['visiblePhotoCount']==1
results.append({'name':'coached-photo-recovery-no-duplicate','passed':True})
for scenario,reason in [('cancel','NOT_ARMED'),('stale','COACH_NOT_READY'),('switch','NOT_ARMED'),('skip','NOT_ARMED')]:
    result=invoke(scenario,['--auto','--scenario',scenario])
    assert result['deviceCalls']==result['visiblePhotoCount']==0 and result['captureResult']==reason
    assert not (base/scenario/'private').exists() and not (base/scenario/'state').exists()
    if scenario=='skip':assert result['finalState']['skippedSteps']==['left-arm']
saved=invoke('manual-stale',['--capture','--scenario','stale'])
assert saved['captureResult']=='SAVED' and saved['visiblePhotoCount']==1
source=(base/'auto/coach-input.jsonl').read_text().splitlines()
for name in ['unvalidated','quality-unknown','blink']:
    events=[json.loads(line) for line in source]
    for e in events:
        if e['type']!='frame':continue
        o=e['observation']
        if name=='unvalidated':o['automaticProfileValidated']=False
        if name=='quality-unknown':o['signals'].pop('IMAGE_CLEAR',None)
        if name=='blink' and e['atMs']==1200:o['signals']['EYES_OPEN']['value']=0.
    path=base/(name+'.jsonl');path.write_text('\n'.join(json.dumps(e) for e in events)+'\n')
    result=invoke(name,['--auto','--expression','GENTLE_SMILE','--replay',str(path)])
    assert result['deviceCalls']==result['visiblePhotoCount']==0 and result['finalState']['automaticEligible'] is False
    if name=='blink':assert len(result['finalState']['completedSteps'])==2
repeat=subprocess.run([str(cli),'coach','--workspace',str(base/'auto')],cwd=root,text=True,capture_output=True,timeout=30)
assert repeat.returncode!=0
listed=subprocess.run([str(cli),'coach','--list'],cwd=root,text=True,capture_output=True,check=True,timeout=30)
catalog=json.loads(listed.stdout);assert len(catalog)==3
for pose in catalog:assert (base/'auto'/pose['illustration']).is_file()
for suffix in ['css','js']:assert (base/'auto'/('coach-preview.'+suffix)).is_file()
results.append({'name':'workspace-protection-and-packaged-pose-assets','passed':True})
removed_workspace=base/'removed-voice'
removed=subprocess.run([str(cli),'coach','--voice','--workspace',str(removed_workspace)],cwd=root,text=True,capture_output=True,timeout=30)
assert removed.returncode!=0 and not removed_workspace.exists()
results.append({'name':'removed-cli-option-rejected-before-writing','passed':True})

model_report=None
if args.with_models:
    python=root/'.tooling/coaching-venv/bin/python'
    subprocess.run([str(python),str(root/'scripts/analyze-coaching.py'),'--input',str(args.image.resolve()),'--output',str(base/'cpu-analysis')],cwd=root,check=True,timeout=120)
    model_report=json.loads((base/'cpu-analysis/analysis.json').read_text())
    actual=invoke('real-model-input',['--auto','--pose','simple-front','--replay',str(base/'cpu-analysis/observations.jsonl')])
    assert actual['deviceCalls']==actual['visiblePhotoCount']==0 and actual['finalState']['automaticEligible'] is False
    assert not model_report['automaticProfileValidated'] and not model_report['imagesUploaded']
    negative_image=base/'blank.jpg'
    subprocess.run([str(python),'-c','from PIL import Image; import sys; Image.new("RGB",(160,160),"white").save(sys.argv[1])',str(negative_image)],check=True)
    subprocess.run([str(python),str(root/'scripts/analyze-coaching.py'),'--input',str(negative_image),'--output',str(base/'negative-analysis')],cwd=root,check=True,timeout=120)
    negative=json.loads((base/'negative-analysis/analysis.json').read_text())
    assert negative['detectedCounts']==[0],negative
    results.append({'name':'real-model-negative-no-person','passed':True})
    if args.face_image:
        subprocess.run([str(python),str(root/'scripts/analyze-coaching.py'),'--input',str(args.face_image.resolve()),'--output',str(base/'face-analysis')],cwd=root,check=True,timeout=120)
        face_report=json.loads((base/'face-analysis/analysis.json').read_text())
        assert all(face_report['measuredFeatures'].get(key,0)>0 for key in ['SMILE','EYES_OPEN','HEAD_YAW_DEG'])
        results.append({'name':'real-model-face-feature-extraction','passed':True,'measuredFeatures':face_report['measuredFeatures'],'humanQualityValidated':False})

suites=[ET.parse(p).getroot() for p in root.glob('*/build/test-results/test/TEST-*.xml')]
assert suites and sum(int(s.get('failures'))+int(s.get('errors')) for s in suites)==0
summary={'code_version':re.search(r'version = "([^"]+)"',(root/'build.gradle.kts').read_text()).group(1),'uses_android_sdk':False,'tests':sum(int(s.get('tests')) for s in suites),'failures':0,
    'scenarios':results,'local_cpu_model_analysis':model_report,'verification_root':str(base),
    'natural_pose_or_expression_quality_validated':False,'android_latency_or_20_second_goal_measured':False}
(root/'work/coaching-verification.json').write_text(json.dumps(summary,ensure_ascii=False,indent=2)+'\n')
print(json.dumps(summary,ensure_ascii=False,indent=2))
