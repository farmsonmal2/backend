package sonmal.agent.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.MissingNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import sonmal.agent.AgentException;
import sonmal.agent.Masking;

/**
 * 모든 도구 호출이 지나는 곳 (명세서 8.4). Skill tools.yaml(관리 웹에서 바꿨으면 그 값)에 없으면 막고, 세션당 호출 횟수를 세고,
 * 허용·거부 모두 audit_log 에 남긴다. 인자는 가린 뒤 남긴다.
 */
@Component
public class ToolGateway {
    private static final ObjectMapper JSON = new ObjectMapper();
    /** 있는 도구 전부와 관리 웹에 보여 줄 설명 (5.8). */
    public static final Map<String, String> TOOLS = new TreeMap<>(Map.of(
            "welfare.search", "복지서비스 검색", "welfare.detail", "복지서비스 상세 조회", "docs.search", "참고 문서 검색"));
    private final JdbcClient db;
    private final Map<String, AtomicInteger> calls = new ConcurrentHashMap<>(); // "sessionId|tool" → 횟수

    ToolGateway(JdbcClient db) {
        this.db = db;
    }

    /**
     * @param sessionId 상담 중이 아닌 MCP 호출이면 null
     * @param skill Skill 버전 content
     * @param work  실제 호출. 결과에 items 배열이 있으면 그 길이가 resultCount
     */
    public JsonNode call(String sessionId, JsonNode skill, String tool, JsonNode args, Supplier<JsonNode> work) {
        String skillId = skill.get("skillId").asText();
        JsonNode rule = rule(skill, tool); // 관리 웹에서만 허용한 도구는 규칙이 없어 횟수 제한도 없다
        if (!allowed(skill, tool)) {
            audit(sessionId, skillId, tool, false, args, 0, 0, "not_allowed");
            throw new AgentException("TOOL_NOT_ALLOWED", skillId + " 에서 " + tool + " 은 쓸 수 없어요.", false);
        }
        // shortcut: 상담 밖(MCP) 호출은 횟수를 세지 않는다. 키를 외부에 나눠 주면 복지 API 하루 한도를 지킬 제한을 넣는다.
        int n = sessionId == null ? 0 : calls.computeIfAbsent(sessionId + "|" + tool, k -> new AtomicInteger()).incrementAndGet();
        if (n > rule.path("maxCallsPerSession").asInt(Integer.MAX_VALUE)) {
            audit(sessionId, skillId, tool, false, args, 0, 0, "max_calls");
            throw new AgentException("TOOL_NOT_ALLOWED", tool + " 호출 횟수를 넘었어요 (세션당 " + rule.get("maxCallsPerSession").asInt() + "번).", false);
        }
        long t0 = System.currentTimeMillis();
        JsonNode result = work.get();
        int count = result.has("items") ? result.get("items").size() : 1;
        audit(sessionId, skillId, tool, true, args, System.currentTimeMillis() - t0, count, null);
        return result;
    }

    /** 관리 웹에서 바꾼 값이 먼저, 없으면 tools.yaml. */
    public boolean allowed(JsonNode skill, String tool) {
        return db.sql("SELECT allowed FROM tool_override WHERE skill_id = ? AND tool = ?").params(skill.get("skillId").asText(), tool)
                .query(Boolean.class).optional().orElseGet(() -> !rule(skill, tool).isMissingNode());
    }

    private static JsonNode rule(JsonNode skill, String tool) {
        for (JsonNode a : skill.at("/tools/allow")) if (a.path("tool").asText().equals(tool)) return a;
        return MissingNode.getInstance();
    }

    /** 상담이 끝나면 호출 횟수를 비운다. */
    public void forget(String sessionId) {
        calls.keySet().removeIf(k -> k.startsWith(sessionId + "|"));
    }

    private void audit(String sessionId, String skillId, String tool, boolean allowed, JsonNode args, long ms, int count, String reason) {
        ObjectNode d = JSON.createObjectNode().put("args", Masking.mask(args.toString())).put("durationMs", ms).put("resultCount", count);
        if (reason != null) d.put("reason", reason);
        db.sql("INSERT INTO audit_log (actor, action, session_id, skill_id, allowed, detail) VALUES (?, ?, ?, ?, ?, ?::jsonb)")
                .params(sessionId == null ? "mcp" : "agent", "tool:" + tool, sessionId, skillId, allowed, d.toString()).update();
    }
}
