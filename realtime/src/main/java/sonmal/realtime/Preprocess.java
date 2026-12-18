package sonmal.realtime;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;

/**
 * 단어 구간 프레임 → 모델 입력 [48][323] (명세서 v1.1 6.4).
 * 학습용 ml/sign-word/sonmal_kp/preprocess.py 와 값이 같아야 한다 (PreprocessParityTest, 오차 &lt; 1e-4).
 * 특징 순서: lh 63 | rh 63 | pose 75 | face 120 | 왼손 있음 | 오른손 있음.
 */
final class Preprocess {
    static final int T = 48, F = 323;
    private static final int LH = 0, RH = 63, POSE = 126, FACE = 201, L_FLAG = 321, R_FLAG = 322;

    private Preprocess() {}

    /** captureTs 순으로 정렬된 kp.frame payload 목록 → [48][323]. 0개면 0, 1개면 복사. */
    static float[][] tensor(List<JsonNode> frames) {
        int n = frames.size();
        float[][] out = new float[T][F];
        if (n == 0) return out;
        double[][] v = new double[n][];
        for (int i = 0; i < n; i++) v[i] = frameVector(frames.get(i));
        if (n == 1) {
            for (int k = 0; k < T; k++) for (int j = 0; j < F; j++) out[k][j] = (float) v[0][j];
            return out;
        }
        // 첫~마지막 프레임 captureTs 사이를 같은 시간 간격 48점, 앞뒤 프레임을 시간 비율로 선형 보간 (플래그·0 칸 포함)
        long t0 = frames.get(0).get("captureTs").asLong();
        double[] src = new double[n];
        for (int i = 0; i < n; i++) src[i] = frames.get(i).get("captureTs").asLong() - t0;
        double dur = src[n - 1];
        int j = 0;
        for (int k = 0; k < T; k++) {
            double p = dur * k / (T - 1);
            while (j < n - 2 && src[j + 1] <= p) j++;
            double span = src[j + 1] - src[j];
            double w = span <= 0 ? 0 : Math.min(Math.max((p - src[j]) / span, 0), 1);
            for (int f = 0; f < F; f++) out[k][f] = (float) ((1 - w) * v[j][f] + w * v[j + 1][f]);
        }
        return out;
    }

    /** x, y 는 픽셀로 바꿔 어깨 중점 원점·어깨 너비로 나눔 (너비 &lt; 1e-6 이면 1). z 는 손·얼굴 그대로, pose 는 0. */
    static double[] frameVector(JsonNode fr) {
        double W = fr.get("frameW").asDouble(), H = fr.get("frameH").asDouble();
        JsonNode pose = fr.get("pose");
        double lsx = pose.get(33).asDouble() * W, lsy = pose.get(34).asDouble() * H; // pose 11
        double rsx = pose.get(36).asDouble() * W, rsy = pose.get(37).asDouble() * H; // pose 12
        double ox = (lsx + rsx) / 2, oy = (lsy + rsy) / 2;
        double scale = Math.hypot(lsx - rsx, lsy - rsy);
        if (scale < 1e-6) scale = 1;
        double[] v = new double[F];
        put(v, POSE, pose, W, H, ox, oy, scale, false);
        if (fr.hasNonNull("lh")) { put(v, LH, fr.get("lh"), W, H, ox, oy, scale, true); v[L_FLAG] = 1; }
        if (fr.hasNonNull("rh")) { put(v, RH, fr.get("rh"), W, H, ox, oy, scale, true); v[R_FLAG] = 1; }
        if (fr.hasNonNull("face")) put(v, FACE, fr.get("face"), W, H, ox, oy, scale, true);
        return v;
    }

    private static void put(double[] v, int at, JsonNode a, double W, double H, double ox, double oy, double scale, boolean keepZ) {
        for (int i = 0; i + 2 < a.size(); i += 3) {
            v[at + i] = (a.get(i).asDouble() * W - ox) / scale;
            v[at + i + 1] = (a.get(i + 1).asDouble() * H - oy) / scale;
            v[at + i + 2] = keepZ ? a.get(i + 2).asDouble() : 0;
        }
    }
}
