package sonmal.realtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class SegmenterTest {
    static final long DT = 33; // 30fps
    final Segmenter seg = new Segmenter();
    long ts = 1000;
    double x = 0.3;
    List<Segmenter.Word> result;

    void push(boolean hands, boolean low, double dx) {
        x += dx;
        var r = seg.push(new Segmenter.Frame(ts, hands, hands ? new double[] {x, 0.5} : null, null, low));
        if (r != null) result = r; // 문장이 끝난 프레임에서만 non-null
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
        absent(1100);
        assertEquals(2, result.size());
        assertTrue(result.get(0).endMs() < result.get(1).startMs());
        assertEquals(20, result.get(0).frames());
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
    void briefDropoutDoesNotEndSentence() {
        moving(20);
        absent(600);
        moving(20);
        assertNull(result);
        assertTrue(seg.active());
    }

    @Test
    void ninthWordIsNotReachedBecauseEighthEndsSentence() {
        List<Segmenter.Word> done = null;
        for (int w = 0; w < 9 && done == null; w++) {
            moving(12);
            for (int t = 0; t < 400; t += DT) {
                still((int) DT);
                if (result != null) done = result;
            }
        }
        assertEquals(8, done.size());
        assertFalse(seg.active());
    }
}
