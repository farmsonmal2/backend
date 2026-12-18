package sonmal.realtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import sonmal.agent.AgentException;
import sonmal.agent.RealtimePort;

/** 에이전트 → 실시간 (명세서 4.9, 4.10, 4.12). */
@Component
class RealtimeBridge implements RealtimePort {
    private static final Logger log = LoggerFactory.getLogger(RealtimeBridge.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private final GatewayHandler gateway;

    RealtimeBridge(GatewayHandler gateway) {
        this.gateway = gateway;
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

    // ===== 여기부터 MOCK (유현이 실제 구현으로 바꿀 곳) =====
    // 바꾼 뒤에는 응답의 "mock": true 를 빼 주세요. 그 값이 있으면 관리 웹 Eval 점수에 mock 표시가 붙어요.

    /**
     * 4.10 test/recognize: {skillId, recordingPath} → {words, recognizeMs}.
     * TODO(유현): skills/{skillId}/{recordingPath} 의 .kp.json 을 읽어 7.1 구간 나누기 + 6.4 인식을 돌려 주세요.
     * 지금은 파일을 읽지 않고 이름 앞부분(장애인연금__P04__01.kp.json → 장애인연금)을 0.9점으로 인식한 것처럼 돌려줘요.
     */
    @Override
    public JsonNode testRecognize(JsonNode req) {
        String path = Normalizer.normalize(req.path("recordingPath").asText(), Normalizer.Form.NFC); // macOS 파일 이름은 자모가 나뉘어 있을 수 있다
        ObjectNode out = JSON.createObjectNode().put("recognizeMs", 0).put("mock", true);
        ObjectNode word = out.putArray("words").addObject().put("i", 0).put("startMs", 0).put("endMs", 1000);
        word.putArray("top3").addObject().put("gloss", path.substring(path.lastIndexOf('/') + 1).split("__")[0]).put("score", 0.9);
        return out;
    }
}
