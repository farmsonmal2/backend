"""Python–Java 전처리·추론 대조용 기준값 (parity). 유현에게 넘기는 형식.

  python fixture.py --rec ../../data/recordings/x.kp.json --model ../../models/sign-word/v1 --out ../../parity [--seg 0]
  → parity/sample.kp.json        대조용 녹화 파일 (원본 복사)
    parity/expected_input.json   전처리 결과 [48][323]  (segments[--seg] 구간)
    parity/expected_logits.json  모델 출력 [V] (softmax 전)
    parity/expected_top3.json    참고용 top3 (전체 라벨 softmax)

Java 쪽 확인: expected_input과 최대 오차 < 1e-4, logits top3 순서 동일.
"""
import argparse
import json
import shutil
from pathlib import Path

import numpy as np
import onnxruntime as ort

from sonmal_kp.preprocess import load_recording, segment_frames, segment_tensor

ap = argparse.ArgumentParser()
ap.add_argument("--rec", required=True)
ap.add_argument("--model", required=True)
ap.add_argument("--out", required=True)
ap.add_argument("--seg", type=int, default=0, help="대조에 쓸 segments 번호")
a = ap.parse_args()

mdir = Path(a.model)
labels = json.loads((mdir / "labels.json").read_text(encoding="utf-8"))
sess = ort.InferenceSession(str(mdir / "model.onnx"), providers=["CPUExecutionProvider"])
rec = load_recording(a.rec)
s = rec["segments"][a.seg]

x = segment_tensor(segment_frames(rec, s["startMs"], s["endMs"]))
logits = sess.run(None, {"kp": x[None]})[0][0]
p = np.exp(logits - logits.max())
p /= p.sum()
top = np.argsort(-p)[:3]

out = Path(a.out)
out.mkdir(parents=True, exist_ok=True)
shutil.copyfile(a.rec, out / "sample.kp.json")
(out / "expected_input.json").write_text(json.dumps([[float(v) for v in row] for row in x]), encoding="utf-8")
(out / "expected_logits.json").write_text(json.dumps([float(v) for v in logits]), encoding="utf-8")
(out / "expected_top3.json").write_text(json.dumps({
    "model": mdir.name, "segmentIndex": a.seg, "segment": s,
    "top3": [{"index": int(i), "gloss": labels[i], "score": round(float(p[i]), 4)} for i in top],
}, ensure_ascii=False, indent=1), encoding="utf-8")
print("seg", a.seg, s, "→", [labels[i] for i in top])
