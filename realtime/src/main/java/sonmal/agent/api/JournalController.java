package sonmal.agent.api;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import sonmal.agent.AgentException;
import sonmal.agent.Masking;

/** 5.2 상담일지 초안 조회. 같은 창구의 공무원 기기, 또는 관리자(열람 기록을 남김). */
@RestController
class JournalController {
    private static final ObjectMapper JSON = new ObjectMapper();
    static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    private final JdbcClient db;
    private final DeviceTokens tokens;
    private final AdminAuth admin;

    JournalController(JdbcClient db, DeviceTokens tokens, AdminAuth admin) {
        this.db = db;
        this.tokens = tokens;
        this.admin = admin;
    }

    @GetMapping("/api/sessions/{sessionId}/journal")
    JsonNode journal(@PathVariable String sessionId, @RequestHeader(name = "X-Device-Token", required = false) String token,
                     @RequestHeader(name = "Authorization", required = false) String authorization) {
        boolean byAdmin = token == null && authorization != null;
        if (byAdmin) admin.require(authorization);
        else tokens.requireKnown(token);
        String counterId = db.sql("SELECT counter_id FROM session WHERE session_id = ?").param(sessionId).query(String.class).optional()
                .orElseThrow(() -> new AgentException("SESSION_NOT_FOUND", "없는 상담이에요.", false));
        if (!byAdmin) tokens.require(token, "officer", counterId);

        ObjectNode out = db.sql("""
                SELECT j.journal_id, s.session_id, s.counter_id, s.skill_id, s.started_at, s.ended_at, j.summary, j.intent, j.docs
                FROM journal j JOIN session s USING (session_id) WHERE session_id = ?""").param(sessionId)
                .query((rs, n) -> {
                    ObjectNode o = JSON.createObjectNode().put("journalId", rs.getString("journal_id")).put("sessionId", rs.getString("session_id"))
                            .put("counterId", rs.getString("counter_id")).put("skillId", rs.getString("skill_id"))
                            .put("startedAt", iso(rs, "started_at")).put("endedAt", iso(rs, "ended_at")).put("summary", rs.getString("summary"));
                    if (rs.getString("intent") != null) o.set("intent", json(rs.getString("intent")));
                    o.set("docs", json(rs.getString("docs")));
                    return o;
                }).optional()
                .orElseThrow(() -> new AgentException("JOURNAL_NOT_READY", "상담일지를 만들고 있어요.", true));

        var turns = out.putArray("turns");
        db.sql("SELECT turn_id, speaker, text, status, at FROM turn WHERE session_id = ? ORDER BY at, turn_id").param(sessionId)
                .query(rs -> {
                    ObjectNode t = turns.addObject().put("turnId", rs.getString("turn_id")).put("speaker", rs.getString("speaker")).put("text", rs.getString("text"));
                    if (rs.getString("status") != null) t.put("status", rs.getString("status"));
                    t.put("at", iso(rs, "at"));
                });
        // 결과가 안 온 되묻기(outcome null)는 뺀다
        var confirmations = out.putArray("confirmations");
        boolean[] needsReview = {false};
        db.sql("SELECT confirm_id, outcome, picks, needs_review FROM confirmation WHERE session_id = ? AND outcome IS NOT NULL ORDER BY created_at, confirm_id").param(sessionId)
                .query(rs -> {
                    List<String> glosses = new ArrayList<>();
                    json(rs.getString("picks")).forEach(p -> glosses.add(p.path("gloss").asText()));
                    confirmations.addObject().put("confirmId", rs.getString("confirm_id")).put("outcome", rs.getString("outcome"))
                            .set("glosses", JSON.valueToTree(Masking.maskGlosses(glosses)));
                    needsReview[0] |= rs.getBoolean("needs_review");
                });
        if (byAdmin)
            db.sql("INSERT INTO audit_log (actor, action, session_id, skill_id, allowed) VALUES ('admin', 'journal.read', ?, ?, true)")
                    .params(sessionId, out.get("skillId").asText()).update();
        return out.put("needsReview", needsReview[0]).put("aiGenerated", true);
    }

    static JsonNode json(String s) {
        try {
            return JSON.readTree(s);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    static String iso(ResultSet rs, String column) throws SQLException {
        return DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(
                rs.getObject(column, OffsetDateTime.class).atZoneSameInstant(SEOUL).truncatedTo(ChronoUnit.SECONDS));
    }
}
