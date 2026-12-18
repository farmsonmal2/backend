package sonmal.agent.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;
import sonmal.agent.AgentException;
import sonmal.agent.docs.DocIndex;
import sonmal.agent.skill.SkillStore;
import sonmal.agent.tools.ToolGateway;
import sonmal.agent.tools.WelfareTools;

/**
 * 명세서 8.6 도구를 MCP 로 연다 (POST /mcp). 부르는 쪽은 X-Skill-Id 헤더로 어느 Skill 인지 밝히고,
 * 상담 중 호출과 똑같이 ToolGateway 의 권한 검사와 감사 로그를 지난다.
 */
@Component
class McpTools {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final ToolGateway gateway;
    private final WelfareTools welfare;
    private final DocIndex docs;
    private final SkillStore skills;
    private final HttpServletRequest request; // 지금 요청을 가리키는 프록시

    McpTools(ToolGateway gateway, WelfareTools welfare, DocIndex docs, SkillStore skills, HttpServletRequest request) {
        this.gateway = gateway;
        this.welfare = welfare;
        this.docs = docs;
        this.skills = skills;
        this.request = request;
    }

    @Tool(name = "welfare.search", description = "중앙부처 복지서비스를 이름이나 키워드로 검색한다. 자세한 내용은 serviceId 로 welfare.detail 을 부른다.")
    JsonNode welfareSearch(@ToolParam(description = "검색어. 예: 장애인연금") String query,
                           @ToolParam(required = false, description = "가져올 개수 1~100, 기본 10") Integer size) {
        String q = required(query, "query");
        int n = range(size, 10, 100, "size");
        return gateway.call(null, skill(), "welfare.search", JSON.createObjectNode().put("query", q).put("size", n), () -> welfare.search(q, n));
    }

    @Tool(name = "welfare.detail", description = "복지서비스 하나의 지원 대상과 신청 방법을 조회한다. documents 가 비어 있으면 docs.search 로 서류를 찾는다.")
    JsonNode welfareDetail(@ToolParam(description = "welfare.search 결과의 serviceId. 예: WLF00003249") String serviceId) {
        String id = required(serviceId, "serviceId");
        return gateway.call(null, skill(), "welfare.detail", JSON.createObjectNode().put("serviceId", id), () -> welfare.detail(id));
    }

    @Tool(name = "docs.search", description = "Skill 참고 문서(구비서류, 신청 절차 등)에서 질문과 가까운 조각을 찾는다.")
    JsonNode docsSearch(@ToolParam(description = "X-Skill-Id 헤더와 같은 Skill. 예: welfare-center") String skillId,
                        @ToolParam(description = "찾을 내용. 예: 장애인연금 구비서류") String query,
                        @ToolParam(required = false, description = "가져올 개수 1~50, 기본 5") Integer topK) {
        JsonNode skill = skill();
        if (!skill.get("skillId").asText().equals(skillId)) throw new AgentException("TOOL_NOT_ALLOWED", "다른 Skill 의 문서는 볼 수 없어요.", false);
        String q = required(query, "query");
        int n = range(topK, 5, 50, "topK");
        return gateway.call(null, skill, "docs.search", JSON.createObjectNode().put("query", q).put("topK", n), () -> {
            ObjectNode r = JSON.createObjectNode();
            r.set("items", JSON.valueToTree(docs.search(skillId, skill.get("version").asText(), q, n)));
            return r;
        });
    }

    private JsonNode skill() {
        String id = required(request.getHeader("X-Skill-Id"), "X-Skill-Id 헤더");
        return skills.deployed(id).orElseThrow(() -> bad("배포된 Skill 이 없어요: " + id));
    }

    private static String required(String v, String name) {
        if (v == null || v.isBlank()) throw bad(name + " 가 필요해요.");
        return v;
    }

    private static int range(Integer v, int fallback, int max, String name) {
        if (v == null) return fallback;
        if (v < 1 || v > max) throw bad(name + " 는 1~" + max + " 이에요.");
        return v;
    }

    private static AgentException bad(String message) {
        return new AgentException("BAD_REQUEST", message, false);
    }
}
