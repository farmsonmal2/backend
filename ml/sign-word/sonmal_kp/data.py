"""녹화 파일 → (프레임 목록, 정답 번호) 샘플. 증강 포함."""
from __future__ import annotations

import json
import math
import random
from pathlib import Path

import numpy as np

from .preprocess import F, L_FLAG, R_FLAG, SL, load_recording, segment_frames, segment_tensor
from .segmenter import label_segments, segment_recording


def take_of(path: Path) -> int | None:
    """파일 이름 끝의 회차 번호 (…__P01__007.kp.json → 7)."""
    tail = path.name.removesuffix(".kp.json").rsplit("__", 1)[-1]
    return int(tail) if tail.isdigit() else None


def split_of(signer: str, splits: dict, take: int | None = None) -> str | None:
    """참여자 기준. splits에 "holdoutTakeMod": N 이 있으면 train 참여자의 회차 % N == 0 녹화는 test로
    (해커톤: 시연자 한 명 위주로 찍을 때, 같은 사람의 다른 회차로 정확도를 잼)."""
    for name, signers in splits.items():
        if isinstance(signers, list) and signer in signers:
            mod = splits.get("holdoutTakeMod")
            if name == "train" and mod and take is not None and take % int(mod) == 0:
                return "test"
            return name
    return None


def labeled_segments(rec: dict) -> tuple[list[dict], str | None]:
    """분할기 구간 + 정답 gloss. 반환: (구간 목록, 라벨을 못 붙인 이유 또는 None).
    - 사람 segments가 있으면: 겹침 50% 규칙 (명세서 6.3 v1.1)
    - sentence 녹화에 segments가 없으면: 분할기 구간 수 == glosses 수일 때만 순서대로 붙임
      (문장 녹화마다 사람이 구간을 찍지 않아도 되게. 수가 다르면 그 녹화는 통째로 뺌)"""
    auto = segment_recording(rec)
    if rec.get("segments"):
        return label_segments(auto, rec["segments"]), None
    gl = rec.get("glosses") or []
    if rec.get("kind") == "sentence" and gl:
        if len(auto) == len(gl):
            return [{**s, "gloss": g} for s, g in zip(auto, gl)], None
        return [{**s, "gloss": None} for s in auto], f"count_mismatch(auto={len(auto)}, glosses={len(gl)})"
    return [{**s, "gloss": None} for s in auto], "no_segments"


def collect(data_dir: str | Path, labels: list[str], splits_path: str | Path) -> dict[str, list[dict]]:
    """{'train': [...], 'test': [...]} 각 항목: {rec, start, end, y, file}"""
    splits = json.loads(Path(splits_path).read_text(encoding="utf-8"))
    lab = {g: i for i, g in enumerate(labels)}
    out: dict[str, list[dict]] = {k: [] for k, v in splits.items() if isinstance(v, list)}
    skipped = {"consent": 0, "no_split": 0, "unknown_gloss": 0, "no_label": 0, "bad_file": 0}
    for p in sorted(Path(data_dir).glob("*.kp.json")):
        rec = load_recording(p)
        if not rec.get("consent"):
            skipped["consent"] += 1
            continue
        sp = split_of(rec["signer"], splits, take_of(p))
        if sp is None:
            skipped["no_split"] += 1
            continue
        if sp not in out:
            out[sp] = []
        # 명세서 v1.1 6.3: 학습 구간도 추론과 같은 분할기(7.1)로 자르고, 사람 라벨은 gloss에만 씀
        segs, why = labeled_segments(rec)
        if why:
            skipped["bad_file"] += 1
            print(f"  skip {p.name}: {why}")
            continue
        for s in segs:
            if s["gloss"] is None:
                skipped["no_label"] += 1
                continue
            if s["gloss"] not in lab:
                skipped["unknown_gloss"] += 1
                continue
            out[sp].append({"rec": rec, "start": s["startMs"], "end": s["endMs"], "y": lab[s["gloss"]], "file": p.name})
    print("samples:", {k: len(v) for k, v in out.items()}, "skipped:", skipped)
    return out


def sample_tensor(s: dict, aug: bool, rng: random.Random) -> np.ndarray:
    start, end = s["start"], s["end"]
    if aug:
        # 경계 흔들기: 분할기 구간도 사람·조명에 따라 조금씩 달라지므로 ±10%.
        # (48점으로 다시 늘이고 줄이므로 시간 늘이기·줄이기도 이것으로 대신함)
        d = end - start
        start += rng.uniform(-0.1, 0.1) * d
        end += rng.uniform(-0.1, 0.1) * d
    frames = segment_frames(s["rec"], start, end) or segment_frames(s["rec"], s["start"], s["end"])
    if aug and len(frames) > 12:
        frames = [f for f in frames if rng.random() > 0.1]  # 프레임 드롭
    x = segment_tensor(frames)
    if aug:
        x = coord_aug(x, rng)
    return x


def coord_aug(x: np.ndarray, rng: random.Random) -> np.ndarray:
    """정규화 공간(원점=어깨 중점)에서 회전 ±10°, 스케일 0.9~1.1, 이동, 잡음. 좌우 반전은 하지 않음."""
    x = x.copy()
    th = math.radians(rng.uniform(-10, 10))
    c, s_ = math.cos(th), math.sin(th)
    sc = rng.uniform(0.9, 1.1)
    tx, ty = rng.uniform(-0.05, 0.05), rng.uniform(-0.05, 0.05)
    present = {
        "lh": x[:, L_FLAG] > 0,
        "rh": x[:, R_FLAG] > 0,
        "pose": np.ones(len(x), bool),
        "face": np.abs(x[:, SL["face"]]).sum(1) > 0,
    }
    for blk, mask in present.items():
        if not mask.any():
            continue
        p = x[mask][:, SL[blk]].reshape(mask.sum(), -1, 3)
        px, py = p[..., 0].copy(), p[..., 1].copy()
        p[..., 0] = (c * px - s_ * py) * sc + tx
        p[..., 1] = (s_ * px + c * py) * sc + ty
        p[..., 2] *= sc
        p += np.random.default_rng(rng.randrange(1 << 30)).normal(0, 0.01, p.shape).astype(np.float32)
        x[np.where(mask)[0][:, None], np.arange(SL[blk].start, SL[blk].stop)[None, :]] = p.reshape(mask.sum(), -1)
    return x
