# parity — Python 기준값 (Java 대조용)

| 파일 | 내용 | Java에서 확인할 것 |
|---|---|---|
| `sample.kp.json` | 대조용 녹화 파일 | — |
| `expected_input.json` | `sample.kp.json`의 `segments[0]` 구간 전처리 결과 (v1.1: 픽셀 정규화·z 규칙·시각 기준 보간) `[48][323]` | Java 전처리 결과와 최대 오차 < 1e-4 |
| `expected_logits.json` | 위 입력을 `models/sign-word/v0/model.onnx`에 넣은 출력 `[V]` (softmax 전) | top3 순서 동일 |
| `expected_top3.json` | 참고용 top3 (전체 라벨 softmax) | — |
| `mood_fixture.json` | 문장 구간별 서버 입력 `[[상대 ms, expr\|null], ...]` + 구간 + 기대 mood | `judge(input, start, end)` 결과 `mood`, `moodConf` 동일 |

**지금 파일은 가짜 데이터(gen_synthetic*.py)로 만든 것**이라 값 자체는 의미 없고, Java 연결·대조 코드 확인용이다.
팀 녹화 후 같은 이름으로 교체한다:

```sh
cd ml/sign-word
.venv/bin/python fixture.py --rec ../../data/recordings/<파일>.kp.json --model ../../models/sign-word/v1 --out ../../parity
.venv/bin/python mood_eval.py --data ../../data/recordings --out ../../parity/mood_fixture.json
```

## 분할기 (segmenter-parity, 명세서 v1.1 6.3)

| 파일 | 내용 | Java에서 확인할 것 |
|---|---|---|
| `segmenter/*.kp.json` | 녹화 파일 6개 (`문장턴1__P01__01`: 단어 사이 손 내림 → 단어 끝 규칙 확인용, 시나리오 영상에서 뽑은 좌표) | — |
| `segmenter_expected.json` | 파일별 분할기 구간 `{startMs, endMs, nFrames, sentence}` (첫 프레임 기준, 구간 첫·마지막 프레임 시각) | 구간 개수·시각·문장 번호 동일 |

```sh
.venv/bin/python segmenter_parity.py --out ../../parity/segmenter_expected.json <녹화 5개>
```
