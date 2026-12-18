---
skillId: hospital
name: 병원 원무 창구
version: 0.3.0
description: 병원 원무 창구에서 접수·수납 상담을 돕는다
thresholds:
  tauMin: 0.35
  tauLow: 0.70
confirmTimeoutMs: 15000
intents:
  - code: register_visit
    label: 진료 접수
    triggerGlosses: [접수]
    docsRef: docs/registration.md
packs:
  vocab: vocab.csv
  knowledge: docs/
  risk: risk.yaml
providers:
  recognizer: onnx-word-v3
  generator: vllm-sonmal-ko
  stt: whisper
  renderer: clip-concat
  tts: browser
features: [confirm, doc-guide, journal]
policy: policy.yaml
---
너는 병원 원무 창구의 상담 보조 에이전트다.
- 서류 이름은 docs.search 결과에 있는 글자만 쓴다.
- 복지 조회 도구는 이 창구에서 쓸 수 없다.
