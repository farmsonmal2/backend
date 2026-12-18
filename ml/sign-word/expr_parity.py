"""디바이스(TS)가 녹화에 넣은 expr와 Python 기준 구현(sonmal_kp/expr.py)이 같은지 확인.

  python expr_parity.py ../../data/recordings/*.kp.json

허용 오차 0.0011 (소수 3자리 반올림 한 칸).
"""
import sys

from sonmal_kp.expr import KEYS, compute_expr
from sonmal_kp.preprocess import load_recording

TOL = 0.0011
bad_files = 0
for path in sys.argv[1:]:
    rec = load_recording(path)
    dev = [f.get("expr") for f in rec["frames"]]
    if not any(dev):
        print("expr 없음 (옛 녹화):", path)
        continue
    py = compute_expr(rec)
    presence = sum((d is None) != (p is None) for d, p in zip(dev, py))
    diff = max((abs(d[k] - p[k]) for d, p in zip(dev, py) if d and p for k in KEYS), default=0.0)
    ok = presence == 0 and diff <= TOL
    bad_files += not ok
    print(("OK  " if ok else "FAIL"), path, f"max diff {diff:.4f}, 있음/없음 불일치 {presence}프레임")
sys.exit(1 if bad_files else 0)
