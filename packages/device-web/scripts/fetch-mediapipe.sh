#!/bin/sh
# MediaPipe wasm + 모델(.task)을 public/mediapipe/ 에 받아 둔다. 앱은 CDN을 쓰지 않는다 (명세서 6.2).
set -e
cd "$(dirname "$0")/.."
OUT=public/mediapipe
mkdir -p "$OUT/wasm"
cp node_modules/@mediapipe/tasks-vision/wasm/* "$OUT/wasm/"
B=https://storage.googleapis.com/mediapipe-models
curl -fL -o "$OUT/hand_landmarker.task" "$B/hand_landmarker/hand_landmarker/float16/1/hand_landmarker.task"
curl -fL -o "$OUT/pose_landmarker_lite.task" "$B/pose_landmarker/pose_landmarker_lite/float16/1/pose_landmarker_lite.task"
curl -fL -o "$OUT/pose_landmarker_full.task" "$B/pose_landmarker/pose_landmarker_full/float16/1/pose_landmarker_full.task"
curl -fL -o "$OUT/face_landmarker.task" "$B/face_landmarker/face_landmarker/float16/1/face_landmarker.task"
ls -la "$OUT"
