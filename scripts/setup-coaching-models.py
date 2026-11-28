#!/usr/bin/env python3
"""Download only official, pinned model objects. No photos are transmitted."""
from pathlib import Path
import argparse,hashlib,json,os,tempfile,urllib.request

root=Path(__file__).resolve().parent.parent
parser=argparse.ArgumentParser()
parser.add_argument('--directory',type=Path,default=root/'.tooling/coaching-models')
args=parser.parse_args();args.directory.mkdir(parents=True,exist_ok=True)
for model in json.loads((root/'scripts/coaching-models.json').read_text()):
    path=args.directory/model['filename']
    if path.exists() and hashlib.sha256(path.read_bytes()).hexdigest()==model['sha256']:
        print('Verified:',path.name);continue
    url=model['url']+'?generation='+model['generation']
    with urllib.request.urlopen(url,timeout=45) as response:data=response.read(16*1024*1024+1)
    if len(data)!=model['bytes'] or hashlib.sha256(data).hexdigest()!=model['sha256']:
        raise RuntimeError('Model checksum mismatch: '+path.name)
    fd,temp=tempfile.mkstemp(prefix='model-',dir=args.directory)
    try:
        with os.fdopen(fd,'wb') as stream:stream.write(data)
        os.replace(temp,path)
    finally:
        if os.path.exists(temp):os.unlink(temp)
    print('Downloaded and verified:',path.name)
