#!/usr/bin/env python3
"""Explicit emulator-only large-image and ten-minute native-camera validation."""
import argparse,json,subprocess
from pathlib import Path
root=Path(__file__).resolve().parents[1]
p=argparse.ArgumentParser()
p.add_argument('--serial',default='emulator-5580')
p.add_argument('--mode',choices=['large','soak'],required=True)
a=p.parse_args()
if not a.serial.startswith('emulator-'):raise SystemExit('Fixture harness accepts only a dedicated emulator.')
adb=[str(root/'.tooling/android-sdk/platform-tools/adb'),'-s',a.serial]
def run(*args):return subprocess.run([*adb,*args],check=True,capture_output=True).stdout
for apk in ['android-app/build/outputs/apk/debug/android-app-debug.apk','android-app/build/outputs/apk/androidTest/debug/android-app-debug-androidTest.apk']:
    run('install','-r',str(root/apk))
output=root/'work/android-build'
with (output/f'performance-{a.mode}-instrumentation.log').open('wb') as log:
    result=subprocess.run([*adb,'shell','am','instrument','-w','-e','class','dev.aicamera.app.PerformanceValidationTest',
        '-e','performanceMode',a.mode,'dev.aicamera.app.test/androidx.test.runner.AndroidJUnitRunner'],stdout=log,stderr=subprocess.STDOUT)
text=(output/f'performance-{a.mode}-instrumentation.log').read_text()
if result.returncode or 'OK (1 test)' not in text:raise SystemExit(text)
files=['large-performance.json'] if a.mode=='large' else ['soak-result.json','soak-metrics.zip']
for name in files:(output/name).write_bytes(run('exec-out','run-as','dev.aicamera.app','cat',f'files/{name}'))
print(output/files[0])
