# 손말 디바이스 파트 (지예)

기준: 손말 API 명세서 **v1.1** 6장·7.1 (`docs/손말_API_명세서_v1.1.pdf`). 단어 모델은 명세서대로 가고, 팀 직접 녹화(.kp.json)로 학습한다.
표정(expr/mood)은 선택 필드로 추가 제안 중 → `contracts/expr-mood.md`.

```
contracts/
  face40.json                    얼굴 40점 인덱스 (확정 2026-12-18, 이후 변경 금지)
  expr-mood.md                   표정 expr / 문장 유형 mood 명세 초안 (유현 합의 중)
  mood-rules.json                mood 판단 임계값 (잠정값, 녹화 후 값만 수정)
packages/device-web/             프론트가 import (src/index.ts)
  src/detector.ts                Hand·Pose·Face Landmarker 묶음 (VIDEO 모드)
  src/kp.worker.ts               MediaPipe를 Worker에서 실행
  src/webcam.ts                  createWebcamSource (expr 포함)
  src/expr.ts                    표정 값 expr 계산 (사람별 기준선)
  src/replay.ts                  createReplaySource (시연 예비)
  src/mic.ts, pcm16-worklet.js   createMicCapture (16kHz Int16, 3,200B)
  src/recorder.ts                .kp.json 만들기, word 구간 자동 제안, mood 기록
  dev/                           점검·녹화 페이지 (https://localhost:5174)
  scripts/fetch-mediapipe.sh     wasm + .task → public/mediapipe/ (CDN 안 씀)
ml/sign-word/                    Python
  sonmal_kp/preprocess.py        단어 모델 전처리 (명세서 6.4) — Java와 같아야 함
  sonmal_kp/segmenter.py         단어·문장 구간 나누기 (명세서 7.1) — Java와 같아야 함 (학습 구간도 이걸로 자름)
  sonmal_kp/model.py, data.py    GRU 모델, 데이터·증강
  sonmal_kp/expr.py, mood.py     expr / mood 기준 구현 — 디바이스·Java와 같아야 함
  train.py                       학습 → ONNX
  fixture.py                     단어 모델 대조 파일 → parity/
  segmenter_parity.py            분할기 대조 파일 → parity/segmenter_expected.json
  mood_eval.py                   mood 정답 녹화로 규칙 정확도 + 대조 파일 → parity/mood_fixture.json
  expr_parity.py                 녹화에 든 디바이스 expr = Python expr 확인
  export_random.py               랜덤 가중치 모델 (통합 테스트용)
  gen_synthetic*.py              가짜 녹화 (파이프라인 점검용, 학습에 쓰지 않음)
models/sign-word/v0/             랜덤 가중치 ONNX (유현 통합용)
parity/                          유현 Java 대조용 기준값 (지금은 가짜 데이터, parity/README.md)
data/splits.json                 참여자 기준 train/test
docs/device-status.md            팀 공유용 진행 상황
```

## 실행

```sh
cd packages/device-web
npm install && npm run assets   # 처음 한 번
npm run dev                     # https://localhost:5174 (자체 서명 인증서 경고 → 진행)

cd ml/sign-word
python -m venv .venv && .venv/bin/pip install -r requirements.txt
# 학습
.venv/bin/python train.py --data ../../data/recordings --splits ../../data/splits.json \
    --vocab <vocab.csv> --out ../../models/sign-word/v1
# 유현 대조 파일
.venv/bin/python fixture.py --rec ../../data/recordings/<파일>.kp.json --model ../../models/sign-word/v1 --out ../../parity
.venv/bin/python mood_eval.py --data ../../data/recordings --out ../../parity/mood_fixture.json
.venv/bin/python expr_parity.py ../../data/recordings/*.kp.json
```

`train.py` 결과: model.onnx, labels.json, meta.json(valTop1/3 = test 참여자 결과), tau_report.json(tauLow·tauMin 참고값 → 유진).
labels.json은 vocab.csv의 modelIndex에서 만든다 (번호는 0부터 빈칸 없이).

## 녹화

- 단어: kind `word`, glosses 한 개. 손 내림 → 수어 → 손 내림. segments 자동 제안 확인 후 저장.
- 문장 유형(mood): kind `sentence`, mood 선택, 그 표정으로 수어. 같은 문장을 평서·의문·부정·부정의문으로 각각. segments는 비워도 됨(손이 보인 구간 사용).
- 저장 파일은 `data/recordings/`로. signer는 P01 같은 코드만, 동의 체크 안 한 파일은 학습·평가에서 빠짐. 영상은 저장하지 않음.
- 웹캠은 **1280×720** 요청 (명세서 v1.1). dev 페이지 통계 줄에 실제 크기가 나오고, 다르면 ⚠ 표시. 모든 프레임에 frameW/frameH가 들어감.

## 단어 모델 전처리 (명세서 v1.1 6.4 + 명세서에 없는 세부)

1. 구간 안 프레임 (`startMs ≤ t ≤ endMs`, 양 끝 포함), captureTs 순.
2. x, y: `x·frameW`, `y·frameH` 픽셀 → 어깨 중점(pose 11·12 픽셀 평균)을 빼고 어깨 픽셀 거리로 나눔. 거리 < 1e-6이면 나누지 않음.
3. z: 손·얼굴은 MediaPipe 값 그대로(나누지 않음), pose z는 0.
4. 손·얼굴이 없는 프레임은 그 칸 0, 플래그 왼손·오른손 1/0. pose는 항상 계산.
5. 323 = lh 63 | rh 63 | pose 75 | face 120 | 왼손 | 오른손.
6. 48점: **구간 안 첫 프레임~마지막 프레임 captureTs** 사이를 같은 간격 `p_k = dur·k/47`, 각 점에서 앞뒤 프레임을 시간 비율로 선형 보간. 323칸 전체(플래그·0 칸 포함)를 보간. 프레임 1개면 복사, 0개면 0.

## 분할기 세부 (명세서 7.1 + 지예 해석, `sonmal_kp/segmenter.py`)

- 이동량: 직전·이번 프레임에 모두 있는 손의 손목(0번) (x, y) 거리, **정규화 좌표(0~1)** 그대로. 두 손이면 평균. 공통 손이 없으면 이동량 없음.
- 단어 시작: 단어 밖에서 손이 보이고(골반 아래 아님) 이동량 ≥ 0.004인 첫 프레임.
- 단어 끝: 이동량 < 0.004(또는 없음) 상태가 시작된 프레임부터 300ms 이상 → 정지 직전 프레임이 끝.
- 문장 끝: 손 없음 또는 보이는 손목이 모두 골반(pose 23·24 y 중 큰 값)보다 아래인 상태가 1.0초 → 진행 중 단어는 그 상태 직전 프레임에서 끝. 단어 8개면 문장 끝.
- 단어 끝(손 내림, 2026-12-19 추가): 단어 안에서 손 없음 또는 손목이 모두 골반 아래인 상태가 300ms → 그 상태 직전 프레임이 끝. 단어 사이에 손을 잠깐 내리면 단어가 나뉨 (Java `Segmenter`와 같음).
- 손이 300ms 안 되게 사라지는 추적 끊김은 단어가 이어짐. 8프레임 미만 구간은 버림.
- 학습 라벨: 분할기 구간과 겹친 길이 / 분할기 구간 길이 ≥ 50%인 사람 구간 중 가장 많이 겹친 것의 gloss. 없으면 학습 제외.

## 구현 메모

- **Worker**: tasks-vision 0.10.21은 Worker에서 wasm 로더를 `importScripts`로 부르는데 module worker에선 안 됨 →
  로더를 fetch + 간접 eval로 먼저 올리고 importScripts를 no-op으로 바꿈 (`kp.worker.ts`). 그래도 실패하면 메인 스레드로 자동 전환(`thread: 'auto'`).
- **유휴 fps**: 손 감지는 매 프레임(최대 30fps), 손이 없으면 Pose·Face와 onFrame만 2fps.
- **지연**: detect 평균이 30ms를 넘으면 Face를 2프레임에 1번, 사이 프레임은 직전 값.
- **pose 필수**: 사람이 안 잡혀도 pose는 직전 값, 그것도 없으면 0 75개를 보냄.
- **손 좌우 (확정 2026-12-18)**: `swapHandedness` 기본 **false**. 웹캠 원본(반전 안 함)에서 MediaPipe 라벨이 그대로 맞음을 dev 페이지로 확인 (오른손 → rh, 파란 R).
- **성능 (확정 2026-12-18, Mac + GPU, 1280×720)**: 손 들었을 때 emit 약 28fps, frame→onFrame 40ms 초반.
  - Worker에는 640×360으로 줄인 프레임을 보냄 (좌표는 0~1이라 그대로, frameW/H는 원본 1280×720).
  - Worker 처리 중에 다음 프레임을 미리 보냄 (최대 2개). 처리량이 detect 시간에 맞춰지는 대신 지연이 몇 ms 늘어남.
  - 느릴 때(detect EMA > 30ms) 손은 매 프레임, pose와 face는 번갈아 실행하고 쉬는 쪽은 직전 값 사용. 명세서는 face 건너뛰기만 언급해서 실시간 쪽에 공유 필요.
  - dev 페이지 통계: 실행 스레드/GPU·CPU, 모델별 ms(hand/pose/face).
- **expr**: 손을 내린 프레임 최근 10개 중앙값이 기준선. 4개 미만(손 내린 지 약 2초 전)이면 expr 없음. `createWebcamSource(video, { expr: false })`로 끌 수 있음.
- **frameId**: 소스 start마다 0부터. 명세서는 "연결마다"이므로 WS 재연결 때 맞춰야 함 → 소윤과 확인.
- **meta.json**: 명세서 v1.1 형식 그대로 (`labelsSha256` = labels.json 바이트의 SHA-256 hex).

## 협의 상태

| 상대 | 항목 | 상태 |
|---|---|---|
| 유현 | 전처리 세부: 48점 시간 범위(구간 안 첫~마지막 프레임), 보간에 플래그·0 칸 포함, 어깨 거리 0 처리 | 확인 요청 |
| 유현 | 분할기 세부 (위 "분할기 세부" 전부, 특히 이동량 좌표계·단어 시작 조건·끝 시각) | 확인 요청 |
| 유현 | 라벨 붙이기 50% 기준이 분할기 구간 길이 대비인지 | 확인 요청 |
| 유현 | 모델 폴더 경로 지정 방식 | 확인 요청 |
| 유현 | 프레임 0개 구간은 추론 건너뜀 | 확인 요청 |
| 유현 | expr/mood 형식 (`contracts/expr-mood.md` 6장) + kp.frame 스키마에 expr 추가 | 확인 요청 |
| 소윤 | frameId 재연결 시 처리, mood 화면 표시 | 확인 요청 |
| 전원 | face40 확정, 손 좌우 확정 (웹캠 점검 후) | **확정** 2026-12-18: face40 그대로, swapHandedness false |
