package sonmal.realtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import java.io.IOException;
import java.nio.file.Path;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import sonmal.agent.AgentException;
import sonmal.agent.RealtimePort;

/** 에이전트 → 실시간 (명세서 4.9, 4.10, 4.12). */
@Component
class RealtimeBridge implements RealtimePort {
    private static final Logger log = LoggerFactory.getLogger(RealtimeBridge.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private final GatewayHandler gateway;
    private final Path skillsDir;

    RealtimeBridge(GatewayHandler gateway, @Value("${sonmal.skills-dir:../skills}") String skillsDir) {
        this.gateway = gateway;
        this.skillsDir = Path.of(skillsDir).toAbsolutePath().normalize();
    }

    @Override
    public boolean push(String sessionId, String target, String type, JsonNode payload) {
        if (!(payload instanceof ObjectNode p)) throw new AgentException("BAD_REQUEST", "payload 는 객체여야 해요.", false);
        return gateway.push(sessionId, target, type, p);
    }

    /** 4.12 새 Skill 배포: 인식기가 들고 있는 어휘(modelIndex) 캐시를 비워 다음 단어부터 새 어휘로 대조한다. hello·문장 만들기는 매번 에이전트에 묻는다. */
    @Override
    public void reloadSkill(String skillId, String version) {
        gateway.forgetVocab(skillId);
        log.info("Skill {} {} 배포됨. 어휘는 다음 단어부터, Skill 정보는 다음 연결·세션부터 새 버전", skillId, version);
    }

    /** 4.10 test/translate: {skillId, glosses} → {text, llmMs, fallback}. 실제 7.2 문장 만들기 (vLLM + 검사, 실패하면 대체 자막). */
    @Override
    public JsonNode testTranslate(JsonNode req) {
        List<String> glosses = new ArrayList<>();
        req.path("glosses").forEach(g -> glosses.add(g.asText()));
        long t = System.nanoTime();
        LlmClient.Draft d = gateway.testTranslate(req.path("skillId").asText(), glosses);
        return JSON.createObjectNode().put("text", d.text()).put("llmMs", (System.nanoTime() - t) / 1_000_000).put("fallback", d.fallback());
    }

    @Override
    public boolean recognizerUp() { return gateway.recognizerUp(); }

    @Override
    public boolean sttUp() { return gateway.sttUp(); }

    /**
     * 4.10 test/recognize: {skillId, recordingPath} → {words, recognizeMs}. skills/{skillId}/{recordingPath} 의 녹화 파일을
     * 상담 때와 같은 구간 나누기(7.1) + 인식(6.4)으로 돌린다.
     */
    @Override
    public JsonNode testRecognize(JsonNode req) {
        String skillId = req.path("skillId").asText();
        String rel = Normalizer.normalize(req.path("recordingPath").asText(), Normalizer.Form.NFC); // macOS 파일 이름은 자모가 나뉘어 있을 수 있다
        Path dir = skillsDir.resolve(skillId).normalize(), file = dir.resolve(rel).normalize();
        if (skillId.isBlank() || rel.isBlank() || !dir.startsWith(skillsDir) || !file.startsWith(dir) || !rel.endsWith(".kp.json"))
            throw new AgentException("BAD_REQUEST", "recordingPath 는 Skill 폴더 안의 .kp.json 이어야 해요: " + rel, false);
        JsonNode rec;
        try {
            rec = JSON.readTree(file.toFile());
        } catch (IOException e) {
            throw new AgentException("BAD_REQUEST", "녹화 파일을 읽지 못했어요: " + rel, false);
        }
        long t = System.nanoTime();
        ArrayNode words;
        try {
            words = gateway.recognizeRecording(skillId, rec.path("frames"));
        } catch (IllegalArgumentException e) {
            throw new AgentException("BAD_REQUEST", rel + ": " + e.getMessage(), false);
        } catch (ai.onnxruntime.OrtException e) {
            throw new IllegalStateException("인식 실패: " + rel, e);
        }
        ObjectNode out = JSON.createObjectNode();
        out.set("words", words);
        return out.put("recognizeMs", (System.nanoTime() - t) / 1_000_000);
    }
}
