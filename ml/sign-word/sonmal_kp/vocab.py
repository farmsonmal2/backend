"""vocab.csv ↔ labels.json. labels.json의 번호 = vocab.csv의 modelIndex (명세서 6.4, 8.3)."""
from __future__ import annotations

import csv
import json
from pathlib import Path


def read_vocab(path: str | Path) -> list[dict]:
    with open(path, encoding="utf-8-sig", newline="") as f:
        return list(csv.DictReader(f))


def labels_from_vocab(path: str | Path) -> list[str]:
    """modelIndex가 채워진 행만, 번호 순서대로. 0..V-1이 빠짐없이 한 번씩이어야 한다."""
    rows = [r for r in read_vocab(path) if (r.get("modelIndex") or "").strip()]
    idx = {}
    for r in rows:
        i = int(r["modelIndex"])
        if i in idx:
            raise ValueError(f"modelIndex {i} 중복: {idx[i]}, {r['gloss']}")
        idx[i] = r["gloss"]
    if sorted(idx) != list(range(len(idx))):
        raise ValueError(f"modelIndex가 0..{len(idx) - 1}로 이어지지 않음: {sorted(idx)}")
    return [idx[i] for i in range(len(idx))]


def assign_model_index(path: str | Path, glosses: list[str], out: str | Path | None = None) -> None:
    """학습할 gloss 목록 순서대로 modelIndex를 다시 매겨 vocab.csv에 쓴다. 나머지는 빈칸."""
    rows = read_vocab(path)
    known = {r["gloss"] for r in rows}
    missing = [g for g in glosses if g not in known]
    if missing:
        raise ValueError(f"vocab.csv에 없는 gloss: {missing}")
    order = {g: i for i, g in enumerate(glosses)}
    for r in rows:
        r["modelIndex"] = str(order[r["gloss"]]) if r["gloss"] in order else ""
    with open(out or path, "w", encoding="utf-8", newline="") as f:
        w = csv.DictWriter(f, fieldnames=list(rows[0].keys()))
        w.writeheader()
        w.writerows(rows)


def write_labels(labels: list[str], path: str | Path) -> None:
    Path(path).write_text(json.dumps(labels, ensure_ascii=False), encoding="utf-8")


def labels_sha256(path: str | Path) -> str:
    """meta.json의 labelsSha256 (명세서 v1.1 6.4): labels.json 파일 바이트의 SHA-256 (hex 소문자)."""
    import hashlib

    return hashlib.sha256(Path(path).read_bytes()).hexdigest()
