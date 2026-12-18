package sonmal.realtime;

import java.util.ArrayList;
import java.util.List;

/**
 * 손목 움직임으로 단어·문장 구간을 자른다 (명세서 7.1). 시간은 captureTs 기준.
 * 단어 끝: 손목 움직임이 STILL 미만인 채로 300ms. 문장 끝: 손이 안 보이거나 손목이 엉덩이 아래인 채로 1.0초, 또는 단어 8개째.
 * 8프레임 미만 단어는 버린다.
 */
final class Segmenter {
    // shortcut: 움직임은 "프레임 사이 이동 거리"다. 30fps 기준 값이라 fps 가 크게 다르면 시간당 속도로 바꾼다.
    static final double STILL = 0.004;
    static final long WORD_GAP_MS = 300, SENTENCE_GAP_MS = 1000;
    static final int MIN_FRAMES = 8, MAX_WORDS = 8;

    /** leftWrist/rightWrist 는 [x, y], 그 손이 안 보이면 null. */
    record Frame(long ts, boolean handsVisible, double[] leftWrist, double[] rightWrist, boolean wristsLow) {}

    record Word(long startMs, long endMs, int frames) {}

    private final List<Word> words = new ArrayList<>();
    private Frame prev;
    private boolean sentence, inWord;
    private long wordStart, lastActive, stillSince = -1, restSince = -1;
    private int wordFrames, stillFrames;

    /** 문장이 시작되어 끝나기 전이면 true. */
    boolean active() { return sentence; }

    /** 문장이 끝났으면 (버려진 단어를 뺀) 단어 목록, 아니면 null. 단어가 하나도 없으면 빈 목록. */
    List<Word> push(Frame f) {
        Frame p = prev;
        prev = f;
        if (!f.handsVisible() || f.wristsLow()) {
            if (!sentence) return null;
            if (restSince < 0) restSince = f.ts();
            if (f.ts() - restSince < SENTENCE_GAP_MS) return null;
            if (inWord) closeWord(lastActive, wordFrames - stillFrames);
            return finish();
        }
        restSince = -1;
        lastActive = f.ts();
        if (p == null || moved(p, f) >= STILL) {
            stillSince = -1;
            stillFrames = 0;
            sentence = true;
            if (!inWord) {
                inWord = true;
                wordStart = f.ts();
                wordFrames = 0;
            }
            wordFrames++;
        } else {
            if (stillSince < 0) stillSince = f.ts();
            stillFrames++;
            if (inWord) {
                wordFrames++;
                if (f.ts() - stillSince >= WORD_GAP_MS) {
                    closeWord(stillSince, wordFrames - stillFrames);
                    if (words.size() >= MAX_WORDS) return finish();
                }
            }
        }
        return null;
    }

    private void closeWord(long endMs, int frames) {
        inWord = false;
        if (frames >= MIN_FRAMES) words.add(new Word(wordStart, endMs, frames));
    }

    private List<Word> finish() {
        var out = new ArrayList<>(words);
        words.clear();
        sentence = inWord = false;
        stillSince = restSince = -1;
        stillFrames = 0;
        return out;
    }

    /** 양쪽 프레임에 다 보이는 손목의 최대 이동 거리. 비교할 손이 없으면 움직인 것으로 본다. */
    private static double moved(Frame a, Frame b) {
        double m = -1;
        if (a.leftWrist() != null && b.leftWrist() != null) m = Math.max(m, dist(a.leftWrist(), b.leftWrist()));
        if (a.rightWrist() != null && b.rightWrist() != null) m = Math.max(m, dist(a.rightWrist(), b.rightWrist()));
        return m < 0 ? Double.MAX_VALUE : m;
    }

    private static double dist(double[] a, double[] b) { return Math.hypot(a[0] - b[0], a[1] - b[1]); }
}
