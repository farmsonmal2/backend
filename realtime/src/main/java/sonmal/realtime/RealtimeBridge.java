package sonmal.realtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import sonmal.agent.AgentException;
import sonmal.agent.RealtimePort;

/** 에이전트 → 실시간 (명세서 4.9, 4.10, 4.12). */
@Component
class RealtimeBridge implements RealtimePort {
    private static final Logger log = LoggerFactory.getLogger(RealtimeBridge.class);
    private final GatewayHandler gateway;

    RealtimeBridge(GatewayHandler gateway) {
        this.gateway = gateway;
    }

    @Override
    public boolean push(String sessionId, String target, String type, JsonNode payload) {
        if (!(payload instanceof ObjectNode p)) throw new AgentException("BAD_REQUEST", "payload 는 객체여야 해요.", false);
        return gateway.push(sessionId, target, type, p);
    }

    /** 실시간 서버는 아직 Skill 을 캐시하지 않는다 (hello 때마다 에이전트에 묻는다). 인식기가 vocab 을 들고 있게 되면 여기서 다시 받는다. */
    @Override
    public void reloadSkill(String skillId, String version) {
        log.info("Skill {} {} 배포됨. 다음 연결·세션부터 새 버전", skillId, version);
    }

    // 4.10 Eval 용. 실시간의 문장 생성(7.2)·단어 인식(6.4)이 생기면 유현이 구현한다.
    @Override
    public JsonNode testTranslate(JsonNode req) {
        throw new UnsupportedOperationException("실시간 문장 생성이 아직 없어요 (4.10 test/translate)");
    }

    @Override
    public JsonNode testRecognize(JsonNode req) {
        throw new UnsupportedOperationException("실시간 단어 인식이 아직 없어요 (4.10 test/recognize)");
    }
}
