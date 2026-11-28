#!/usr/bin/env python3
"""Install a project-local Android toolchain from Google's pinned repository archive."""
import argparse
import hashlib
from pathlib import Path
import shutil
import subprocess
import urllib.request
import zipfile

root = Path(__file__).resolve().parent.parent
parser = argparse.ArgumentParser()
parser.add_argument('--accept-licenses', action='store_true', help='Accept standard Android SDK licenses for this local build')
args = parser.parse_args()
sdk = root / '.tooling/android-sdk'
manager = sdk / 'cmdline-tools/19.0/bin/sdkmanager'
downloads = root / '.tooling/android-downloads'
downloads.mkdir(parents=True, exist_ok=True)
if not manager.exists():
    archive = downloads / 'commandlinetools-mac-13114758_latest.zip'
    expected = 'c3e06a1959762e89167d1cbaa988605f6f7c1d24'
    if not archive.exists():
        print('Downloading Android command-line tools 19.0', flush=True)
        with urllib.request.urlopen('https://dl.google.com/android/repository/' + archive.name, timeout=60) as response, archive.open('wb') as output:
            shutil.copyfileobj(response, output)
    if hashlib.sha1(archive.read_bytes()).hexdigest() != expected:
        raise SystemExit('SDK archive checksum differs from the official Google repository')
    staging = downloads / 'unpacked'
    with zipfile.ZipFile(archive) as package:
        package.extractall(staging)
        for info in package.infolist():
            mode = info.external_attr >> 16
            if mode:
                (staging / info.filename).chmod(mode)
    manager.parent.parent.parent.mkdir(parents=True, exist_ok=True)
    shutil.move(staging / 'cmdline-tools', manager.parent.parent)
if args.accept_licenses:
    subprocess.run([str(manager), '--sdk_root=' + str(sdk), '--licenses'], input='y\n' * 100, text=True, check=True)
subprocess.run([str(manager), '--sdk_root=' + str(sdk), 'platforms;android-36', 'build-tools;35.0.0', 'platform-tools'], check=True)
local = root / 'local.properties'
if not local.exists():
    local.write_text('sdk.dir=' + str(sdk) + '\n')
print('Android SDK:', sdk)
