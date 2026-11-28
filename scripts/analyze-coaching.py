#!/usr/bin/env python3
"""Local CPU pose/expression extraction to the JVM replay contract.
Offline prototype: measured landmarks are not aesthetic labels or validated auto authorization.
Install scripts/coaching-requirements.txt and run setup-coaching-models.py once first.
"""
from pathlib import Path
import argparse,hashlib,json,math,os,time

os.environ.setdefault('GLOG_minloglevel','2')
root=Path(__file__).resolve().parent.parent
parser=argparse.ArgumentParser()
parser.add_argument('--input',type=Path,required=True)
parser.add_argument('--output',type=Path,required=True,help='Fresh output directory')
parser.add_argument('--models',type=Path,default=root/'.tooling/coaching-models')
parser.add_argument('--max-frames',type=int,default=300)
args=parser.parse_args()
if not 1<=args.max_frames<=600:parser.error('max-frames must be 1..600')
if not args.input.is_file() or args.input.stat().st_size>256*1024*1024:parser.error('Input limit: 256 MiB')
for model in json.loads((root/'scripts/coaching-models.json').read_text()):
    p=args.models/model['filename']
    if not p.is_file() or hashlib.sha256(p.read_bytes()).hexdigest()!=model['sha256']:
        parser.error('Missing or changed model; run scripts/setup-coaching-models.py')
args.output.mkdir(parents=True,exist_ok=False)

import cv2
import mediapipe as mp
import numpy as np
from PIL import Image,ImageOps

def frames():
    if args.input.suffix.lower() in {'.jpg','.jpeg','.png','.webp'}:
        if args.input.stat().st_size>64*1024*1024:raise ValueError('Compressed image limit: 64 MiB')
        with Image.open(args.input) as image:
            if image.width*image.height>20_000_000:raise ValueError('Image limit: 20 MP')
            yield 0,np.asarray(ImageOps.exif_transpose(image).convert('RGB')).copy()
    else:
        cap=cv2.VideoCapture(str(args.input))
        try:
            fps=cap.get(cv2.CAP_PROP_FPS);width=cap.get(cv2.CAP_PROP_FRAME_WIDTH);height=cap.get(cv2.CAP_PROP_FRAME_HEIGHT)
            if not math.isfinite(fps) or fps<=0 or width<=0 or height<=0 or width*height>20_000_000:
                raise ValueError('Unsupported video geometry or frame rate')
            last=-1;index=0;count=0
            while count<args.max_frames:
                success,bgr=cap.read()
                if not success:break
                ms=round(index*1000/fps);index+=1
                if ms-last<100 and last>=0:continue
                if ms>60_000:break
                if bgr.shape[0]*bgr.shape[1]>20_000_000:raise ValueError('Frame limit: 20 MP')
                last=ms;count+=1;yield ms,cv2.cvtColor(bgr,cv2.COLOR_BGR2RGB)
        finally:cap.release()

def angle(a,b,c):
    u=np.array([a.x-b.x,a.y-b.y,a.z-b.z]);v=np.array([c.x-b.x,c.y-b.y,c.z-b.z])
    norm=np.linalg.norm(u)*np.linalg.norm(v)
    if norm<1e-9:return None
    return math.degrees(math.acos(float(np.clip(np.dot(u,v)/norm,-1,1))))

pose_options=mp.tasks.vision.PoseLandmarkerOptions(
    base_options=mp.tasks.BaseOptions(model_asset_path=str(args.models/'pose_landmarker_lite.task'),delegate=mp.tasks.BaseOptions.Delegate.CPU),
    running_mode=mp.tasks.vision.RunningMode.VIDEO,num_poses=2)
face_options=mp.tasks.vision.FaceLandmarkerOptions(
    base_options=mp.tasks.BaseOptions(model_asset_path=str(args.models/'face_landmarker.task'),delegate=mp.tasks.BaseOptions.Delegate.CPU),
    running_mode=mp.tasks.vision.RunningMode.VIDEO,num_faces=2,output_face_blendshapes=True,output_facial_transformation_matrixes=True)
events=[{'type':'confirm','atMs':0}];timings=[];counts=[];feature_counts={};previous_ms=-1
with mp.tasks.vision.PoseLandmarker.create_from_options(pose_options) as pose_model,mp.tasks.vision.FaceLandmarker.create_from_options(face_options) as face_model:
    for index,(ms,rgb) in enumerate(frames()):
        if ms<=previous_ms:raise ValueError('Video timestamps must increase')
        previous_ms=ms;begin=time.perf_counter_ns()
        image=mp.Image(image_format=mp.ImageFormat.SRGB,data=np.ascontiguousarray(rgb))
        pose=pose_model.detect_for_video(image,ms);face=face_model.detect_for_video(image,ms)
        count=max(len(pose.pose_landmarks),len(face.face_landmarks));signals={};counts.append(count)
        def put(name,value,confidence):
            if value is not None and math.isfinite(value):
                signals[name]={'value':round(float(value),5),'confidence':round(max(0.,min(1.,float(confidence))),5),'visible':True}
                feature_counts[name]=feature_counts.get(name,0)+1
        # Visibility is a model output proxy, not a calibrated photography confidence.
        person_confidence=0.
        if count==1 and len(pose.pose_landmarks)==1:
            p=pose.pose_landmarks[0];w=pose.pose_world_landmarks[0]
            reliability=lambda ids:min(float(p[j].visibility) for j in ids)
            person_confidence=reliability([11,12])
            dx=abs(w[11].x-w[12].x);dz=abs(w[11].z-w[12].z)
            put('SHOULDER_TURN_DEG',math.degrees(math.atan2(dz,max(dx,1e-9))),reliability([11,12]))
            put('LEFT_ELBOW_DEG',angle(w[11],w[13],w[15]),reliability([11,13,15]))
        if count==1 and len(face.face_landmarks)==1:
            # Coarse face visibility proxy only; full-body small-face quality remains unvalidated.
            lm=face.face_landmarks[0];short=min((max(p.x for p in lm)-min(p.x for p in lm))*rgb.shape[1],(max(p.y for p in lm)-min(p.y for p in lm))*rgb.shape[0])
            confidence=min(1.,short/96.)
            blend={s.category_name:s.score for s in face.face_blendshapes[0]}
            put('SMILE',(blend.get('mouthSmileLeft',0)+blend.get('mouthSmileRight',0))/2,confidence)
            put('EYES_OPEN',1-max(blend.get('eyeBlinkLeft',1),blend.get('eyeBlinkRight',1)),confidence)
            matrix=np.asarray(face.facial_transformation_matrixes[0])
            yaw=math.degrees(math.atan2(float(matrix[0,2]),float(matrix[2,2])))
            put('HEAD_YAW_DEG',max(-90.,min(90.,yaw)),confidence)
        # Intentionally omit face-reliability/blur/motion/target checks; these have not been calibrated.
        observation={'context':{'cameraSessionId':'coaching-demo','referenceRevision':1,'transformRevision':1,'coachRevision':1},
            'frameId':'offline-'+str(index),'sourceNs':ms*1_000_000,'people':count,'peopleConfidence':person_confidence,
            'subjectTrackId':'offline-single-candidate' if count==1 else None,'signals':signals,
            'modelVersion':'mediapipe-0.10.21-offline-uncalibrated','clockMappingValid':True,'automaticProfileValidated':False}
        events.append({'type':'frame','atMs':ms,'observation':observation});timings.append(time.perf_counter_ns()-begin)
if not timings:raise ValueError('No frames decoded')
replay=args.output/'observations.jsonl';replay.write_text('\n'.join(json.dumps(e) for e in events)+'\n')
def digest(path):
    h=hashlib.sha256()
    with path.open('rb') as stream:
        for block in iter(lambda:stream.read(1024*1024),b''):h.update(block)
    return h.hexdigest()
report={'source':'LOCAL_CPU_MODELS','inputSha256':digest(args.input),'frames':len(timings),'detectedCounts':counts,
    'measuredFeatures':feature_counts,'replay':str(replay.resolve()),'desktopInferenceP95Ms':sorted(timings)[int((len(timings)-1)*.95)]/1e6,
    'timestampBasis':'OFFLINE_REPLAY_TIMELINE_NOT_SENSOR','confidenceBasis':'UNCALIBRATED_VISIBILITY_AND_FACE_SIZE_PROXIES',
    'automaticProfileValidated':False,'humanPhotoQualityValidated':False,'androidPerformanceMeasured':False,'imagesUploaded':False}
(args.output/'analysis.json').write_text(json.dumps(report,indent=2)+'\n');print(json.dumps(report,indent=2))
