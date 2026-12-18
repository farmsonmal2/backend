# 디바이스 파트 진행 상황 (지예, 2026-12-18)

## 한 줄 요약
웹캠 → 키포인트 추출, 마이크 → 16kHz PCM, 녹화 도구, 학습 → ONNX 파이프라인까지 **코드는 다 됐음**.
아직 **실제 웹캠·마이크로는 안 돌려 봄** (타입 검사·빌드·가짜 데이터 학습까지만 확인).

## 된 것

| 항목 | 내용 | 확인 |
|---|---|---|
| 카메라 모듈 `createWebcamSource` | MediaPipe 손·몸·얼굴 → `KpFrame` (명세서 v1.1 6.1 형식, frameW/frameH 포함, 1280×720). 손 있을 때 30fps, 없을 때 2fps. 느리면 얼굴을 2프레임에 1번 | 빌드만 |
| 마이크 모듈 `createMicCapture` | 16kHz PCM16, 100ms(3,200바이트)씩 | 빌드만 |
| 녹화 도구 (개발 페이지) | 단어/문장 녹화 → `.kp.json` 저장, 구간 자동 제안, 재생 | 빌드만 |
| 시연 예비 `createReplaySource` | 녹화 파일을 웹캠처럼 재생 | 빌드만 |
| 학습 파이프라인 (`ml/sign-word`) | v1.1 전처리(픽셀 정규화·z 규칙·시각 기준 보간) → 7.1 분할기로 학습 구간 자르기 → GRU 학습 → ONNX(meta에 labelsSha256), 정확도·tau 계산 | 가짜 데이터로 끝까지 실행 |
| 임시 모델 v0 | `models/sign-word/v0/` 랜덤 가중치 ONNX. 입력 `kp [1,48,323]`, 출력 `logits [1,4]`, 0.6ms | ONNX 실행 확인 |
| Java 대조용 parity | `parity/`: 전처리 [48][323] + logits, 분할기 구간(segmenter-parity), mood 판단 | 가짜 데이터·v0로 생성 |
| 표정 expr (디바이스) | 프레임마다 표정 값 5개, 사람별 기준선 대비 변화량 (`kp.frame.expr` 선택 필드) | TS = Python 일치 확인 (가짜 데이터) |
| mood 판단 기준 구현 | Python `mood.py` + 임계값 `mood-rules.json` + Java 대조 파일 `parity/mood_fixture.json` | 가짜 데이터로 4종 판단 확인 |
| 녹화 도구 mood | 문장 유형(평서/의문/부정/부정의문) 정답 라벨, expr 실시간 표시 | 빌드만 |

- 영상은 저장·전송하지 않고 **좌표만** 보냄.
- MediaPipe 파일은 로컬에 있음 (CDN 안 씀, 인터넷 없어도 동작).

## 개발 스택 (디바이스 파트)

### 브라우저 모듈 `packages/device-web` (`@sonmal/device-web`)
| 구분 | 사용 | 버전 | 용도 |
|---|---|---|---|
| 언어 | TypeScript | 5.9 | 모듈 전체 |
| 키포인트 추출 | MediaPipe Tasks Vision (`@mediapipe/tasks-vision`) | 0.10.21 (고정) | Hand / Pose / Face Landmarker, VIDEO 모드, GPU 우선 → CPU 대체 |
| MediaPipe 모델 | hand_landmarker, pose_landmarker_lite·full, face_landmarker (`.task`, float16) | — | `public/mediapipe/`에 로컬 보관, CDN 안 씀 |
| 병렬 처리 | Web Worker (module) | — | 추출을 메인 스레드 밖에서. 실패 시 메인 스레드로 자동 전환 |
| 카메라 | getUserMedia + requestVideoFrameCallback | — | 1280×720, 30fps (명세서 v1.1) |
| 마이크 | Web Audio AudioWorklet | — | 16kHz PCM16, 100ms 단위 |
| 개발 서버·빌드 | Vite + @vitejs/plugin-basic-ssl | 6.4 / 1.2 | 개발 페이지(https://localhost:5174), 같은 와이파이에서 접속 가능 |
| 런타임 | Node.js | 24 (개발 PC 기준) | 개발 서버만. 배포물은 브라우저에서 동작 |
| 브라우저 | Chrome (권장) | — | WebGL·Worker·AudioWorklet 필요 |

- 프론트(소윤)는 `import { createWebcamSource, createMicCapture } from '@sonmal/device-web'`로 가져다 씀. 프레임워크(React 등) 의존 없음.

### 학습 `ml/sign-word` (Python)
| 구분 | 사용 | 버전 | 용도 |
|---|---|---|---|
| 언어 | Python | 3.13 | |
| 학습 | PyTorch | 2.16 | 양방향 GRU 2층 (비교 후보: ST-GCN) |
| 배포 형식 | ONNX (opset 17) | onnx 1.23 | 실시간 서버(Java)가 로드 |
| 검증 | ONNX Runtime | 1.32 | 내보낸 모델 실행·지연 측정 |
| 수치 | NumPy | 2.5 | 전처리, fixture(.npy) |

### 파트 사이 연결
| 연결 | 형식 |
|---|---|
| 디바이스 → 프론트 | TS 함수 호출, `KpFrame` 객체 / PCM16 `ArrayBuffer` |
| 프론트 → 실시간 서버 | WebSocket `kp.frame` (JSON), 음성은 PCM16 (명세서 기준) |
| 학습 → 실시간 서버 | `model.onnx` + `labels.json` + `meta.json` 파일 전달, Java에서 ONNX Runtime으로 추론 |
| 데이터 | `.kp.json` (좌표만, 영상 없음), `contracts/face40.json` (얼굴 40점 번호) |

## 남은 것 (디바이스)
1. 실제 웹캠 점검: 손 좌우(R/L), 얼굴 40점 위치, fps, 지연, 마이크 → 이게 끝나야 녹화 시작
2. 팀 녹화 (단어 10~15개 × 15회 × 4명)
3. 실제 데이터로 첫 학습 → v1 전달
4. mood 정답 녹화 → 임계값 보정 (`mood_eval.py`)
5. 실제 녹화로 parity 파일 교체 → 유현 전달

> 결정: AIHub 데이터는 쓰지 않고 **명세서(v1.1)대로 팀 직접 녹화**로 학습.

## 표정으로 의문·부정 판단 — 협의 필요

**지금 상태:** 디바이스 `expr` 계산, Python 기준 구현, 잠정 규칙까지 구현 완료. 형식은 `contracts/expr-mood.md`, 유현 확인 대기.

**제안 구조**
```
[디바이스] kp.frame에 선택 필드 expr 추가 (프레임마다 숫자 5개)
           expr: { browUp, browDown, eyeWide, headYaw, headPitch }
[실시간]   문장 구간이 끝나면 expr로 mood 판단 → statement | question | negation
           → LLM gloss_to_korean 요청에 mood 전달 → "~요?" / "안 ~요"
[에이전트] 부정은 뜻이 뒤집히므로 확신 낮으면 되묻기 대상
```
- 값은 face40 좌표(눈썹·눈·코끝)에서 계산. 새 라이브러리·설정 없음, 녹화 파일로 다시 계산 가능.
- 선택 필드 추가라 기존 형식은 안 깨짐. 단어 모델 입력(323개)도 그대로 → 재학습 불필요.
- 판단은 처음엔 규칙으로 (예: 눈썹 올림 평균이 기준 이상 → 의문, 1초 안에 고개 좌우 방향 2번 이상 바뀜 → 부정). 기준값은 녹화 데이터로 정함.
- 감정은 해커톤에서 제외.

### 협의 항목
`README.device.md`의 "협의 상태" 표가 최신이에요. 표정 형식 세부는 `contracts/expr-mood.md` 6장.

### 유진 (에이전트)에게
- mood=negation(또는 negQuestion)이고 moodConf=low일 때 되묻기 대상에 넣을지
- LLM 답의 mood별 어미 검사 (`contracts/expr-mood.md` 2.1)

### 소윤 (프론트)에게
- 따로 할 일 없음 (`createWebcamSource`가 주는 프레임을 그대로 보내면 frameW/frameH·expr도 같이 감)
- mood를 화면에 표시할지 (평서가 아닐 때만)
- frameId: 명세서는 "WS 연결마다 0부터", 지금은 "카메라 시작마다 0부터". WS 재연결 때 어떻게 할지

### 전원
- 한국수어 의문·부정 표정 신호 확인 (수어사전 / 통역사, 기획안 미정 Q7)
- 학습 단어 10~15개 확정 + 팀원 동작 통일
- face40·손 좌우는 웹캠 점검 후 지예가 확정 (명세서: 1시간 안에)
