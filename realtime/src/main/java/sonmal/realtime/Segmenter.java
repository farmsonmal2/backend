package sonmal.realtime;

import java.util.ArrayList;
import java.util.List;

/**
 * 손목 움직임으로 단어·문장 구간을 자른다 (명세서 7.1). 시간은 captureTs 기준.
 * 학습용 Python 판 ml/sign-word/sonmal_kp/segmenter.py 와 결과가 같아야 한다 (segmenter-parity, SegmenterParityTest).
 * <ul>
 * <li>이동량: 직전·이번 프레임에 다 있는 손의 손목 (x, y) 거리 평균. 공통 손이 없으면 이동량 없음(정지로 봄).
 * <li>단어 시작: 단어 밖에서 손이 보이고 쉬는 중이 아니며 이동량 ≥ STILL.
 * <li>단어 끝: 이동량 &lt; STILL 이 300ms → 정지가 시작되기 직전 프레임이 끝.
 * <li>문장 끝: 쉬는 상태(손 없음, 또는 보이는 손목이 전부 골반 아래)가 1.0초, 또는 단어 8개째.
 *     진행 중 단어는 쉬기 시작하기 직전 프레임에서 끝.
 * <li>8프레임 미만 단어는 버린다. 프레임 수는 손이 안 보인 프레임도 센다.
 * </ul>
 */
final class Segmenter {
    // shortcut: 움직임은 "프레임 사이 이동 거리"다. 30fps 기준 값이라 fps 가 크게 다르면 시간당 속도로 바꾼다.
    static final double STILL = 0.004;
    static final long WORD_GAP_MS = 300, SENTENCE_GAP_MS = 1000;
    static final int MIN_FRAMES = 8, MAX_WORDS = 8;

    /** leftWrist/rightWrist 는 lh/rh 0번 [x, y], 그 손이 없으면 null. hipY 는 pose 23·24 y 중 큰 값. */
    record Frame(long ts, boolean handsVisible, double[] leftWrist, double[] rightWrist, double hipY) {
        boolean visible() { return handsVisible && (leftWrist != null || rightWrist != null); }

        boolean resting() {
            if (!visible()) return true;
            return (leftWrist == null || leftWrist[1] > hipY) && (rightWrist == null || rightWrist[1] > hipY);
        }
    }

    record Word(long startMs, long endMs, int frames) {}

    /** word: 이 프레임에서 끝난 단어(없으면 null). sentence: 문장이 끝났으면 그 문장의 단어들(비어 있을 수 있음), 아니면 null. */
    record Step(Word word, List<Word> sentence) {}

    private final List<Word> words = new ArrayList<>();
    private Frame prev;
    private boolean open, inWord;
    private int i = -1, startIdx, stillIdx = -1, restIdx = -1;
    private long startTs, stillTs, restTs, beforeStillTs, beforeRestTs;
    private Word closed;
    private List<Word> ended;

    /** 문장이 시작되어 끝나기 전이면 true. */
    boolean active() { return open || !words.isEmpty(); }

    /** 단어 구간 안이면 true. */
    boolean inWord() { return inWord; }

    /** 단어나 문장이 끝난 프레임이면 Step, 아니면 null. captureTs 가 직전보다 늦지 않은 프레임은 버린다. */
    Step push(Frame f) {
        if (prev != null && f.ts() <= prev.ts()) return null;
        Frame p = prev;
        prev = f;
        i++;
        closed = null;
        ended = null;
        long beforeTs = p == null ? f.ts() : p.ts();

        if (f.resting()) {
            if (restIdx < 0) {
                restIdx = i;
                restTs = f.ts();
                beforeRestTs = beforeTs;
            }
            // 단어 사이에 손을 잠깐 내려도 단어를 닫는다 (안 그러면 앞뒤 단어가 한 구간이 된다). 300ms 미만 추적 끊김은 그대로 둔다
            if (inWord && f.ts() - restTs >= WORD_GAP_MS) close(restIdx - 1, beforeRestTs);
            if (f.ts() - restTs >= SENTENCE_GAP_MS) {
                if (inWord) close(restIdx - 1, beforeRestTs);
                if (active()) endSentence();
            }
        } else {
            restIdx = -1;
        }

        if (f.visible()) {
            double m = p == null ? -1 : moved(p, f);
            boolean moving = m >= STILL;
            if (!inWord) {
                if (moving && !f.resting()) {
                    inWord = open = true;
                    startIdx = i;
                    startTs = f.ts();
                    stillIdx = -1;
                }
            } else if (moving) {
                stillIdx = -1;
            } else {
                if (stillIdx < 0) {
                    stillIdx = i;
                    stillTs = f.ts();
                    beforeStillTs = beforeTs;
                }
                if (f.ts() - stillTs >= WORD_GAP_MS) {
                    close(stillIdx - 1, beforeStillTs);
                    stillIdx = -1;
                }
            }
        }
        return closed == null && ended == null ? null : new Step(closed, ended);
    }

    /** 스트림이 끝났을 때 (상담 종료·녹화 끝) 진행 중 단어를 닫는다. 녹화 끝 규칙은 Python 판과 같다. */
    Step flush() {
        closed = null;
        ended = null;
        if (inWord) {
            if (restIdx >= 0) close(restIdx - 1, beforeRestTs);
            else close(i, prev.ts());
        }
        return closed == null ? null : new Step(closed, ended);
    }

    private void close(int endIdx, long endTs) {
        inWord = false;
        if (endIdx < startIdx) { endIdx = startIdx; endTs = startTs; }
        int n = endIdx - startIdx + 1;
        if (n < MIN_FRAMES) return;
        closed = new Word(startTs, endTs, n);
        words.add(closed);
        if (words.size() >= MAX_WORDS) endSentence();
    }

    private void endSentence() {
        ended = new ArrayList<>(words);
        words.clear();
        open = false;
    }

    /** 양쪽 프레임에 다 있는 손목 이동 거리의 평균. 공통 손이 없으면 -1. */
    private static double moved(Frame a, Frame b) {
        double sum = 0;
        int n = 0;
        if (a.leftWrist() != null && b.leftWrist() != null) { sum += dist(a.leftWrist(), b.leftWrist()); n++; }
        if (a.rightWrist() != null && b.rightWrist() != null) { sum += dist(a.rightWrist(), b.rightWrist()); n++; }
        return n == 0 ? -1 : sum / n;
    }

    private static double dist(double[] a, double[] b) { return Math.hypot(a[0] - b[0], a[1] - b[1]); }
}
