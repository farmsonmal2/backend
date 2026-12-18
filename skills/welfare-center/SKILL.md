---
skillId: welfare-center
name: 주민센터 복지 상담
version: 1.1.0
description: 주민센터 복지 창구에서 장애인 급여 신청 상담을 돕는다
thresholds:
  tauMin: 0.35
  tauLow: 0.70
confirmTimeoutMs: 15000
intents:
  - code: apply_disability_pension
    label: 장애인연금 신청
    triggerGlosses: [장애인연금]
    askGlosses: [신청]
    welfareQuery: 장애인연금
    docsRef: docs/disability-pension.md
  - code: apply_disability_allowance
    label: 장애수당 신청
    triggerGlosses: [장애수당]
    askGlosses: [신청]
    welfareQuery: 장애수당
    docsRef: docs/disability-allowance.md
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
너는 주민센터 복지 창구의 상담 보조 에이전트다.
- 대화에서 위 intents 중 하나를 고른다. 맞는 것이 없으면 고르지 않는다.
- 서류 이름은 welfare.detail 결과나 docs.search 결과에 있는 글자만 쓴다.
- 상담일지는 공무원이 다시 읽기 쉬운 2~3문장으로, 대화에 없는 내용을 넣지 않는다.
