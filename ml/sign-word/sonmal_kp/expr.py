"""표정 값 expr — 기준 구현. 정의: contracts/expr-mood.md 1장.

디바이스(packages/device-web/src/expr.ts)와 같은 값을 내야 한다 (expr_parity.py로 대조).
"""
from __future__ import annotations

import math

KEYS = ("browUp", "browDown", "eyeWide", "headYaw", "headPitch")
BASELINE_WINDOW = 10
BASELINE_MIN = 4


def r3(v: float) -> float:
    """소수 3자리, .5는 올림 (JS Math.round와 같음), -0 → 0"""
    return math.floor(v * 1000 + 0.5) / 1000 + 0.0


def expr_raw(face: list[float], W: float, H: float) -> dict | None:
    """픽셀 좌표(x·W, y·H)로 계산."""
    X = lambda i: face[i * 3] * W  # noqa: E731
    Y = lambda i: face[i * 3 + 1] * H  # noqa: E731

    def mean(idx, f):
        return sum(f(i) for i in idx) / len(idx)

    def dist(a, b):
        return math.hypot(X(a) - X(b), Y(a) - Y(b))

    eL, eR, bL, bR = range(10, 16), range(16, 22), range(0, 5), range(5, 10)
    eLx, eLy, eRx, eRy = mean(eL, X), mean(eL, Y), mean(eR, X), mean(eR, Y)
    iod = math.hypot(eLx - eRx, eLy - eRy)
    if iod < 1e-6:
        return None
    midX, midY = (eLx + eRx) / 2, (eLy + eRy) / 2
    wL, wR = dist(10, 13), dist(16, 19)
    if wL < 1e-6 or wR < 1e-6:
        return None
    return {
        "browUp": ((eLy - mean(bL, Y)) + (eRy - mean(bR, Y))) / 2 / iod,
        "browDown": -dist(4, 9) / iod,
        "eyeWide": (dist(11, 15) / wL + dist(12, 14) / wL + dist(17, 21) / wR + dist(18, 20) / wR) / 4,
        "headYaw": (X(38) - midX) / iod,
        "headPitch": (Y(38) - midY) / iod,
    }


def _median(a: list[float]) -> float:
    s = sorted(a)
    m = len(s) // 2
    return s[m] if len(s) % 2 else (s[m - 1] + s[m]) / 2


class ExprTracker:
    """프레임 순서대로 update(). 손 안 보이는 프레임으로 기준선 갱신을 먼저 하고, 그다음 값 계산."""

    def __init__(self):
        self.win: list[dict] = []

    def update(self, frame: dict) -> dict | None:
        face = frame.get("face")
        if not face:
            return None
        raw = expr_raw(face, frame["frameW"], frame["frameH"])
        if raw is None:
            return None
        if not frame.get("handsVisible"):
            self.win.append(raw)
            if len(self.win) > BASELINE_WINDOW:
                self.win.pop(0)
        if len(self.win) < BASELINE_MIN:
            return None
        return {k: r3(raw[k] - _median([w[k] for w in self.win])) for k in KEYS}


def compute_expr(rec: dict) -> list[dict | None]:
    """녹화 파일의 face40 원좌표로 프레임별 expr를 다시 계산."""
    t = ExprTracker()
    return [t.update(f) for f in rec["frames"]]
