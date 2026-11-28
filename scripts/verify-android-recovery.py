#!/usr/bin/env python3
"""Real Android force-stop/restart verification; use only the dedicated emulator, no user API required."""
import argparse
import json
from pathlib import Path
import subprocess
import time

root = Path(__file__).resolve().parents[1]
parser = argparse.ArgumentParser()
parser.add_argument('--serial', default='emulator-5580')
args = parser.parse_args()
if not args.serial.startswith('emulator-'):
    raise SystemExit('This fixture harness only runs on a dedicated emulator.')
adb = [str(root/'.tooling/android-sdk/platform-tools/adb'), '-s', args.serial]
def run(*command):
    return subprocess.run([*adb,*command],check=True,text=True,capture_output=True).stdout
for apk in ['android-app/build/outputs/apk/debug/android-app-debug.apk',
            'android-app/build/outputs/apk/androidTest/debug/android-app-debug-androidTest.apk']:
    run('install','-r',str(root/apk))
def instrument(step):
    result=run('shell','am','instrument','-w','-e','class','dev.aicamera.app.PhotoRecoveryProcessTest',
        '-e','recoveryStep',step,'dev.aicamera.app.test/androidx.test.runner.AndroidJUnitRunner')
    if 'OK (1 test)' not in result:
        raise SystemExit(result)
run('shell','am','force-stop','dev.aicamera.app')
instrument('stage')
for cycle in range(2):
    run('shell','am','force-stop','dev.aicamera.app')
    run('shell','am','start','-n','dev.aicamera.app/.CameraActivity')
    time.sleep(1)
    instrument('verify')
report=json.loads(run('shell','run-as','dev.aicamera.app','cat','files/recovery-result.json'))
report['processRestartCycles']=2
report['device']=args.serial
report['scope']='Android emulator durable outbox; synthetic JPEG fixtures; not Redmi or AI quality validation'
destination=root/'work/android-build/process-recovery-report.json'
destination.write_text(json.dumps(report,ensure_ascii=False,indent=2)+'\n')
print(destination)
