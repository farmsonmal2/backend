"""단어·문장 구간 나누기 — 명세서 v1.1 7.1의 Python 판. Java(실시간)와 결과가 같아야 한다 (segmenter-parity).

명세서 7.1 + 지예 해석 (유현 확인 필요, README.device.md "분할기 세부"):
  - 프레임은 captureTs 순으로 처리.
  - 이동량: 직전 프레임과 이번 프레임에 모두 있는 손의 손목(0번) (x, y) 거리. 정규화 좌표(0~1) 그대로,
    두 손 다 있으면 평균, 공통 손이 없으면 이동량 없음(None).
  - 단어 시작: 단어 밖에서 손이 보이고 이동량 ≥ 0.004인 첫 프레임.
  - 단어 끝(정지): 단어 안에서 이동량 < 0.004(또는 None인데 손은 보임)인 상태가 시작된 프레임부터
    300ms 이상 이어지면 → 단어 끝 = 정지가 시작되기 직전 프레임.
  - 단어 끝(손 내림): 단어 안에서 손이 안 보이거나 손목이 전부 골반 아래인 상태가 300ms 이어짐
    → 단어 끝 = 그 상태가 시작되기 직전 프레임 (명세서 7.1, Java Segmenter와 같음). 300ms 미만 끊김은 단어 진행.
  - 문장 끝: 손이 안 보이는 프레임이 1.0초 이어짐, 또는 보이는 손목이 전부 골반(pose 23·24 y 중 큰 값)보다
    아래인 상태가 1.0초 이어짐 → 진행 중인 단어는 그 상태가 시작되기 직전 프레임에서 끝.
  - 단어 8개가 되면 문장 끝.
  - 프레임 8개 미만인 단어 구간은 버림.
  - 녹화가 끝날 때 진행 중인 단어는 마지막 프레임에서 끝 (손 없음/골반 아래 상태였다면 그 직전 프레임).
"""
from __future__ import annotations

import math

MOVE_TH = 0.004
STILL_MS = 300
WORD_GAP_MS = 300
SENT_GAP_MS = 1000
MIN_FRAMES = 8
MAX_WORDS = 8


def _wrists(f: dict) -> dict:
    out = {}
    for k in ("lh", "rh"):
        if k in f:
            out[k] = (f[k][0], f[k][1])
    return out


def _below_hip(f: dict) -> bool:
    w = _wrists(f)
    if not w:
        return False
    hip_y = max(f["pose"][23 * 3 + 1], f["pose"][24 * 3 + 1])
    return all(y > hip_y for _, y in w.values())


def segment(frames: list[dict]) -> list[dict]:
    """→ [{"startTs", "endTs", "nFrames", "sentence"}], 시각은 captureTs (절대 ms), 양 끝 포함."""
    fr = sorted(frames, key=lambda f: f["captureTs"])
    words: list[dict] = []
    sentence = 0
    words_in_sentence = 0
    in_word = False
    w_start_i = 0
    still_i = None  # 정지가 시작된 프레임 번호
    rest_i = None  # 문장 끝 조건(손 없음 / 골반 아래)이 시작된 프레임 번호
    sentence_open = False
    prev = None

    def close_word(end_i: int):
        nonlocal in_word, words_in_sentence, sentence, sentence_open
        in_word = False
        n = end_i - w_start_i + 1
        if n >= MIN_FRAMES:
            words.append({"startTs": fr[w_start_i]["captureTs"], "endTs": fr[end_i]["captureTs"],
                          "nFrames": n, "sentence": sentence})
            words_in_sentence += 1
            if words_in_sentence >= MAX_WORDS:
                end_sentence()

    def end_sentence():
        nonlocal sentence, words_in_sentence, sentence_open
        if words_in_sentence:
            sentence += 1
        words_in_sentence = 0
        sentence_open = False

    for i, f in enumerate(fr):
        t = f["captureTs"]
        visible = bool(f.get("handsVisible")) and ("lh" in f or "rh" in f)
        resting = (not visible) or _below_hip(f)

        # 이동량
        move = None
        if prev is not None:
            a, b = _wrists(prev), _wrists(f)
            common = [k for k in a if k in b]
            if common:
                move = sum(math.dist(a[k], b[k]) for k in common) / len(common)
        prev = f

        # 문장 끝 조건
        if resting:
            if rest_i is None:
                rest_i = i
            # 단어 사이에 손을 잠깐 내려도 단어를 닫음 (Java Segmenter와 같은 줄, 명세서 7.1)
            if in_word and t - fr[rest_i]["captureTs"] >= WORD_GAP_MS:
                close_word(max(rest_i - 1, w_start_i))
            if t - fr[rest_i]["captureTs"] >= SENT_GAP_MS:
                if in_word:
                    close_word(max(rest_i - 1, w_start_i))
                if sentence_open or words_in_sentence:
                    end_sentence()
        else:
            rest_i = None

        if not visible:
            continue  # 손이 잠깐 사라진 건 1초 전까지는 단어 진행으로 봄

        moving = move is not None and move >= MOVE_TH
        if not in_word:
            if moving and not resting:
                in_word, w_start_i, still_i = True, i, None
                sentence_open = True
            continue
        # 단어 안
        if moving:
            still_i = None
        else:
            if still_i is None:
                still_i = i
            if t - fr[still_i]["captureTs"] >= STILL_MS:
                close_word(max(still_i - 1, w_start_i))
                still_i = None

    if in_word:  # 녹화 끝: 쉬는 중이면 쉬기 직전 프레임, 아니면 마지막 프레임에서 끝
        close_word(max(rest_i - 1, w_start_i) if rest_i is not None else len(fr) - 1)
    return words


def segment_recording(rec: dict) -> list[dict]:
    """녹화 파일 → 구간 목록 (startMs/endMs는 첫 프레임 기준, 사람 segments와 같은 기준)."""
    fr = sorted(rec["frames"], key=lambda f: f["captureTs"])
    if not fr:
        return []
    t0 = fr[0]["captureTs"]
    return [{"startMs": w["startTs"] - t0, "endMs": w["endTs"] - t0, "nFrames": w["nFrames"],
             "sentence": w["sentence"]} for w in segment(fr)]


def label_segments(auto: list[dict], human: list[dict], min_overlap: float = 0.5) -> list[dict]:
    """분할기 구간에 사람 구간의 gloss를 붙인다 (명세서 6.3 v1.1).
    겹친 길이 / 분할기 구간 길이 ≥ 50%인 사람 구간 중 가장 많이 겹친 것. 없으면 gloss None(학습 제외)."""
    out = []
    for s in auto:
        d = max(s["endMs"] - s["startMs"], 1e-9)
        best, best_ov = None, 0.0
        for h in human:
            ov = min(s["endMs"], h["endMs"]) - max(s["startMs"], h["startMs"])
            if ov / d >= min_overlap and ov > best_ov:
                best, best_ov = h["gloss"], ov
        out.append({**s, "gloss": best})
    return out
