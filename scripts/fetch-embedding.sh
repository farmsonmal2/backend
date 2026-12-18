#!/bin/sh
# 문서 검색(docs.search)용 임베딩 모델 bge-m3 (int8 ONNX, MIT) 를 models/embedding/bge-m3/ 에 받는다.
# 레포에는 넣지 않는다 (570MB, GitHub 100MB 제한). 처음 한 번만 실행: sh scripts/fetch-embedding.sh
set -eu
REV=4de13258303883538bd53b696b452bf8099f0858
BASE="https://huggingface.co/Xenova/bge-m3/resolve/$REV"
DIR="$(cd "$(dirname "$0")/.." && pwd)/models/embedding/bge-m3"
mkdir -p "$DIR"

fetch() { # 받을경로 저장이름 sha256
  if [ -f "$DIR/$2" ] && [ "$(shasum -a 256 "$DIR/$2" | cut -d' ' -f1)" = "$3" ]; then echo "있음: $2"; return; fi
  curl -fL --retry 3 -o "$DIR/$2.part" "$BASE/$1"
  [ "$(shasum -a 256 "$DIR/$2.part" | cut -d' ' -f1)" = "$3" ] || { echo "해시가 달라요: $2" >&2; rm -f "$DIR/$2.part"; exit 1; }
  mv "$DIR/$2.part" "$DIR/$2"
  echo "받음: $2"
}

fetch onnx/model_int8.onnx model.onnx a206e10e995aa2a833924bcd725ba5dd6c3425cd34bac3cf2b5677cd2a1c51d6
fetch tokenizer.json tokenizer.json 6710678b12670bc442b99edc952c4d996ae309a7020c1fa0096dd245c2faf790
