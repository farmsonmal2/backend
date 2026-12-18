"""녹화 직후 점검: 분할기(7.1)가 녹화를 몇 개 단어로 자르는지, 라벨이 붙는지 파일마다 보여 준다.
다시 찍어야 할 파일을 바로 찾기 위한 것.

  python check_recordings.py ../../data/recordings            # 폴더 전체
  python check_recordings.py ../../data/recordings/S2__P01__003.kp.json
  python check_recordings.py ../../data/recordings --vocab sample/vocab.demo.csv   # 어휘 밖 gloss도 확인
"""
import argparse
import sys
from collections import Counter
from pathlib import Path

from sonmal_kp.data import labeled_segments
from sonmal_kp.preprocess import load_recording
from sonmal_kp.vocab import labels_from_vocab


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("paths", nargs="+")
    ap.add_argument("--vocab")
    a = ap.parse_args()

    files: list[Path] = []
    for p in map(Path, a.paths):
        files += sorted(p.glob("*.kp.json")) if p.is_dir() else [p]
    known = set(labels_from_vocab(a.vocab)) if a.vocab else None

    bad = 0
    per_gloss: Counter[str] = Counter()
    for p in files:
        rec = load_recording(p)
        segs, why = labeled_segments(rec)
        problems = []
        if not rec.get("consent"):
            problems.append("동의 체크 안 됨")
        if (rec["frames"] and (rec["frames"][0].get("frameW"), rec["frames"][0].get("frameH")) != (1280, 720)):
            f0 = rec["frames"][0]
            problems.append(f"해상도 {f0.get('frameW')}x{f0.get('frameH')} (1280x720 아님)")
        if why:
            problems.append(why)
        unlabeled = [s for s in segs if s["gloss"] is None]
        if not why and unlabeled:
            problems.append(f"라벨 없는 구간 {len(unlabeled)}개 (사람 구간과 50% 미만 겹침)")
        if known is not None:
            out = sorted({g for g in rec.get("glosses", []) if g not in known})
            if out:
                problems.append(f"어휘 밖 gloss {out}")
        mood = f" mood={rec['mood']}" if rec.get("mood") else ""
        status = "OK " if not problems else "BAD"
        bad += bool(problems)
        print(f"{status} {p.name}  [{rec.get('kind')}{mood}] {' '.join(rec.get('glosses', []))}")
        for s in segs:
            print(f"      {s['startMs']:7.0f}–{s['endMs']:7.0f}ms  {s['nFrames']:3d}f  {s['gloss'] or '?'}")
            if s["gloss"] and not problems:
                per_gloss[s["gloss"]] += 1
        for msg in problems:
            print(f"      ! {msg}")

    print(f"\n{len(files)}개 중 문제 {bad}개")
    if per_gloss:
        print("단어별 학습 구간 수:", dict(sorted(per_gloss.items(), key=lambda kv: kv[1])))
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main())
