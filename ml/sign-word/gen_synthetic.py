"""파이프라인 점검용 가짜 녹화 파일. 실제 학습에는 쓰지 않는다.

  python gen_synthetic.py --vocab sample/vocab.csv --out /tmp/synth --signers P01 P02 P03 P04 --takes 6
"""
import argparse
import json
import math
import random
from pathlib import Path

from sonmal_kp.vocab import labels_from_vocab

ap = argparse.ArgumentParser()
ap.add_argument("--vocab", required=True)
ap.add_argument("--out", required=True)
ap.add_argument("--signers", nargs="+", default=["P01", "P02", "P03", "P04"])
ap.add_argument("--takes", type=int, default=6)
a = ap.parse_args()
labels = labels_from_vocab(a.vocab)
out = Path(a.out)
out.mkdir(parents=True, exist_ok=True)
rng = random.Random(0)


def pts(n, cx, cy, spread=0.03):
    return [round(v, 4) for _ in range(n) for v in (cx + rng.gauss(0, spread), cy + rng.gauss(0, spread), rng.gauss(0, 0.01))]


for si, signer in enumerate(a.signers):
    for gi, g in enumerate(labels):
        for take in range(1, a.takes + 1):
            t0, frames = 1_765_934_400_000, []
            n_idle, n_sign = 6, rng.randint(30, 45)
            for k in range(n_idle * 2 + n_sign):
                signing = n_idle <= k < n_idle + n_sign
                pose = pts(25, 0.5, 0.5, 0.15)
                pose[33:39] = [0.6, 0.45, 0.0, 0.4, 0.45, 0.0]  # 11, 12 어깨
                f = {"frameId": k, "captureTs": t0 + k * 33, "frameW": 1280, "frameH": 720, "handsVisible": signing, "pose": pose, "face": pts(40, 0.5, 0.3)}
                if signing:
                    ph = (k - n_idle) / n_sign * 2 * math.pi * (1 + gi * 0.5)  # 단어마다 다른 궤적
                    f["rh"] = pts(21, 0.4 + 0.1 * math.cos(ph), 0.5 + 0.1 * math.sin(ph * (gi + 1) / 2), 0.02)
                    if gi % 2:
                        f["lh"] = pts(21, 0.6 - 0.05 * math.sin(ph), 0.55, 0.02)
                frames.append(f)
            rec = {"format": "sonmal-kp", "version": 1, "kind": "word", "glosses": [g], "signer": signer,
                   "consent": True, "recordedAt": "2026-12-17T10:20:00+09:00", "fps": 30,
                   "segments": [{"gloss": g, "startMs": (n_idle - 3) * 33, "endMs": (n_idle + n_sign + 3) * 33}],
                   "frames": frames}
            (out / f"{g}__{signer}__{take:02d}.kp.json").write_text(json.dumps(rec, ensure_ascii=False), encoding="utf-8")
(out / "splits.json").write_text(json.dumps({"train": a.signers[:-1], "test": a.signers[-1:]}), encoding="utf-8")
print("wrote", out)
