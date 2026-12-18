"""분할기(7.1) Python 결과 → Java 대조용 기대값 (명세서 v1.1 segmenter-parity: 같은 녹화 파일 5개).

  python segmenter_parity.py --out ../../parity/segmenter_expected.json ../../data/recordings/a.kp.json ...

출력: {"files": [{"file", "segments": [{"startMs", "endMs", "nFrames", "sentence"}]}]}
startMs/endMs = 첫 프레임 captureTs 기준, 구간 첫·마지막 프레임의 시각 (양 끝 포함).
녹화 파일도 같은 폴더(parity/segmenter/)에 복사해 둔다.
"""
import argparse
import json
import shutil
from pathlib import Path

from sonmal_kp.preprocess import load_recording
from sonmal_kp.segmenter import segment_recording

ap = argparse.ArgumentParser()
ap.add_argument("--out", required=True)
ap.add_argument("recs", nargs="+")
a = ap.parse_args()
out = Path(a.out)
rec_dir = out.parent / "segmenter"
rec_dir.mkdir(parents=True, exist_ok=True)
files = []
for p in a.recs:
    rec = load_recording(p)
    segs = segment_recording(rec)
    shutil.copyfile(p, rec_dir / Path(p).name)
    files.append({"file": f"segmenter/{Path(p).name}", "segments": segs})
    human = [(s["gloss"], s["startMs"], s["endMs"]) for s in rec["segments"]]
    print(Path(p).name, "분할기:", [(s["startMs"], s["endMs"]) for s in segs], "사람:", human)
out.write_text(json.dumps({"files": files}, ensure_ascii=False, indent=1), encoding="utf-8")
print("wrote", out)
