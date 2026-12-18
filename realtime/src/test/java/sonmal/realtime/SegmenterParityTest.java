package sonmal.realtime;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.StreamSupport;
import org.junit.jupiter.api.Test;

/** segmenter-parity (명세서 6.3 v1.1): 같은 녹화 파일에서 Python 분할기(parity/segmenter_expected.json)와 구간이 같아야 한다. */
class SegmenterParityTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final Path PARITY = Path.of("../parity");

    @Test
    void matchesPythonSegmenter() throws IOException {
        JsonNode files = JSON.readTree(Files.readString(PARITY.resolve("segmenter_expected.json"))).get("files");
        assertEquals(5, files.size());
        for (JsonNode f : files) {
            JsonNode rec = JSON.readTree(Files.readString(PARITY.resolve(f.get("file").asText())));
            assertEquals(f.get("segments").toString(), JSON.writeValueAsString(run(rec)), f.get("file").asText());
        }
    }

    /** Python segment_recording 과 같은 모양: startMs/endMs 는 첫 프레임 기준, sentence 는 단어가 있었던 문장 번호. */
    static List<JsonNode> run(JsonNode rec) {
        List<JsonNode> frames = new ArrayList<>(StreamSupport.stream(rec.get("frames").spliterator(), false).toList());
        frames.sort((a, b) -> Long.compare(a.get("captureTs").asLong(), b.get("captureTs").asLong()));
        long t0 = frames.get(0).get("captureTs").asLong();
        var seg = new Segmenter();
        List<JsonNode> out = new ArrayList<>();
        int[] sentence = {0};
        java.util.function.Consumer<Segmenter.Step> take = st -> {
            if (st == null) return;
            if (st.word() != null)
                out.add(JSON.createObjectNode().put("startMs", st.word().startMs() - t0).put("endMs", st.word().endMs() - t0)
                        .put("nFrames", st.word().frames()).put("sentence", sentence[0]));
            if (st.sentence() != null && !st.sentence().isEmpty()) sentence[0]++;
        };
        for (JsonNode p : frames) {
            JsonNode pose = p.get("pose");
            double hipY = Math.max(pose.get(23 * 3 + 1).asDouble(), pose.get(24 * 3 + 1).asDouble());
            take.accept(seg.push(new Segmenter.Frame(p.get("captureTs").asLong(), p.path("handsVisible").asBoolean(),
                    wrist(p.get("lh")), wrist(p.get("rh")), hipY)));
        }
        take.accept(seg.flush());
        return out;
    }

    static double[] wrist(JsonNode hand) { return hand == null ? null : new double[] {hand.get(0).asDouble(), hand.get(1).asDouble()}; }
}
