package sonmal.agent.docs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/** 실제 bge-m3. 모델이 없으면(scripts/fetch-embedding.sh 를 안 돌림) 건너뛴다. */
class OnnxEmbedderTest {
    static final String DIR = "../models/embedding/bge-m3";

    static double cos(float[] a, float[] b) {
        double s = 0;
        for (int i = 0; i < a.length; i++) s += a[i] * b[i];
        return s;
    }

    @Test
    void koreanMeaningIsCloser() throws Exception {
        assumeTrue(Files.exists(Path.of(DIR, "model.onnx")), "임베딩 모델 없음: sh scripts/fetch-embedding.sh");
        try (var e = new OnnxEmbedder(DIR)) {
            float[] q = e.embed("신청할 때 뭘 가져가야 해요?");
            float[] docs = e.embed("구비서류\n- 신분증\n- 통장 사본 (본인 명의)");
            float[] how = e.embed("지원 대상\n만 18세 이상 중증장애인");
            assertEquals(Embedder.DIM, q.length);
            assertEquals(1.0, cos(q, q), 1e-3, "단위 벡터");
            assertTrue(cos(q, docs) > cos(q, how), "서류 질문은 구비서류 조각에 더 가깝다: " + cos(q, docs) + " vs " + cos(q, how));
        }
    }
}
