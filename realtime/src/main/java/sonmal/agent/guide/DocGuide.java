package sonmal.agent.guide;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import sonmal.agent.AgentException;
import sonmal.agent.RealtimePort;
import sonmal.agent.docs.DocIndex;
import sonmal.agent.tools.ToolGateway;
import sonmal.agent.tools.WelfareTools;

/** doc-guide (명세서 12.4): 상담 의도 → 복지 조회 → 문서 검색 → doc.cards push. 서류 이름은 찾은 글자 그대로 쓴다. */
@Component
public class DocGuide {
    private static final Logger log = LoggerFactory.getLogger(DocGuide.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern BULLET = Pattern.compile("(?m)^- (.+?)(?: \\((.+)\\))?\\s*$"); // "- 통장 사본 (본인 명의)"

    private final ToolGateway gateway;
    private final WelfareTools welfare;
    private final DocIndex docs;
    private final ObjectProvider<RealtimePort> realtime; // 게이트웨이 → 에이전트 → 게이트웨이 순환을 끊는다

    DocGuide(ToolGateway gateway, WelfareTools welfare, DocIndex docs, ObjectProvider<RealtimePort> realtime) {
        this.gateway = gateway;
        this.welfare = welfare;
        this.docs = docs;
        this.realtime = realtime;
    }

    /** @return 보낸 doc.cards payload (상담일지에 남긴다) */
    public ObjectNode guide(String sessionId, String turnId, JsonNode skill, JsonNode intent) {
        ObjectNode payload = JSON.createObjectNode().put("turnId", turnId);
        payload.putObject("intent").put("code", intent.get("code").asText()).put("label", intent.get("label").asText());
        ArrayNode cards = JSON.createArrayNode();
        boolean cached = false;

        if (intent.has("welfareQuery")) {
            String query = intent.get("welfareQuery").asText();
            JsonNode found = tool(sessionId, skill, "welfare.search", JSON.createObjectNode().put("query", query).put("size", 10), () -> welfare.search(query, 10));
            // 이름이 똑같은 서비스만 쓴다. 비슷한 이름을 고르면 다른 급여를 안내할 수 있다
            for (JsonNode s : found.path("items")) {
                if (!s.get("name").asText().equals(query)) continue;
                String id = s.get("serviceId").asText();
                payload.putObject("service").put("serviceId", id).put("name", query);
                JsonNode d = tool(sessionId, skill, "welfare.detail", JSON.createObjectNode().put("serviceId", id), () -> welfare.detail(id));
                d.path("documents").forEach(n -> cards.addObject().put("name", n.asText()).put("source", "welfare_api").put("sourceRef", id));
                cached = found.path("cached").asBoolean() || d.path("cached").asBoolean();
                break;
            }
        }
        if (cards.isEmpty() && intent.has("docsRef")) fromDocs(sessionId, skill, intent, cards);
        payload.set("cards", cards);
        payload.put("cached", cached);
        realtime.getObject().push(sessionId, "officer", "doc.cards", payload);
        return payload;
    }

    private void fromDocs(String sessionId, JsonNode skill, JsonNode intent, ArrayNode cards) {
        String ref = intent.get("docsRef").asText(), query = intent.get("label").asText() + " 구비서류";
        JsonNode found = tool(sessionId, skill, "docs.search", JSON.createObjectNode().put("query", query).put("topK", 10), () -> {
            ObjectNode r = JSON.createObjectNode();
            r.set("items", JSON.valueToTree(docs.search(skill.get("skillId").asText(), skill.get("version").asText(), query, 10)));
            return r;
        });
        // 이 의도의 문서에서 가장 가까운, 목록("- ")이 있는 조각
        for (JsonNode c : found.path("items")) {
            if (!c.get("path").asText().equals(ref)) continue;
            Matcher m = BULLET.matcher(c.get("text").asText());
            while (m.find()) {
                ObjectNode card = cards.addObject().put("name", m.group(1));
                if (m.group(2) != null) card.put("note", m.group(2));
                card.put("source", "skill_doc").put("sourceRef", ref + "#" + c.get("heading").asText());
            }
            if (!cards.isEmpty()) return;
        }
    }

    /** 막힌 도구나 조회 실패는 빈 결과로 넘어간다. 통역과 나머지 단계는 계속된다. */
    private JsonNode tool(String sessionId, JsonNode skill, String name, JsonNode args, Supplier<JsonNode> work) {
        try {
            return gateway.call(sessionId, skill, name, args, work);
        } catch (AgentException e) {
            log.info("{} {}: {}", sessionId, name, e.getMessage());
        } catch (RuntimeException e) {
            log.warn("{} {} 실패: {}", sessionId, name, e.toString());
        }
        return JSON.createObjectNode();
    }
}
