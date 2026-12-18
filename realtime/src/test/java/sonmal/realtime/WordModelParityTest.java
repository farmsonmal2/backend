package sonmal.realtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** 전처리·모델 parity (parity/README.md): Python 이 만든 expected_input / expected_logits 와 같아야 한다. */
class WordModelParityTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final Path PARITY = Path.of("../parity"), MODEL = Path.of("../models/sign-word/v0");
    static WordModel model;

    @BeforeAll
    static void load() throws Exception { model = new WordModel(MODEL); }

    @AfterAll
    static void close() throws Exception { model.close(); }

    /** Python segment_frames: 첫 프레임 기준 [start, end] (양 끝 포함), captureTs 순. */
    static float[][] sampleInput() throws IOException {
        JsonNode rec = JSON.readTree(Files.readString(PARITY.resolve("sample.kp.json")));
        JsonNode seg = rec.get("segments").get(0);
        List<JsonNode> fr = new ArrayList<>();
        rec.get("frames").forEach(fr::add);
        fr.sort((a, b) -> Long.compare(a.get("captureTs").asLong(), b.get("captureTs").asLong()));
        long t0 = fr.get(0).get("captureTs").asLong();
        long s = seg.get("startMs").asLong(), e = seg.get("endMs").asLong();
        return Preprocess.tensor(fr.stream().filter(f -> {
            long t = f.get("captureTs").asLong() - t0;
            return s <= t && t <= e;
        }).toList());
    }

    @Test
    void preprocessMatchesPython() throws IOException {
        JsonNode want = JSON.readTree(Files.readString(PARITY.resolve("expected_input.json")));
        float[][] got = sampleInput();
        assertEquals(Preprocess.T, want.size());
        double worst = 0;
        for (int k = 0; k < Preprocess.T; k++)
            for (int f = 0; f < Preprocess.F; f++) worst = Math.max(worst, Math.abs(got[k][f] - want.get(k).get(f).asDouble()));
        assertTrue(worst < 1e-4, "max diff " + worst);
    }

    @Test
    void logitsAndTop3MatchPython() throws Exception {
        JsonNode want = JSON.readTree(Files.readString(PARITY.resolve("expected_logits.json")));
        float[] got = model.logits(sampleInput());
        assertEquals(want.size(), got.length);
        for (int i = 0; i < got.length; i++) assertEquals(want.get(i).asDouble(), got[i], 1e-4, "logit " + i);

        JsonNode top3 = JSON.readTree(Files.readString(PARITY.resolve("expected_top3.json"))).get("top3");
        var all = IntStream.range(0, model.labels.size()).boxed().collect(java.util.stream.Collectors.toSet());
        var mine = model.top3(got, all);
        for (int i = 0; i < 3; i++) {
            assertEquals(top3.get(i).get("index").asInt(), mine.get(i).index());
            assertEquals(top3.get(i).get("score").asDouble(), mine.get(i).score(), 1e-3);
        }
    }

    @Test
    void outOfVocabOutputsAreMasked() {
        var r = model.top3(new float[] {5, 1, 0, 3}, Set.of(1, 2));
        assertEquals(List.of(1, 2), r.stream().map(WordModel.Candidate::index).toList());
        assertEquals(1.0, r.get(0).score() + r.get(1).score(), 1e-9);
        assertTrue(model.top3(new float[] {5, 1, 0, 3}, Set.of()).isEmpty());
    }

    @Test
    void vocabCheck() throws IOException {
        assertNull(model.checkVocab(JSON.readTree("[{\"gloss\":\"장애인연금\",\"modelIndex\":0},{\"gloss\":\"신청\",\"modelIndex\":2}]")));
        assertTrue(model.checkVocab(JSON.readTree("[{\"gloss\":\"신청\",\"modelIndex\":0}]")).contains("labels.json"));
        assertTrue(model.checkVocab(JSON.readTree("[{\"gloss\":\"신청\",\"modelIndex\":9}]")).contains("range"));
        assertTrue(model.checkVocab(JSON.readTree("[{\"gloss\":\"신청\",\"modelIndex\":2},{\"gloss\":\"신청\",\"modelIndex\":2}]")).contains("two"));
    }

    @Test
    void labelsHashMismatchRefusesToLoad(@org.junit.jupiter.api.io.TempDir Path tmp) throws IOException {
        for (String f : List.of("model.onnx", "meta.json")) Files.copy(MODEL.resolve(f), tmp.resolve(f));
        Files.writeString(tmp.resolve("labels.json"), "[\"a\",\"b\",\"c\",\"d\"]");
        var e = assertThrows(IOException.class, () -> new WordModel(tmp));
        assertTrue(e.getMessage().startsWith("MODEL_VOCAB_MISMATCH"));
    }

    @Test
    void bundledSkillsMatchCurrentModel() throws Exception {
        try (var m = new WordModel(Path.of("../models/sign-word/v1"))) {
            for (String skill : new String[] {"welfare-center", "hospital"})
                assertEquals(null, m.checkVocab(sonmal.agent.skill.SkillFolder.read(Path.of("../skills", skill)).get("vocab")), skill);
        }
    }
}
