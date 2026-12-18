"""수어 단어 인식 모델 학습 → ONNX. 명세서 6.4.

  python train.py --data ../../data/recordings --splits ../../data/splits.json \
                  --vocab path/to/skills/welfare-center/vocab.csv --out ../../models/sign-word/v1

splits.json: {"train": ["P01","P02","P03"], "test": ["P04"]}  (참여자 기준, 섞지 않음)
  해커톤(시연자 위주 녹화): {"train": ["P01","P02"], "test": [], "holdoutTakeMod": 5}
  → train 참여자의 회차 5, 10, 15… 녹화를 test로 뗌 (같은 사람의 다른 회차로 정확도 측정)
녹화: word는 사람 segments, sentence는 segments가 없으면 분할기 구간 수 == glosses 수일 때 순서대로 라벨.
  녹화 직후 check_recordings.py로 다시 찍을 파일을 확인.
검증(early stopping)용은 train 샘플에서 15%를 떼어 씀.
"""
import argparse
import json
import random
from datetime import datetime, timedelta, timezone
from pathlib import Path

import numpy as np
import torch
from torch import nn

from export_random import check_onnx
from sonmal_kp.data import collect, sample_tensor
from sonmal_kp.model import SignGRU, export_onnx
from sonmal_kp.preprocess import F, T
from sonmal_kp.vocab import labels_sha256
from sonmal_kp.vocab import labels_from_vocab, write_labels

KST = timezone(timedelta(hours=9))


def batches(samples, aug, rng, bs):
    idx = list(range(len(samples)))
    if aug:
        rng.shuffle(idx)
    for i in range(0, len(idx), bs):
        part = [samples[j] for j in idx[i:i + bs]]
        x = np.stack([sample_tensor(s, aug, rng) for s in part])
        y = np.array([s["y"] for s in part])
        yield torch.from_numpy(x), torch.from_numpy(y)


@torch.no_grad()
def evaluate(model, samples, rng):
    """top1, top3, 그리고 각 샘플의 (정답 여부, 1순위 softmax 점수)"""
    model.eval()
    if not samples:
        return None, None, []
    t1 = t3 = 0
    scores = []
    for x, y in batches(samples, False, rng, 64):
        p = model(x).softmax(-1)
        top = p.topk(min(3, p.shape[1]), -1)
        t1 += (top.indices[:, 0] == y).sum().item()
        t3 += (top.indices == y[:, None]).any(-1).sum().item()
        scores += [(bool(c), float(s)) for c, s in zip(top.indices[:, 0] == y, top.values[:, 0])]
    return t1 / len(samples), t3 / len(samples), scores


def tau_report(scores):
    """맞은 샘플 1순위 점수 하위 5% ≈ tauLow 후보, 틀린 샘플 1순위 점수 중앙값 ≈ tauMin 후보 (참고값)."""
    ok = np.array([s for c, s in scores if c])
    bad = np.array([s for c, s in scores if not c])
    r = {"nCorrect": len(ok), "nWrong": len(bad)}
    if len(ok):
        r["correctTop1Pct"] = {p: round(float(np.percentile(ok, p)), 3) for p in (5, 25, 50)}
        r["tauLowSuggest"] = round(float(np.percentile(ok, 5)), 3)
    if len(bad):
        r["wrongTop1Pct"] = {p: round(float(np.percentile(bad, p)), 3) for p in (50, 75, 95)}
        r["tauMinSuggest"] = round(float(np.percentile(bad, 50)), 3)
    return r


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--data", required=True)
    ap.add_argument("--splits", required=True)
    ap.add_argument("--vocab", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--epochs", type=int, default=200)
    ap.add_argument("--patience", type=int, default=25)
    ap.add_argument("--bs", type=int, default=32)
    ap.add_argument("--lr", type=float, default=1e-3)
    ap.add_argument("--seed", type=int, default=0)
    a = ap.parse_args()

    rng = random.Random(a.seed)
    torch.manual_seed(a.seed)
    labels = labels_from_vocab(a.vocab)
    data = collect(a.data, labels, a.splits)
    train = data.get("train", [])
    test = data.get("test", [])
    if not train:
        raise SystemExit("학습 샘플이 없습니다")
    rng.shuffle(train)
    n_val = max(1, int(len(train) * 0.15))
    val, train = train[:n_val], train[n_val:]

    model = SignGRU(V=len(labels))
    opt = torch.optim.AdamW(model.parameters(), lr=a.lr, weight_decay=1e-2)
    sched = torch.optim.lr_scheduler.CosineAnnealingLR(opt, a.epochs)
    loss_fn = nn.CrossEntropyLoss(label_smoothing=0.1)
    best, best_state, bad = -1.0, None, 0
    for ep in range(a.epochs):
        model.train()
        tot = 0.0
        for x, y in batches(train, True, rng, a.bs):
            loss = loss_fn(model(x), y)
            opt.zero_grad()
            loss.backward()
            nn.utils.clip_grad_norm_(model.parameters(), 1.0)
            opt.step()
            tot += loss.item() * len(y)
        sched.step()
        v1, v3, _ = evaluate(model, val, rng)
        if v1 >= best:
            best, best_state, bad = v1, {k: t.clone() for k, t in model.state_dict().items()}, 0
        else:
            bad += 1
        if ep % 5 == 0 or bad == 0:
            print(f"ep {ep:3d} loss {tot / len(train):.3f} val top1 {v1:.3f} top3 {v3:.3f}")
        if bad >= a.patience:
            break
    model.load_state_dict(best_state)

    t1, t3, scores = evaluate(model, test, rng)
    print(f"test top1 {t1} top3 {t3} (n={len(test)})")
    out = Path(a.out)
    out.mkdir(parents=True, exist_ok=True)
    export_onnx(model, str(out / "model.onnx"))
    write_labels(labels, out / "labels.json")
    splits = json.loads(Path(a.splits).read_text(encoding="utf-8"))
    meta = {"version": out.name, "T": T, "F": F, "face40": 1,
            "trainedAt": datetime.now(KST).isoformat(timespec="seconds"),
            "trainSigners": splits.get("train", []), "testSigners": splits.get("test", []),
            "valTop1": None if t1 is None else round(t1, 3), "valTop3": None if t3 is None else round(t3, 3),
            "labelsSha256": labels_sha256(out / "labels.json")}
    (out / "meta.json").write_text(json.dumps(meta, ensure_ascii=False, indent=1), encoding="utf-8")
    (out / "tau_report.json").write_text(json.dumps(tau_report(scores), indent=1), encoding="utf-8")
    torch.save(model.state_dict(), out / "model.pt")
    check_onnx(out / "model.onnx", len(labels))
    print("wrote", out)


if __name__ == "__main__":
    main()
