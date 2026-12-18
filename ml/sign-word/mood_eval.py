"""mood 정답 녹화 → 규칙 정확도 확인 + 유현용 대조 파일(mood_fixture.json).

  python mood_eval.py --data ../../data/recordings --out ../../parity/mood_fixture.json [--rules ../../contracts/mood-rules.json]

- 녹화 파일 중 "mood" 필드가 있는 것만 쓴다 (consent:false 제외).
- 프레임의 expr는 디바이스가 계산해 녹화에 들어간 값을 그대로 쓴다 (서버가 받는 값과 같음).
  expr가 없는 옛 녹화는 face40 원좌표로 다시 계산한다.
- 출력 fixture의 각 항목은 서버 입력을 그대로 담는다: [[captureTs 상대 ms, expr|null], ...]
  → Java는 judge(input, start, end) 결과가 expect와 같은지만 보면 된다.
- 콘솔: 정답 대비 혼동표, mood별 판단 값 분포 (임계값 조정용).
"""
import argparse
import json
from collections import Counter, defaultdict
from pathlib import Path
from statistics import median

from sonmal_kp.expr import compute_expr
from sonmal_kp.mood import DEFAULT_RULES, judge, load_rules, sentence_span
from sonmal_kp.preprocess import load_recording

ap = argparse.ArgumentParser()
ap.add_argument("--data", required=True)
ap.add_argument("--out", required=True)
ap.add_argument("--rules", default=str(DEFAULT_RULES))
a = ap.parse_args()
rules = load_rules(a.rules)

items, confusion, dist = [], Counter(), defaultdict(lambda: defaultdict(list))
for p in sorted(Path(a.data).glob("*.kp.json")):
    rec = load_recording(p)
    if not rec.get("mood") or not rec.get("consent"):
        continue
    span = sentence_span(rec)
    if not span:
        print("구간 없음, 건너뜀:", p.name)
        continue
    fr = rec["frames"]
    t0 = fr[0]["captureTs"]
    recomputed = None if any("expr" in f for f in fr) else compute_expr(rec)
    pts = []
    for i, f in enumerate(fr):
        t = f["captureTs"] - t0
        if span[0] <= t <= span[1]:
            pts.append((t, f.get("expr") if recomputed is None else recomputed[i]))
    res = judge(pts, span[0], span[1], rules)
    confusion[(rec["mood"], res["mood"])] += 1
    for k, v in res["detail"].items():
        dist[rec["mood"]][k].append(v)
    items.append({"file": p.name, "label": rec["mood"], "span": list(span),
                  "input": [[t, e] for t, e in pts],
                  "expect": {"mood": res["mood"], "moodConf": res["moodConf"]}, "detail": res["detail"]})

out = Path(a.out)
out.parent.mkdir(parents=True, exist_ok=True)
out.write_text(json.dumps({"rulesVersion": rules["version"], "items": items}, ensure_ascii=False), encoding="utf-8")

moods = ["statement", "question", "negation", "negQuestion"]
n = sum(confusion.values())
ok = sum(c for (l, pr), c in confusion.items() if l == pr)
print(f"\n{len(items)}개, 정답 일치 {ok}/{n}" + (f" = {ok / n:.0%}" if n else ""))
print("정답\\판단".ljust(14) + "".join(m[:9].rjust(11) for m in moods))
for l in moods:
    if any(confusion[(l, pr)] for pr in moods):
        print(l.ljust(14) + "".join(str(confusion[(l, pr)]).rjust(11) for pr in moods))
print("\nmood별 판단 값 (중앙값 / 최소~최대) — 임계값:",
      f"minRunMs={rules['question']['minRunMs']}, minSwing={rules['negation']['minSwing']}")
for l in moods:
    if l in dist:
        print(" ", l.ljust(12), ", ".join(f"{k} {median(v):.3g} ({min(v):.3g}~{max(v):.3g})" for k, v in dist[l].items()))
print("\nwrote", out)
