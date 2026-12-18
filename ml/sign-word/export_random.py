"""랜덤 가중치 ONNX를 만든다. [실시간]이 학습 전에 Java 추론 코드를 붙여 볼 수 있게.

  python export_random.py --vocab sample/vocab.csv --out ../../models/sign-word/v0
"""
import argparse
import json
import time
from datetime import datetime, timezone, timedelta
from pathlib import Path

import numpy as np
import onnxruntime as ort
import torch

from sonmal_kp.model import SignGRU, export_onnx
from sonmal_kp.preprocess import F, T
from sonmal_kp.vocab import labels_sha256, labels_from_vocab, write_labels

KST = timezone(timedelta(hours=9))


def check_onnx(path: Path, V: int) -> None:
    sess = ort.InferenceSession(str(path), providers=["CPUExecutionProvider"])
    i, o = sess.get_inputs()[0], sess.get_outputs()[0]
    assert i.name == "kp" and list(i.shape) == [1, T, F], (i.name, i.shape)
    assert o.name == "logits" and list(o.shape) == [1, V], (o.name, o.shape)
    x = np.random.default_rng(0).normal(size=(1, T, F)).astype(np.float32)
    sess.run(None, {"kp": x})
    t0 = time.perf_counter()
    for _ in range(50):
        sess.run(None, {"kp": x})
    print(f"onnx ok: kp{list(i.shape)} -> logits{list(o.shape)}, CPU {(time.perf_counter() - t0) / 50 * 1000:.1f}ms/word")


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("--vocab", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--version", default="v0")
    a = ap.parse_args()
    labels = labels_from_vocab(a.vocab)
    out = Path(a.out)
    out.mkdir(parents=True, exist_ok=True)
    torch.manual_seed(0)
    export_onnx(SignGRU(V=len(labels)), str(out / "model.onnx"))
    write_labels(labels, out / "labels.json")
    meta = {"version": a.version, "T": T, "F": F, "face40": 1,
            "trainedAt": datetime.now(KST).isoformat(timespec="seconds"),
            "trainSigners": [], "testSigners": [], "valTop1": None, "valTop3": None,
            "labelsSha256": labels_sha256(out / "labels.json")}
    (out / "meta.json").write_text(json.dumps(meta, ensure_ascii=False, indent=1), encoding="utf-8")
    check_onnx(out / "model.onnx", len(labels))
    print("wrote", out, labels)
