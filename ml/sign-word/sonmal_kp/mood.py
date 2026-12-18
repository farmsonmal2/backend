"""문장 구간 → mood 판단 — 기준 구현. 규칙: contracts/expr-mood.md 2장, 값: contracts/mood-rules.json.

실시간 서버(Java)가 같은 결과를 내야 한다 (mood_eval.py가 만드는 mood_fixture.json으로 대조).
입력은 서버가 받는 것과 같다: 구간 안 프레임의 (captureTs, expr 또는 None).
"""
from __future__ import annotations

import json
from pathlib import Path

DEFAULT_RULES = Path(__file__).resolve().parents[3] / "contracts" / "mood-rules.json"


def load_rules(path: str | Path = DEFAULT_RULES) -> dict:
    return json.loads(Path(path).read_text(encoding="utf-8"))


def _conf(measured: float, threshold: float, margin: float) -> str:
    return "low" if abs(measured - threshold) <= margin * threshold else "high"


def _question(pts: list[tuple[float, dict | None]], start: float, end: float, q: dict) -> tuple[bool, float]:
    """뒤쪽 tailRatio 구간에서 의문 프레임이 연속된 최장 길이(ms). 첫~마지막 의문 프레임 captureTs 차이."""
    t_from = start + (1 - q["tailRatio"]) * (end - start)
    best, run0, prev_ok = 0.0, None, False
    for t, e in pts:
        if t < t_from:
            continue
        ok = e is not None and (
            e["browUp"] >= q["browUpStrong"]
            or (e["browUp"] >= q["browUpWeak"] and e["eyeWide"] >= q["eyeWideWithWeak"])
        )
        if ok:
            if not prev_ok:
                run0 = t
            best = max(best, t - run0)
        prev_ok = ok
    return best >= q["minRunMs"], best


def _smooth(v: list[float], k: int) -> list[float]:
    """가운데 기준 k프레임 이동평균. 양 끝은 있는 값만 평균."""
    h = k // 2
    return [sum(v[max(0, i - h): i + h + 1]) / len(v[max(0, i - h): i + h + 1]) for i in range(len(v))]


def _negation(pts: list[tuple[float, dict | None]], n: dict) -> tuple[bool, float]:
    """고개 젓기. expr 있는 프레임만 써서 headYaw를 다듬고, 폭 minSwing 이상의 방향 전환(지그재그 꼭짓점)을 센다.
    windowMs 안에 전환이 minReversals번 이상이면 부정.
    판단 값: 부정이면 그 창 안 흔들림 폭 중 가장 작은 것, 아니면 구간 전체 (최대−최소)."""
    ts = [t for t, e in pts if e is not None]
    ys = _smooth([e["headYaw"] for _, e in pts if e is not None], n["smoothFrames"])
    if len(ys) < 3:
        return False, 0.0
    swing = n["minSwing"]
    pivots: list[tuple[float, float]] = []  # 확정된 전환점 (t, y)
    ext_t, ext_y, direction = ts[0], ys[0], 0  # 후보 극값, 1=올라가는 중, -1=내려가는 중
    ref_y = ys[0]  # 직전 꼭짓점(처음엔 시작값)
    for t, y in zip(ts[1:], ys[1:]):
        if direction == 0:
            if abs(y - ref_y) >= swing:
                direction = 1 if y > ref_y else -1
                ext_t, ext_y = t, y
            continue
        if (direction == 1 and y > ext_y) or (direction == -1 and y < ext_y):
            ext_t, ext_y = t, y
        elif abs(y - ext_y) >= swing:
            pivots.append((ext_t, ext_y))
            ref_y = ext_y
            direction = -direction
            ext_t, ext_y = t, y
    k = n["minReversals"]
    for i in range(len(pivots) - k + 1):
        if pivots[i + k - 1][0] - pivots[i][0] <= n["windowMs"]:
            amps = [abs(pivots[j + 1][1] - pivots[j][1]) for j in range(i, i + k - 1)]
            if i > 0:
                amps.append(abs(pivots[i][1] - pivots[i - 1][1]))
            return True, min(amps) if amps else swing
    return False, max(ys) - min(ys)


def judge(pts: list[tuple[float, dict | None]], start: float, end: float, rules: dict) -> dict:
    """pts: 구간 [start, end] 안 프레임의 (captureTs, expr|None), 시간순.
    → {"mood", "moodConf", "detail"}"""
    m = rules["lowConfMargin"]
    covered = sum(e is not None for _, e in pts)
    coverage = covered / len(pts) if pts else 0.0
    if coverage < rules["minExprCoverage"]:
        return {"mood": "statement", "moodConf": "low", "detail": {"coverage": round(coverage, 3)}}
    q_ok, q_run = _question(pts, start, end, rules["question"])
    n_ok, n_amp = _negation(pts, rules["negation"])
    q_conf = _conf(q_run, rules["question"]["minRunMs"], m)
    n_conf = _conf(n_amp, rules["negation"]["minSwing"], m)
    mood = {(True, True): "negQuestion", (True, False): "question",
            (False, True): "negation", (False, False): "statement"}[(q_ok, n_ok)]
    conf = "low" if "low" in (q_conf, n_conf) else "high"
    return {"mood": mood, "moodConf": conf,
            "detail": {"coverage": round(coverage, 3), "questionRunMs": round(q_run, 1),
                       "negationSwing": round(n_amp, 4)}}


def sentence_span(rec: dict, margin_ms: float = 100) -> tuple[float, float] | None:
    """녹화 파일의 문장 구간 (첫 프레임 기준 ms): segments가 있으면 첫 시작~마지막 끝, 없으면 손이 보인 구간 ±margin."""
    fr = rec["frames"]
    if not fr:
        return None
    t0 = fr[0]["captureTs"]
    segs = rec.get("segments") or []
    if segs:
        return min(s["startMs"] for s in segs), max(s["endMs"] for s in segs)
    vis = [f["captureTs"] - t0 for f in fr if f.get("handsVisible")]
    if not vis:
        return None
    return max(0, vis[0] - margin_ms), min(fr[-1]["captureTs"] - t0, vis[-1] + margin_ms)
