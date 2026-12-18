"""단어 구간 → 모델 입력 [48, 323]. 명세서 v1.1 6.4.

[실시간]의 Java 전처리와 값이 완전히 같아야 한다 (parity/expected_input.json으로 대조).
명세서에 없는 세부는 README.device.md "단어 모델 전처리"에 적어 두었다.

특징 순서: lh 63 | rh 63 | pose 75 | face 120 | 왼손 있음 | 오른손 있음
"""
from __future__ import annotations

import json
from pathlib import Path

import numpy as np

T = 48
F = 323
HAND, POSE, FACE = 63, 75, 120
SL = {"lh": slice(0, 63), "rh": slice(63, 126), "pose": slice(126, 201), "face": slice(201, 321)}
L_FLAG, R_FLAG = 321, 322


def load_recording(path: str | Path) -> dict:
    with open(path, encoding="utf-8") as f:
        rec = json.load(f)
    assert rec.get("format") == "sonmal-kp" and rec.get("version") == 1, f"not a sonmal-kp v1 file: {path}"
    return rec


def frame_vector(fr: dict) -> np.ndarray:
    """프레임 하나 → 정규화된 323 벡터.

    x, y: 픽셀(x·frameW, y·frameH)로 바꾼 뒤 어깨 중점(pose 11·12)을 빼고 어깨 픽셀 거리로 나눔.
          어깨 거리 < 1e-6이면 나누지 않음(1로 봄).
    z:    손·얼굴은 MediaPipe 값 그대로, pose는 0. 나누지 않음.
    손·얼굴이 없으면 그 칸 0, 플래그 0.
    """
    W, H = float(fr["frameW"]), float(fr["frameH"])
    v = np.zeros(F, dtype=np.float64)
    pose = np.asarray(fr["pose"], dtype=np.float64).reshape(25, 3)
    ls = np.array([pose[11, 0] * W, pose[11, 1] * H])
    rs = np.array([pose[12, 0] * W, pose[12, 1] * H])
    origin = (ls + rs) / 2.0
    scale = float(np.hypot(*(ls - rs)))
    if scale < 1e-6:
        scale = 1.0

    def norm(arr: list[float], keep_z: bool) -> np.ndarray:
        p = np.asarray(arr, dtype=np.float64).reshape(-1, 3).copy()
        p[:, 0] = (p[:, 0] * W - origin[0]) / scale
        p[:, 1] = (p[:, 1] * H - origin[1]) / scale
        if not keep_z:
            p[:, 2] = 0.0
        return p.reshape(-1)

    v[SL["pose"]] = norm(fr["pose"], keep_z=False)
    if "lh" in fr:
        v[SL["lh"]] = norm(fr["lh"], keep_z=True)
        v[L_FLAG] = 1.0
    if "rh" in fr:
        v[SL["rh"]] = norm(fr["rh"], keep_z=True)
        v[R_FLAG] = 1.0
    if "face" in fr:
        v[SL["face"]] = norm(fr["face"], keep_z=True)
    return v


def segment_frames(rec: dict, start_ms: float, end_ms: float) -> list[dict]:
    """녹화 시작(첫 프레임 captureTs) 기준 [start, end] 안의 프레임 (양 끝 포함), captureTs 순."""
    fr = sorted(rec["frames"], key=lambda f: f["captureTs"])
    t0 = fr[0]["captureTs"]
    return [f for f in fr if start_ms <= f["captureTs"] - t0 <= end_ms]


def resample(vecs: np.ndarray, ts: np.ndarray, t_out: int = T) -> np.ndarray:
    """[N, F] → [t_out, F]. 첫 프레임~마지막 프레임 captureTs 사이를 같은 시간 간격으로 t_out점,
    각 점에서 앞뒤 프레임을 시간 비율로 선형 보간 (323칸 전체, 플래그·0 칸 포함).
    N=0이면 0, N=1이면 복사."""
    n = len(vecs)
    if n == 0:
        return np.zeros((t_out, F), dtype=np.float32)
    if n == 1:
        return np.repeat(vecs, t_out, axis=0).astype(np.float32)
    src = ts.astype(np.float64) - ts[0]
    dur = src[-1]
    out = np.empty((t_out, F), dtype=np.float64)
    j = 0
    for k in range(t_out):
        p = dur * k / (t_out - 1)
        while j < n - 2 and src[j + 1] <= p:
            j += 1
        span = src[j + 1] - src[j]
        w = 0.0 if span <= 0 else min(max((p - src[j]) / span, 0.0), 1.0)
        out[k] = (1 - w) * vecs[j] + w * vecs[j + 1]
    return out.astype(np.float32)


def segment_tensor(frames: list[dict]) -> np.ndarray:
    """프레임 목록 → [48, 323] float32."""
    frames = sorted(frames, key=lambda f: f["captureTs"])
    vecs = np.stack([frame_vector(f) for f in frames]) if frames else np.zeros((0, F))
    ts = np.array([f["captureTs"] for f in frames], dtype=np.float64)
    return resample(vecs, ts)
