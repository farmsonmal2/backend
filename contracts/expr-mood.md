# expr / mood 명세 v0.1 (초안, 지예 → 유현)

구현: 디바이스 `packages/device-web/src/expr.ts`, 기준 구현 `ml/sign-word/sonmal_kp/expr.py`·`mood.py`, 대조 파일 `parity/mood_fixture.json`.

표정으로 의문·부정을 판단하기 위한 형식. 명세서 11.4의 선택 필드 추가 절차를 따른다 (받는 쪽 유현 동의).

역할
- 디바이스(지예): 프레임마다 `expr` 계산해서 `kp.frame`에 실음. 기준 규칙·임계값·정답 데이터 제공.
- 실시간(유현): 문장 구간이 끝나면 그 구간의 `expr`로 `mood` 판단 → LLM 요청과 결과 메시지에 실음.
- 에이전트(유진): LLM 결과 어미 검사, 확신 낮은 부정은 되묻기.
- 프론트(소윤): 결과의 `mood`가 평서가 아닐 때 표시할지 결정.

---

## 1. `kp.frame.payload.expr` (디바이스 → 서버)

`contracts/ws/events/kp.frame.schema.json`이 `additionalProperties: false`라서 이 필드를 스키마에 선택 항목으로 추가해야 한다 (이 PR에 포함, 합의되면 병합).

```json
"expr": { "browUp": 0.084, "browDown": -0.012, "eyeWide": 0.031, "headYaw": -0.020, "headPitch": 0.015 }
```

- **선택 필드.** 아래 경우에는 키 자체가 없다: 얼굴이 안 잡힘, 기준선이 아직 준비 안 됨(1.3).
- 모든 값은 **기준선 대비 변화량**, 단위 없음(눈 사이 거리 IOD 기준 비율), 소수 3자리.
- 0 = 평소 얼굴. 대략 범위 -0.5 ~ +0.5 (범위 밖도 잘라내지 않음).

### 1.1 계산에 쓰는 점 (face40 배열 위치, `contracts/face40.json` 순서)

| 이름 | face40 위치 | MediaPipe 번호 |
|---|---|---|
| 왼눈썹 5점 | 0~4 (4 = 안쪽 끝) | 300,293,334,296,336 |
| 오른눈썹 5점 | 5~9 (9 = 안쪽 끝) | 70,63,105,66,107 |
| 왼눈 | 10 안쪽꼬리, 11·12 윗눈꺼풀, 13 바깥꼬리, 14·15 아랫눈꺼풀 | 362,385,387,263,373,380 |
| 오른눈 | 16 바깥꼬리, 17·18 윗눈꺼풀, 19 안쪽꼬리, 20·21 아랫눈꺼풀 | 33,160,158,133,153,144 |
| 코끝 | 38 | 1 |

"왼쪽/오른쪽" = 농인 본인 기준.

### 1.2 원값(raw) 계산 — 프레임마다

좌표는 x, y만 쓴다 (z 안 씀). 단어 모델 전처리(6.4)와 같이 **픽셀 좌표**로 바꿔 계산: `X = x · frameW`, `Y = y · frameH`.

```
eyeCenterL = mean(10..15),  eyeCenterR = mean(16..21)
IOD        = |eyeCenterL − eyeCenterR|            (눈 사이 거리, 얼굴 크기 기준)
eyeMid     = (eyeCenterL + eyeCenterR) / 2

browUp_raw    = mean( eyeCenterL.Y − mean(0..4).Y ,  eyeCenterR.Y − mean(5..9).Y ) / IOD
                → 눈썹이 올라가면 커짐 (화면 Y는 아래로 증가)
browDown_raw  = − |p4 − p9| / IOD
                → 미간이 좁아지면(찡그림) 커짐
eyeWide_raw   = mean( |p11−p15|/|p10−p13| , |p12−p14|/|p10−p13| ,
                      |p17−p21|/|p16−p19| , |p18−p20|/|p16−p19| )
                → 눈이 커지면 커짐
headYaw_raw   = (p38.X − eyeMid.X) / IOD
                → 코끝이 화면 오른쪽으로 가면 + (농인 본인의 왼쪽으로 고개 돌림)
headPitch_raw = (p38.Y − eyeMid.Y) / IOD
                → 고개를 숙이면 +, 턱을 들면 −
```

### 1.3 기준선(사람마다 다른 얼굴 보정)

- 기준선 = **손이 안 보이는 프레임**(`handsVisible=false`, 얼굴 있음)의 raw 값 **최근 10개의 중앙값**. 손 내린 상태 = 평소 얼굴로 본다.
- 손이 보이는 동안은 기준선을 **고정**(수어 중 표정이 기준에 섞이지 않게).
- 표본이 **4개 미만이면 기준선 준비 안 됨** → `expr` 보내지 않음. (손 없을 때 2fps라 약 2초)
- 소스 시작(`start`) 때 초기화. 손님이 바뀌면 손 내린 동안 자연히 새 사람 값으로 바뀜.
- 처리 순서(프레임마다): ① 얼굴이 있고 손이 안 보이면 raw를 기준선 창에 넣음 → ② 창이 4개 이상이면 `expr.k = raw.k − 중앙값(창의 k)`. 중앙값은 항목별, 짝수 개면 가운데 두 값 평균.
- 반올림: `floor(v·1000 + 0.5) / 1000` (JS `Math.round`와 같음, Python `round()`와 다름 주의).
- 눈 사이 거리나 눈 가로 길이가 1e-6보다 작으면 그 프레임은 expr 없음.

### 1.4 기준 구현
- 기준 구현은 Python `ml/sign-word/sonmal_kp/expr.py`. TS(디바이스)와의 일치는 `ml/sign-word/expr_parity.py`로 확인 (허용 오차 0.0011).
- 녹화 파일에는 face40 원좌표가 그대로 남으므로, 정의가 바뀌어도 다시 계산할 수 있다.

---

## 2. mood 판단 (서버, 문장 구간 끝에서)

### 2.1 출력값

| mood | 뜻 | LLM 어미 검사 (③) |
|---|---|---|
| `statement` | 평서 | 검사 없음 |
| `question` | 의문 | 문장이 `?`로 끝나야 함 |
| `negation` | 부정 | 부정 표현(안·못·않·없·아니·말) 포함, `?` 없음 |
| `negQuestion` | 부정 의문 ("신청 안 하셨어요?") | 부정 표현 포함 + `?`로 끝남 |

`moodConf`: `"high"` | `"low"`. 판단에 쓴 값이 임계값의 ±20% 안이면 `low` → 에이전트가 되묻기 대상으로 쓸 수 있음.

### 2.2 규칙 (숫자는 **잠정값**, 녹화 분석 후 2.3 설정 파일만 바꿈)

입력: 문장 구간 `[startTs, endTs]` 안에서 `expr`가 있는 프레임들 (captureTs 기준). `expr` 있는 프레임이 구간의 50% 미만이면 → `statement`, `moodConf: "low"`.

**의문 (question)**
1. 구간의 **뒤쪽 50%** 시간만 본다 (의문 표정은 문장 끝 쪽에 나옴).
2. 그 안에서 `browUp ≥ 0.06` **또는** (`browUp ≥ 0.03` 이고 `eyeWide ≥ 0.05`) 인 프레임을 "의문 프레임"으로 센다.
3. 의문 프레임이 **연속 200ms 이상** 이어지는 구간이 있으면 의문. 연속 길이 = 연속된 의문 프레임 중 첫 프레임과 마지막 프레임의 captureTs 차이. expr 없는 프레임은 연속을 끊는다.
4. 판단에 쓴 값: 연속 길이(ms) → `moodConf`는 200ms 기준 ±20%.

**부정 (negation) — 고개 젓기**
1. 구간 전체의 `headYaw`를 3프레임 이동평균으로 부드럽게 한다.
   (expr 있는 프레임만 이어 붙여서, 가운데 기준 ±1프레임 평균, 양 끝은 있는 값만 평균)
2. 지그재그로 방향 전환점을 찾는다: 시작값에서 0.08 이상 벌어지면 방향이 정해지고, 그 방향의 극값을 계속 갱신하다가 극값에서 반대로 **0.08 이상** 돌아오면 그 극값을 전환점으로 확정.
3. 연속한 전환점 2개(minReversals)가 **1500ms 안**이면 부정.
4. 판단에 쓴 값: 부정이면 그 전환점들 사이 흔들림 폭 중 최소, 아니면 구간 전체 headYaw (최대 − 최소) → `moodConf`는 0.08 기준 ±20%.

**결합**: 둘 다 → `negQuestion`, 의문만 → `question`, 부정만 → `negation`, 없음 → `statement`. `moodConf`는 해당 규칙 중 낮은 쪽.

### 2.3 설정 파일 `contracts/mood-rules.json`

```json
{
  "version": "0.1",
  "minExprCoverage": 0.5,
  "question": {
    "tailRatio": 0.5,
    "browUpStrong": 0.06,
    "browUpWeak": 0.03,
    "eyeWideWithWeak": 0.05,
    "minRunMs": 200
  },
  "negation": {
    "smoothFrames": 3,
    "minSwing": 0.08,
    "minReversals": 2,
    "windowMs": 1500
  },
  "lowConfMargin": 0.2
}
```

### 2.4 기준 구현과 대조
- Python `ml/sign-word/sonmal_kp/mood.py`의 `judge()`가 기준 구현. 같은 설정 파일을 읽는다.
- `parity/mood_fixture.json` (`ml/sign-word/mood_eval.py`가 생성):
  ```json
  { "rulesVersion": "0.1",
    "items": [ { "file": "...kp.json", "label": "question", "span": [s, e],
                 "input": [[ms, {"browUp":…} | null], ...],
                 "expect": { "mood": "question", "moodConf": "high" }, "detail": {…} } ] }
  ```
  `input`이 서버가 받는 값 그대로라 Java는 `judge(input, span[0], span[1])` 결과만 `expect`와 비교하면 된다. `label`은 녹화 의도(정답), `expect`는 Python 판단.

---

## 3. 메시지에 싣는 위치 (유현이 명세서 메시지 이름에 맞춰 확정)

- LLM `gloss_to_korean` 요청: `"mood": "question"` (항상 포함, 기본 `statement`).
- 문장 결과 메시지 payload: `"mood"`, `"moodConf"` **선택 필드**, `statement`이면 생략.
  → 확정(유현): `caption.show` payload. 둘은 항상 같이 옴. 스키마·예시 `contracts/examples/caption.show.question.json`.

---

## 4. 정답 데이터 `.kp.json` (디바이스 → 유현)

녹화 파일(sonmal-kp v1)에 선택 필드 추가:

```json
{
  "kind": "sentence",
  "glosses": ["장애인연금", "신청"],
  "mood": "question",
  "segments": [ { "gloss": "장애인연금", "startMs": 400, "endMs": 1350 }, ... ],
  ...
}
```

- `mood`: 녹화 전에 정하고 그 표정으로 수어함. 4종 중 하나.
- 문장 구간 = 첫 segment 시작 ~ 마지막 segment 끝. segments가 비어 있으면 손이 보인 첫~마지막 프레임 ±100ms.
- 세트 구성: 같은 문장을 **평서·의문·부정(·부정의문)으로 각각** 찍음. 문장 5개 × mood 3~4종 × 사람 3명 × 3회 이상.

---

## 5. 전달 순서

| # | 무엇 | 언제 |
|---|---|---|
| 1 | 이 문서 (expr 정의, 규칙, 설정 형식) | 지금 |
| 2 | 디바이스 `expr` 구현 + `expr.py`, `mood.py` 기준 구현 + 잠정 설정 파일 | **완료** (가짜 데이터로 TS=Python, 규칙 동작 확인) |
| 3 | mood 라벨 녹화 `.kp.json` + fixture | 팀 녹화 후 |
| 4 | 보정된 `mood-rules.json` (값만 바뀜) | 분석 후 |

## 6. 유현이 확인해 줄 것
- 1.3 기준선을 디바이스에서 계산하는 방식으로 괜찮은지 (손님 교체 시 손 내린 2초 동안 기준선 없음)
- 2.1 `negQuestion`을 별도 값으로 둬도 되는지
- 3의 정확한 메시지 이름과 필드 위치
- 2.2 "문장 구간"이 7.1 분할기의 구간과 같은 것인지
