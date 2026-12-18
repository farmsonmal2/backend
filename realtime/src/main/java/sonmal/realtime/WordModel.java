package sonmal.realtime;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 수어 단어 모델 폴더 (model.onnx, labels.json, meta.json) 하나 (명세서 6.4). */
final class WordModel implements AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper();

    record Candidate(int index, String gloss, double score) {}

    final String version;
    final List<String> labels;
    private final OrtEnvironment env = OrtEnvironment.getEnvironment();
    private final OrtSession session;

    WordModel(Path dir) throws IOException, OrtException {
        byte[] labelBytes = Files.readAllBytes(dir.resolve("labels.json"));
        JsonNode meta = JSON.readTree(Files.readString(dir.resolve("meta.json")));
        String sha = sha256(labelBytes);
        if (!sha.equals(meta.path("labelsSha256").asText()))
            throw new IOException("MODEL_VOCAB_MISMATCH: labels.json SHA-256 " + sha + " != meta.json labelsSha256 in " + dir);
        if (meta.path("T").asInt() != Preprocess.T || meta.path("F").asInt() != Preprocess.F)
            throw new IOException("model " + dir + " expects T/F " + meta.path("T") + "/" + meta.path("F"));
        version = meta.path("version").asText();
        labels = List.of(JSON.readValue(labelBytes, String[].class));
        session = env.createSession(dir.resolve("model.onnx").toString(), new OrtSession.SessionOptions());
    }

    /** [48][323] → logits [V] (softmax 전). */
    float[] logits(float[][] kp) throws OrtException {
        try (var in = OnnxTensor.createTensor(env, new float[][][] {kp}); var res = session.run(Map.of("kp", in))) {
            return ((float[][]) res.get(0).getValue())[0];
        }
    }

    /**
     * 명세서 6.4 modelIndex 대조 2·3번. 문제가 없으면 null, 있으면 이유.
     * 1번(labelsSha256)은 생성자에서 확인한다.
     */
    String checkVocab(JsonNode vocab) {
        Set<Integer> used = new HashSet<>();
        for (JsonNode w : vocab) {
            if (!w.has("modelIndex")) continue; // 공무원→농인 단어 (신분증 등)는 모델 출력이 아니다
            int i = w.path("modelIndex").asInt(-1);
            String gloss = w.path("gloss").asText();
            if (i < 0 || i >= labels.size()) return "modelIndex " + i + " (" + gloss + ") out of labels.json range";
            if (!labels.get(i).equals(gloss)) return "modelIndex " + i + " is " + labels.get(i) + " in labels.json, vocab says " + gloss;
            if (!used.add(i)) return "modelIndex " + i + " used by two glosses";
        }
        return null;
    }

    /** Skill 어휘(allowed 의 modelIndex)에 없는 출력을 음의 무한대로 막고 softmax 후 top3 (명세서 6.4 후처리). */
    List<Candidate> top3(float[] logits, Set<Integer> allowed) {
        double max = Double.NEGATIVE_INFINITY;
        for (int i : allowed) if (i < logits.length) max = Math.max(max, logits[i]);
        List<Candidate> all = new ArrayList<>();
        if (max == Double.NEGATIVE_INFINITY) return all;
        double sum = 0;
        for (int i : allowed) if (i < logits.length) sum += Math.exp(logits[i] - max);
        for (int i : allowed) if (i < logits.length) all.add(new Candidate(i, labels.get(i), Math.exp(logits[i] - max) / sum));
        all.sort((a, b) -> Double.compare(b.score(), a.score()));
        return all.subList(0, Math.min(3, all.size()));
    }

    @Override
    public void close() throws OrtException { session.close(); }

    private static String sha256(byte[] b) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
