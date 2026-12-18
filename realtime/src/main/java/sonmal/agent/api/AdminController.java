package sonmal.agent.api;

import static sonmal.agent.api.JournalController.SEOUL;
import static sonmal.agent.api.JournalController.iso;
import static sonmal.agent.api.JournalController.json;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import sonmal.agent.AgentException;
import sonmal.agent.Masking;
import sonmal.agent.eval.EvalRunner;
import sonmal.agent.feedback.FeedbackService;
import sonmal.agent.skill.SkillStore;
import sonmal.agent.tools.ToolGateway;

/** 관리 웹 API (명세서 5.3~5.8). 로그인 빼고는 AdminAuth 가 먼저 JWT 를 검사한다. */
@RestController
@RequestMapping("/api/admin")
class AdminController {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final JdbcClient db;
    private final AdminAuth auth;
    private final SkillStore skills;
    private final ToolGateway tools;
    private final EvalRunner eval;
    private final FeedbackService feedback;

    AdminController(JdbcClient db, AdminAuth auth, SkillStore skills, ToolGateway tools, EvalRunner eval, FeedbackService feedback) {
        this.feedback = feedback;
        this.eval = eval;
        this.db = db;
        this.auth = auth;
        this.skills = skills;
        this.tools = tools;
    }

    /** 5.3 */
    @PostMapping("/login")
    JsonNode login(@RequestBody JsonNode req, HttpServletRequest http) {
        return JSON.createObjectNode().put("accessToken", auth.login(req.path("username").asText(), req.path("password").asText(), http.getRemoteAddr()))
                .put("expiresIn", AdminAuth.EXPIRES_IN);
    }

    /** 5.4 Skill 마다 가장 최근 버전 한 줄 (SkillStore.latestVersion 과 같은 기준). */
    @GetMapping("/skills")
    JsonNode skills(@RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size) {
        return page("""
                SELECT s.skill_id, s.name, v.version, v.status, e.run_id, e.status AS eval_status, e.metrics, e.finished_at,
                       ARRAY(SELECT counter_id FROM counter c WHERE c.skill_id = s.skill_id AND c.active ORDER BY counter_id) AS counters
                FROM skill s
                JOIN LATERAL (SELECT version, status FROM skill_version v WHERE v.skill_id = s.skill_id AND\s""" + SkillStore.VISIBLE + """
                 ORDER BY created_at DESC LIMIT 1) v ON true
                LEFT JOIN LATERAL (SELECT * FROM eval_run e WHERE e.skill_id = s.skill_id AND e.version = v.version AND e.finished_at IS NOT NULL
                                   ORDER BY e.finished_at DESC LIMIT 1) e ON true""", "s.skill_id", Map.of(), page, size, (rs, n) -> {
            ObjectNode o = JSON.createObjectNode().put("skillId", rs.getString("skill_id")).put("name", rs.getString("name"))
                    .put("version", rs.getString("version")).put("deployState", rs.getString("status"));
            o.set("counters", JSON.valueToTree(rs.getArray("counters").getArray()));
            if (rs.getString("run_id") != null) {
                ObjectNode e = o.putObject("lastEval").put("runId", rs.getString("run_id")).put("passed", rs.getString("eval_status").equals("passed"));
                if (rs.getString("metrics") != null) {
                    JsonNode m = json(rs.getString("metrics"));
                    for (String k : List.of("accuracy", "highRiskRecall", "fallbackCases", "mock")) if (m.has(k)) e.set(k, m.get(k));
                }
                e.put("finishedAt", iso(rs, "finished_at"));
            }
            return o;
        });
    }

    /** 5.5 */
    @PostMapping("/skills/{skillId}/eval-runs")
    @ResponseStatus(HttpStatus.ACCEPTED)
    JsonNode startEval(@PathVariable String skillId) {
        return JSON.createObjectNode().put("runId", eval.start(skillId)).put("status", "running");
    }

    /** 5.6 */
    @PostMapping("/skills/{skillId}/deploy")
    JsonNode deploy(@PathVariable String skillId, @RequestBody JsonNode req) {
        return eval.deploy(skillId, req.path("runId").asText());
    }

    /** 12.6 이전 버전으로 되돌리기. 본문 {version}. 명세서에 주소가 없어 새로 정했다. */
    @PostMapping("/skills/{skillId}/rollback")
    JsonNode rollback(@PathVariable String skillId, @RequestBody JsonNode req) {
        return eval.rollback(skillId, req.path("version").asText());
    }

    /** 5.5 Eval 결과 */
    @GetMapping("/eval-runs/{runId}")
    JsonNode evalRun(@PathVariable String runId) {
        return db.sql("SELECT run_id, skill_id, version, status, metrics, failures FROM eval_run WHERE run_id = ?").param(runId).query((rs, n) -> {
            ObjectNode o = JSON.createObjectNode().put("runId", rs.getString("run_id")).put("skillId", rs.getString("skill_id"))
                    .put("version", rs.getString("version")).put("status", rs.getString("status"));
            o.putObject("criteria").put("accuracyMin", EvalRunner.ACCURACY_MIN).put("highRiskRecallMin", EvalRunner.HIGH_RISK_RECALL_MIN);
            for (String k : List.of("metrics", "failures")) if (rs.getString(k) != null) o.set(k, json(rs.getString(k)));
            return o;
        }).optional().orElseThrow(() -> bad("없는 Eval 실행이에요: " + runId));
    }

    /** 5.7 결과가 나온 되묻기만. from, to 는 그날을 포함한다 (한국 시간). */
    @GetMapping("/confirmations")
    JsonNode confirmations(@RequestParam(required = false) String skillId, @RequestParam(required = false) String outcome,
                           @RequestParam(required = false) Boolean needsReview, @RequestParam(required = false) LocalDate from,
                           @RequestParam(required = false) LocalDate to,
                           @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size) {
        var where = new StringBuilder("c.outcome IS NOT NULL");
        Map<String, Object> params = new HashMap<>();
        filter(where, params, "s.skill_id = :skillId", "skillId", skillId);
        filter(where, params, "c.outcome = :outcome", "outcome", outcome);
        filter(where, params, "c.needs_review = :needsReview", "needsReview", needsReview);
        filter(where, params, "c.created_at >= :from", "from", from == null ? null : startOf(from));
        filter(where, params, "c.created_at < :to", "to", to == null ? null : startOf(to.plusDays(1)));
        return page("""
                SELECT c.confirm_id, c.session_id, s.skill_id, c.created_at, c.items, c.picks, c.outcome, c.responded_ms, c.needs_review
                FROM confirmation c JOIN session s USING (session_id) WHERE\s""" + where, "c.created_at DESC, c.session_id, c.confirm_id", params, page, size, (rs, n) -> {
            ObjectNode o = JSON.createObjectNode().put("confirmId", rs.getString("confirm_id")).put("sessionId", rs.getString("session_id"))
                    .put("skillId", rs.getString("skill_id")).put("at", iso(rs, "created_at"));
            var items = o.putArray("items");
            for (JsonNode it : json(rs.getString("items"))) {
                ObjectNode i = items.addObject().put("reason", it.path("reason").asText());
                if (it.has("highRiskType")) i.put("highRiskType", it.get("highRiskType").asText());
                i.set("candidates", glosses(it.path("candidates")));
            }
            o.set("picked", glosses(json(rs.getString("picks"))));
            o.put("outcome", rs.getString("outcome"));
            if (rs.getObject("responded_ms") != null) o.put("respondedMs", rs.getInt("responded_ms"));
            return o.put("needsReview", rs.getBoolean("needs_review"));
        });
    }

    private static final String PATCH = """
            SELECT p.*, f.text AS feedback_text, e.status AS eval_status, e.metrics FROM patch p
            LEFT JOIN feedback f USING (feedback_id) LEFT JOIN eval_run e ON e.run_id = p.eval_run_id WHERE\s""";
    private static final RowMapper<ObjectNode> PATCH_ROW = (rs, n) -> {
        ObjectNode o = JSON.createObjectNode().put("patchId", rs.getString("patch_id")).put("skillId", rs.getString("skill_id"))
                .put("baseVersion", rs.getString("base_version")).put("fromFeedback", rs.getString("feedback_id"))
                .put("feedbackText", rs.getString("feedback_text")).put("createdAt", iso(rs, "created_at")).put("status", rs.getString("status"));
        o.set("changes", json(rs.getString("changes")));
        o.set("evalCases", json(rs.getString("eval_cases")));
        if (rs.getString("eval_run_id") != null) {
            ObjectNode e = o.putObject("evalRun").put("runId", rs.getString("eval_run_id")).put("status", rs.getString("eval_status"));
            if (rs.getString("metrics") != null) {
                JsonNode m = json(rs.getString("metrics"));
                for (String k : List.of("accuracy", "highRiskRecall", "fallbackCases", "mock")) if (m.has(k)) e.set(k, m.get(k));
            }
        }
        o.set("needs", json(rs.getString("needs")));
        o.set("review", json(rs.getString("review")));
        if (rs.getString("new_version") != null) o.put("newVersion", rs.getString("new_version"));
        return o;
    };

    /** 12.6 최근 것부터 */
    @GetMapping("/patches")
    JsonNode patches(@RequestParam(required = false) String status, @RequestParam(required = false) String skillId,
                     @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size) {
        var where = new StringBuilder("true");
        Map<String, Object> params = new HashMap<>();
        filter(where, params, "p.status = :status", "status", status);
        filter(where, params, "p.skill_id = :skillId", "skillId", skillId);
        return page(PATCH + where, "created_at DESC, patch_id DESC", params, page, size, PATCH_ROW);
    }

    @GetMapping("/patches/{patchId}")
    JsonNode patch(@PathVariable String patchId) {
        return db.sql(PATCH + "p.patch_id = ?").param(patchId).query(PATCH_ROW).optional().orElseThrow(() -> bad("없는 패치예요: " + patchId));
    }

    @PostMapping("/patches/{patchId}/approve")
    JsonNode approve(@PathVariable String patchId, @RequestBody JsonNode req) {
        return feedback.approve(patchId, req.path("interpreterChecked").asBoolean(), req.path("comment").asText(null));
    }

    @PostMapping("/patches/{patchId}/reject")
    JsonNode reject(@PathVariable String patchId, @RequestBody JsonNode req) {
        return feedback.reject(patchId, req.path("reason").asText(null));
    }

    /** 5.8 */
    @GetMapping("/skills/{skillId}/tools")
    JsonNode tools(@PathVariable String skillId) {
        JsonNode skill = skill(skillId);
        ObjectNode out = JSON.createObjectNode().put("skillId", skillId);
        var arr = out.putArray("tools");
        ToolGateway.TOOLS.forEach((tool, description) ->
                arr.addObject().put("tool", tool).put("allowed", tools.allowed(skill, tool)).put("description", description));
        return out;
    }

    /** 5.8 바꿀 도구만 받는다. 하나라도 틀리면 아무것도 바꾸지 않는다. */
    @PutMapping("/skills/{skillId}/tools")
    @Transactional
    public JsonNode putTools(@PathVariable String skillId, @RequestBody JsonNode req) {
        JsonNode skill = skill(skillId), changes = req.path("tools");
        if (!changes.isArray()) throw bad("tools 가 필요해요.");
        for (JsonNode c : changes) {
            String tool = c.path("tool").asText();
            if (!ToolGateway.TOOLS.containsKey(tool)) throw bad("없는 도구예요: " + tool);
            if (!c.path("allowed").isBoolean()) throw bad("allowed 는 true, false 중 하나예요.");
            boolean allowed = c.get("allowed").asBoolean();
            if (tools.allowed(skill, tool) == allowed) continue;
            db.sql("INSERT INTO tool_override (skill_id, tool, allowed) VALUES (?, ?, ?) ON CONFLICT (skill_id, tool) DO UPDATE SET allowed = EXCLUDED.allowed")
                    .params(skillId, tool, allowed).update();
            db.sql("INSERT INTO audit_log (actor, action, skill_id, allowed, detail) VALUES ('admin', 'skill.tools.put', ?, ?, ?::jsonb)")
                    .params(skillId, allowed, JSON.createObjectNode().put("tool", tool).toString()).update();
        }
        return tools(skillId);
    }

    /** 5.8 도구 호출 기록. 권한 변경·일지 열람 기록은 모양이 달라 여기 안 나온다 (audit_log 에는 있음). */
    @GetMapping("/audit")
    JsonNode audit(@RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size) {
        return page("SELECT id, at, session_id, skill_id, substr(action, 6) AS tool, allowed, detail FROM audit_log WHERE action LIKE 'tool:%'",
                "id DESC", Map.of(), page, size, (rs, n) -> {
            ObjectNode o = JSON.createObjectNode().put("at", iso(rs, "at"));
            if (rs.getString("session_id") != null) o.put("sessionId", rs.getString("session_id"));
            JsonNode d = json(rs.getString("detail"));
            return o.put("skillId", rs.getString("skill_id")).put("tool", rs.getString("tool")).put("allowed", rs.getBoolean("allowed"))
                    .put("durationMs", d.path("durationMs").asLong()).put("resultCount", d.path("resultCount").asInt());
        });
    }

    private JsonNode skill(String skillId) {
        return skills.deployed(skillId).orElseThrow(() -> bad("배포된 Skill 이 없어요: " + skillId));
    }

    /** 목록 공통 (5장): page 0부터, size 최대 100. */
    private JsonNode page(String sql, String orderBy, Map<String, Object> params, int page, int size, RowMapper<ObjectNode> row) {
        if (page < 0 || size < 1 || size > 100) throw bad("page 는 0부터, size 는 1~100 이에요.");
        long total = db.sql("SELECT count(*) FROM (" + sql + ") t").params(params).query(Long.class).single();
        ObjectNode out = JSON.createObjectNode();
        out.putArray("items").addAll(db.sql(sql + " ORDER BY " + orderBy + " LIMIT " + size + " OFFSET " + (long) page * size).params(params).query(row).list());
        return out.put("page", page).put("size", size).put("total", total);
    }

    /** column 조건은 코드에 적힌 글자만, 값은 항상 파라미터로. */
    private static void filter(StringBuilder where, Map<String, Object> params, String condition, String name, Object value) {
        if (value == null) return;
        where.append(" AND ").append(condition);
        params.put(name, value);
    }

    private static OffsetDateTime startOf(LocalDate d) {
        return d.atStartOfDay(SEOUL).toOffsetDateTime();
    }

    private static JsonNode glosses(JsonNode objects) {
        List<String> out = new ArrayList<>();
        objects.forEach(o -> out.add(o.path("gloss").asText()));
        return JSON.valueToTree(Masking.maskGlosses(out));
    }

    private static AgentException bad(String message) {
        return new AgentException("BAD_REQUEST", message, false);
    }
}
