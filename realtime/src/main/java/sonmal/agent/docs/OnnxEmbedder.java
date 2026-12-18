package sonmal.agent.docs;

import ai.djl.huggingface.tokenizers.Encoding;
import ai.djl.huggingface.tokenizers.HuggingFaceTokenizer;
import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * bge-m3 dense 임베딩을 앱 안에서 ONNX 로 계산한다 (CLS 토큰 → L2 정규화).
 * 모델은 scripts/fetch-embedding.sh 로 받는다. 처음 쓸 때 연다 (약 0.6GB).
 */
@Component
public class OnnxEmbedder implements Embedder, AutoCloseable {
    private final Path dir;
    private OrtEnvironment env;
    private OrtSession session;
    private HuggingFaceTokenizer tokenizer;

    public OnnxEmbedder(@Value("${sonmal.embedding-dir:../models/embedding/bge-m3}") String dir) {
        this.dir = Path.of(dir);
    }

    @Override
    public synchronized float[] embed(String text) {
        try {
            open();
            Encoding enc = tokenizer.encode(text);
            try (var ids = OnnxTensor.createTensor(env, new long[][] {enc.getIds()});
                 var mask = OnnxTensor.createTensor(env, new long[][] {enc.getAttentionMask()});
                 var out = session.run(Map.of("input_ids", ids, "attention_mask", mask))) {
                float[] cls = ((float[][][]) out.get(0).getValue())[0][0];
                double norm = 0;
                for (float v : cls) norm += v * v;
                norm = Math.sqrt(norm);
                for (int i = 0; i < cls.length; i++) cls[i] /= (float) norm;
                return cls;
            }
        } catch (OrtException | IOException e) {
            throw new IllegalStateException("임베딩 실패: " + e.getMessage(), e);
        }
    }

    private void open() throws OrtException, IOException {
        if (session != null) return;
        Path model = dir.resolve("model.onnx"), tok = dir.resolve("tokenizer.json");
        if (!Files.exists(model) || !Files.exists(tok))
            throw new IllegalStateException("임베딩 모델이 없어요: " + dir.toAbsolutePath() + " — 저장소 루트에서 sh scripts/fetch-embedding.sh 를 실행하세요");
        env = OrtEnvironment.getEnvironment();
        session = env.createSession(model.toString(), new OrtSession.SessionOptions());
        tokenizer = HuggingFaceTokenizer.builder().optTokenizerPath(tok).optMaxLength(512).optTruncation(true).build();
    }

    @Override
    public synchronized void close() throws OrtException {
        if (session != null) session.close();
        if (tokenizer != null) tokenizer.close();
    }
}
