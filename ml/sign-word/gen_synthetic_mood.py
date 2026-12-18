"""mood 파이프라인 점검용 가짜 문장 녹화 (평서/의문/부정/부정의문). 실제 판단 기준값 정하는 데는 쓰지 않는다.

  python gen_synthetic_mood.py --out /tmp/synth_mood --takes 3

얼굴: face40 배치를 흉내 낸 고정 얼굴 + 잡음. 의문 = 문장 뒤쪽에서 눈썹 올림, 부정 = 코끝 좌우 흔들기.
expr 필드는 넣지 않는다 (디바이스 계산 흉내는 따로).
"""
import argparse
import json
import math
import random
from pathlib import Path

ap = argparse.ArgumentParser()
ap.add_argument("--out", required=True)
ap.add_argument("--signers", nargs="+", default=["P01", "P02", "P03"])
ap.add_argument("--takes", type=int, default=3)
a = ap.parse_args()
out = Path(a.out)
out.mkdir(parents=True, exist_ok=True)
rng = random.Random(1)

# (x, y) face40 기본 배치. 원본 영상 기준: 농인 본인의 왼쪽 = 화면 오른쪽
BASE = (
    [(0.58, 0.270), (0.57, 0.265), (0.555, 0.263), (0.54, 0.265), (0.525, 0.270)]  # 0~4 왼눈썹 바깥→안
    + [(0.42, 0.270), (0.43, 0.265), (0.445, 0.263), (0.46, 0.265), (0.475, 0.270)]  # 5~9 오른눈썹 바깥→안
    + [(0.53, 0.300), (0.545, 0.294), (0.555, 0.294), (0.57, 0.300), (0.555, 0.306), (0.545, 0.306)]  # 10~15 왼눈
    + [(0.43, 0.300), (0.445, 0.294), (0.455, 0.294), (0.47, 0.300), (0.455, 0.306), (0.445, 0.306)]  # 16~21 오른눈
    + [(0.5 + 0.03 * math.cos(2 * math.pi * k / 12), 0.38 + 0.012 * math.sin(2 * math.pi * k / 12)) for k in range(12)]
    + [(0.48, 0.38), (0.52, 0.38), (0.5, 0.376), (0.5, 0.384)]  # 입술 안쪽 4
    + [(0.5, 0.34), (0.5, 0.43)]  # 38 코끝, 39 턱끝
)
MOODS = ["statement", "question", "negation", "negQuestion"]
SHOULDERS = [0.62, 0.55, 0.0, 0.38, 0.55, 0.0]

for signer_i, signer in enumerate(a.signers):
    brow_off = rng.uniform(-0.004, 0.004)  # 사람마다 다른 눈썹 위치 (기준선이 지워야 함)
    for mood in MOODS:
        for take in range(1, a.takes + 1):
            t0, frames, ts = 1_765_934_400_000, [], 0
            n_idle_pre, n_sign, n_idle_post = 8, rng.randint(60, 80), 4
            k = 0
            while k < n_idle_pre + n_sign + n_idle_post:
                signing = n_idle_pre <= k < n_idle_pre + n_sign
                u = (k - n_idle_pre) / n_sign if signing else 0.0
                lift = 0.02 if mood in ("question", "negQuestion") and signing and u > 0.55 else 0.0
                yaw = 0.016 * math.sin((ts - n_idle_pre * 500) / 600 * 2 * math.pi) if (
                    mood in ("negation", "negQuestion") and signing and 0.2 < u < 0.8) else 0.0
                face = []
                for i, (x, y) in enumerate(BASE):
                    if i < 10:
                        y = y + brow_off - lift
                    if i == 38:
                        x = x + yaw
                    face += [round(x + rng.gauss(0, 0.0004), 4), round(y + rng.gauss(0, 0.0004), 4), 0.0]
                pose = [0.0] * 75
                pose[33:39] = SHOULDERS
                f = {"frameId": k, "captureTs": t0 + ts, "frameW": 1280, "frameH": 720, "handsVisible": signing, "pose": pose, "face": face}
                if signing:
                    f["rh"] = [round(v, 4) for _ in range(21) for v in (0.4 + rng.gauss(0, 0.02), 0.6, 0.0)]
                frames.append(f)
                ts += 33 if signing else 500  # 손 없을 때 2fps
                k += 1
            rec = {"format": "sonmal-kp", "version": 1, "kind": "sentence", "glosses": ["장애인연금", "신청"],
                   "signer": signer, "consent": True, "recordedAt": "2026-12-18T10:00:00+09:00", "fps": 30,
                   "mood": mood, "segments": [], "frames": frames}
            (out / f"mood-{mood}__{signer}__{take:02d}.kp.json").write_text(json.dumps(rec, ensure_ascii=False), encoding="utf-8")
print("wrote", out)
