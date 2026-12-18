package sonmal.realtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class SegmenterTest {
    static final long DT = 33; // 30fps
    static final double HIP = 0.6;
    final Segmenter seg = new Segmenter();
    long ts = 1000;
    double x = 0.3;
    List<Segmenter.Word> result; // 마지막으로 끝난 문장
    final List<Segmenter.Word> wordsSeen = new ArrayList<>();

    void push(boolean hands, boolean low, double dx) {
        x += dx;
        var r = seg.push(new Segmenter.Frame(ts, hands, hands ? new double[] {x, low ? 0.9 : 0.5} : null, null, HIP));
        if (r != null && r.word() != null) wordsSeen.add(r.word());
        if (r != null && r.sentence() != null) result = r.sentence();
        ts += DT;
    }

    void moving(int n) { for (int i = 0; i < n; i++) push(true, false, 0.01); }
    void still(int ms) { for (int t = 0; t < ms; t += DT) push(true, false, 0); }
    void absent(int ms) { for (int t = 0; t < ms; t += DT) push(false, false, 0); }

    @Test
    void twoWordsThenHandsDownEndsSentence() {
        moving(20);
        still(400);
        moving(20);
        assertNull(result);
        assertEquals(1, wordsSeen.size()); // 첫 단어는 정지 300ms 에서 바로 끝난다 (recog.partial 시점)
        absent(1100);
        assertEquals(2, result.size());
        assertTrue(result.get(0).endMs() < result.get(1).startMs());
        assertEquals(19, result.get(0).frames()); // 첫 프레임은 비교할 직전 프레임이 없어 움직임이 아니다
        assertEquals(20, result.get(1).frames());
        assertEquals(1000 + 19 * DT, result.get(0).endMs()); // 정지가 시작되기 직전 프레임
        assertFalse(seg.active());
    }

    @Test
    void shortBlipIsDroppedAndYieldsEmptySentence() {
        moving(5);
        absent(1100);
        assertEquals(0, result.size());
    }

    @Test
    void wristsBelowHipsForOneSecondEndsSentence() {
        moving(20);
        for (int t = 0; t < 1100; t += DT) push(true, true, 0);
        assertEquals(1, result.size());
    }

    @Test
    void movingBelowHipsDoesNotStartWord() {
        for (int i = 0; i < 20; i++) push(true, true, 0.01);
        assertFalse(seg.active());
    }

    @Test
    void briefDropoutDoesNotEndSentence() {
        moving(20);
        absent(600);
        moving(20);
        assertNull(result);
        assertTrue(seg.active());
    }

    @Test
    void handsDownBetweenWordsSplitsThem() {
        moving(20);
        absent(600); // 문장 끝(1초)보다 짧게 손을 내림
        assertEquals(1, wordsSeen.size()); // 300ms 에서 앞 단어가 닫힌다
        assertEquals(1000 + 19 * DT, wordsSeen.get(0).endMs()); // 손을 내리기 직전 프레임
        moving(20);
        absent(1100);
        assertEquals(2, result.size());
    }

    @Test
    void trackingBlipShorterThanWordGapKeepsOneWord() {
        moving(20);
        absent(200);
        moving(20);
        absent(1100);
        assertEquals(1, result.size());
    }

    @Test
    void ninthWordIsNotReachedBecauseEighthEndsSentence() {
        for (int w = 0; w < 9 && result == null; w++) {
            moving(12);
            for (int t = 0; t < 400 && result == null; t += DT) still((int) DT);
        }
        assertEquals(8, result.size());
        assertFalse(seg.active());
    }

    @Test
    void lateFrameIsDropped() {
        moving(20);
        assertNull(seg.push(new Segmenter.Frame(1000, true, new double[] {0.9, 0.5}, null, HIP)));
        still(400);
        assertEquals(19, wordsSeen.get(0).frames());
    }

    @Test
    void twoHandsUseAverageMovement() {
        // 한 손은 가만히, 다른 손은 0.006 씩: 평균 0.003 < 0.004 라 움직임이 아니다
        for (int i = 0; i < 20; i++, ts += DT)
            seg.push(new Segmenter.Frame(ts, true, new double[] {0.3, 0.5}, new double[] {0.5 + i * 0.006, 0.5}, HIP));
        assertFalse(seg.active());
    }
}
