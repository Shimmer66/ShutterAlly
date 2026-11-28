#!/usr/bin/env python3
"""Build and black-box verify the SDK-free JVM prototype in fresh, isolated workspaces.
The two intentional terminations affect only child demo JVMs (exit codes 72 and 73).
"""
from pathlib import Path
import argparse,hashlib,json,re,subprocess,uuid,xml.etree.ElementTree as ET

root=Path(__file__).resolve().parent.parent
parser=argparse.ArgumentParser()
parser.add_argument('--skip-build',action='store_true',help='Use the installed distribution and existing JUnit results')
args=parser.parse_args()
if not args.skip_build:
    subprocess.run([str(root/'gradlew'),'-Psdkless=true','test',':demo:installDist',':demo:distZip','--console=plain'],cwd=root,check=True)
cli=root/'demo/build/install/demo/bin/demo'
if not cli.is_file():raise SystemExit('Run ./gradlew :demo:installDist first')
base=root/'work'/('verification-'+uuid.uuid4().hex[:8]);base.mkdir(parents=True)
def state(path):
    envelope=json.loads((path/'state/state.json').read_text());return json.loads(envelope['payload'])
def invoke(command,path,extra=()):
    result=subprocess.run([str(cli),command,'--workspace',str(path),*extra],cwd=root,text=True,capture_output=True,timeout=45)
    return {'exit_code':result.returncode,'stdout':result.stdout.strip(),'stderr':result.stderr.strip()}
results=[]
normal=base/'normal';simulation=invoke('simulate',normal)
assert simulation['exit_code']==0,simulation
repeat=invoke('simulate',normal);assert repeat['exit_code']!=0,'Existing workspace overwritten'
recovery=invoke('recover',normal);assert recovery['exit_code']==0,recovery
s=state(normal);assert len(s['exports'])==1 and list(s['exports'].values())[0]['status']=='COMMITTED'
assert len(list((normal/'library/pictures').glob('*.jpg')))==1
results.append({'scenario':'normal-render-deduplicate-and-safe-workspace','passed':True,'workspace':str(normal),'simulation':simulation,'recovery':recovery})
print('PASS: rendering, repeated-save deduplication and existing-workspace protection',flush=True)
for point,flag,expected in [('after-bytes','--crash-after-bytes',72),('after-publication','--crash-after-publish',73)]:
    path=base/point;crash=invoke('simulate',path,[flag]);assert crash['exit_code']==expected,crash
    before=state(path);recovered=invoke('recover',path);assert recovered['exit_code']==0,recovered
    final=state(path);assert len(final['exports'])==1 and list(final['exports'].values())[0]['status']=='COMMITTED'
    assert len(list((path/'library/pictures').glob('*.jpg')))==1
    results.append({'scenario':'real-child-process-termination-'+point,'passed':True,'workspace':str(path),'expected_exit_code':expected,'crash':crash,'state_before_recovery':[j['status'] for j in before['exports'].values()],'recovery':recovered})
    print(f'PASS: child process exit {expected} at {point}; restart yields one photo',flush=True)
bad=base/'invalid-image';input_file=base/'invalid.jpg';input_file.write_bytes(b'not a valid JPEG')
failure=invoke('simulate',bad,['--input',str(input_file)]);assert failure['exit_code']!=0
assert (bad/'private/demo/asset-1/original.jpg').read_bytes()==input_file.read_bytes()
assert len(list((bad/'library/pictures').glob('*.jpg')))==0
bad_recovery=invoke('recover',bad);assert bad_recovery['exit_code']==2,bad_recovery
assert json.loads(bad_recovery['stdout'])['status']=='NEEDS_ATTENTION'
results.append({'scenario':'invalid-image-quarantine','passed':True,'workspace':str(bad),'retained_original_bytes':True,'visible_photos':0})
print('PASS: invalid JPEG retained and prevented from publication',flush=True)
changed=base/'changed-original';assert invoke('simulate',changed)['exit_code']==0
before=state(changed);asset=before['assets']['asset-1'];expected=asset['original']
source=changed/'private'/expected['key'];replacement=changed/'private'/asset['results']['warm-v1']['key']
source.write_bytes(replacement.read_bytes())
for _ in range(2):
    changed_recovery=invoke('recover',changed)
    assert changed_recovery['exit_code']==2,changed_recovery
    assert json.loads(changed_recovery['stdout'])['status']=='NEEDS_ATTENTION'
    manifest=json.loads(json.loads((changed/'private/demo/_captures/capture-1.json').read_text())['payload'])
    assert manifest['state']=='QUARANTINED' and manifest['original']==expected
    assert state(changed)['assets']['asset-1']['original']==expected
    assert source.read_bytes()==replacement.read_bytes(),'Changed bytes must be retained for inspection'
assert len(list((changed/'library/pictures').glob('*.jpg')))==1
results.append({'scenario':'changed-original-retains-known-fingerprint','passed':True,'workspace':str(changed),'recovery':changed_recovery,'repeated_recovery_checked':True,'existing_photo_preserved':True})
print('PASS: changed valid JPEG quarantined across repeated recovery; known fingerprint and published photo preserved',flush=True)
# Reproduce a workspace left by 0.1.0: its recovery already adopted the changed hash,
# while the asset database still contains the original fingerprint.
manifest_path=changed/'private/demo/_captures/capture-1.json'
manifest['original']={**expected,'sha256':hashlib.sha256(source.read_bytes()).hexdigest(),'size':source.stat().st_size}
manifest['state']='BYTES_DURABLE'
payload=json.dumps(manifest)
manifest_path.write_text(json.dumps({'checksum':hashlib.sha256(payload.encode()).hexdigest(),'payload':payload}))
conflict_recovery=invoke('recover',changed)
assert conflict_recovery['exit_code']==2,conflict_recovery
conflict_report=json.loads(conflict_recovery['stdout'])
assert conflict_report['status']=='NEEDS_ATTENTION' and conflict_report['fingerprintConflicts']==['capture-1']
assert state(changed)['assets']==before['assets'] and state(changed)['exports']==before['exports']
assert len(list((changed/'library/pictures').glob('*.jpg')))==1
results.append({'scenario':'legacy-manifest-asset-fingerprint-conflict','passed':True,'workspace':str(changed),'recovery':conflict_recovery,'asset_records_unchanged':True,'export_records_unchanged':True})
print('PASS: historical manifest/asset fingerprint conflict blocks processing without changing assets or published photos',flush=True)
suites=[]
for path in root.glob('*/build/test-results/test/TEST-*.xml'):
    result=ET.parse(path).getroot()
    suites.append({key:int(result.attrib.get(key,0)) for key in ['tests','failures','errors','skipped']} | {'name':result.attrib['name']})
assert suites and all(s['failures']==0 and s['errors']==0 for s in suites)
android_imports=[]
for module in ['core','jvm-adapters','demo']:
    for path in (root/module/'src').rglob('*.kt'):
        if re.search(r'^import\s+androidx?\.',path.read_text(),re.M):android_imports.append(str(path.relative_to(root)))
assert not android_imports,'Unexpected Android API imports'
build_files=[root/module/'build.gradle.kts' for module in ['core','jvm-adapters','demo']]
assert not any(re.search(r'com\.android\.(application|library)|kotlin\("android"\)',p.read_text()) for p in build_files),'Unexpected Android build plugin'
summary={'implementation_date':'2026-11-04','code_version':re.search(r'version = "([^"]+)"',(root/'build.gradle.kts').read_text()).group(1),'uses_android_sdk':False,'unit_and_integration_tests':sum(s['tests'] for s in suites),'failed_tests':sum(s['failures']+s['errors'] for s in suites),'skipped_tests':sum(s['skipped'] for s in suites),'suites':suites,'scenarios':results,'verification_root':str(base),'hardware_camera_or_gpu_evaluation':False}
(root/'work/implementation-verification.json').write_text(json.dumps(summary,ensure_ascii=False,indent=2))
print(json.dumps({k:v for k,v in summary.items() if k not in ['scenarios','suites']},ensure_ascii=False,indent=2))
