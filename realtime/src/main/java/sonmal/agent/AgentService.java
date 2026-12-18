package sonmal.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import sonmal.agent.skill.SkillStore;
import sonmal.agent.verify.Verifier;

/** AgentPort 구현 (명세서 4장). 메서드는 커밋마다 하나씩 채운다. */
@Service
public class AgentService {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> OUTCOMES = Set.of("confirmed", "none_matched", "timeout");
    private final SkillStore skills;
    private final JdbcClient db;

    /** 진행 중인 상담. "이미 확인함"은 세션 동안만 필요해서 메모리에 둔다 (4.4). */
    record Live(String counterId, String skillId, String version, ObjectNode skill, Verifier verifier,
                Set<String> confirmed, AtomicInteger confirmSeq, List<List<String>> deafGlosses) {}

    // shortcut: 서버를 다시 켜면 진행 중인 상담을 잃는다 (SESSION_NOT_FOUND). 필요하면 session·confirmation 테이블에서 복구한다.
    private final Map<String, Live> live = new ConcurrentHashMap<>();

    AgentService(SkillStore skills, JdbcClient db) {
        this.skills = skills;
        this.db = db;
    }

    /** 4.2 */
    public JsonNode counter(String counterId) {
        return skills.counter(counterId).orElseThrow(() -> new AgentException("COUNTER_NOT_FOUND", "없는 창구예요.", false));
    }

    /** 4.3 배포된 버전의 어휘. vocab.csv 의 파일 이름을 /media 주소로 바꾼다 (7.5). */
    public JsonNode vocab(String skillId) {
        ObjectNode c = skills.deployed(skillId).orElseThrow(() -> new AgentException("BAD_REQUEST", "배포된 Skill 이 없어요: " + skillId, false));
        ObjectNode out = JSON.createObjectNode().put("skillId", skillId).put("version", c.get("version").asText());
        out.set("thresholds", c.get("thresholds"));
        var vocab = out.putArray("vocab");
        for (JsonNode v : c.get("vocab")) {
            ObjectNode o = vocab.addObject().put("gloss", v.get("gloss").asText()).put("label", v.get("label").asText());
            if (v.has("highRiskType")) o.put("highRiskType", v.get("highRiskType").asText());
            if (v.has("modelIndex")) o.put("modelIndex", v.get("modelIndex").asInt());
            o.put("clipUrl", "/media/clips/" + skillId + "/" + v.get("clipFile").asText())
                    .put("thumbUrl", "/media/thumbs/" + skillId + "/" + v.get("thumbFile").asText())
                    .put("durationMs", v.get("durationMs").asInt());
            o.set("confusable", v.get("confusable"));
        }
        out.putObject("fingerspell"); // 시나리오 단어만 쓰므로 지문자 클립은 아직 없다
        return out;
    }

    /** hello·session.started 의 skill {skillId, name, version} (배포된 버전). */
    public ObjectNode skillInfo(String skillId) {
        ObjectNode c = skills.deployed(skillId).orElseThrow(() -> bad("배포된 Skill 이 없어요: " + skillId));
        return JSON.createObjectNode().put("skillId", skillId).put("name", c.get("name").asText()).put("version", c.get("version").asText());
    }

    /** 4.4 세션 등록. 같은 sessionId 로 다시 오면 같은 답 (실시간 재시도 대비). */
    public JsonNode startSession(JsonNode req) {
        String sid = text(req, "sessionId"), counterId = text(req, "counterId"), skillId = text(req, "skillId");
        String deviceType = text(req, "deviceType");
        OffsetDateTime startedAt;
        try {
            startedAt = OffsetDateTime.parse(text(req, "startedAt"));
        } catch (DateTimeParseException e) {
            throw bad("startedAt 은 ISO 8601 이어야 해요.");
        }
        Live s = live.get(sid);
        if (s == null) {
            JsonNode counter = counter(counterId);
            if (!counter.get("skillId").asText().equals(skillId)) throw bad("창구 " + counterId + " 의 Skill 은 " + counter.get("skillId").asText() + " 이에요.");
            String version = skills.deployedVersion(skillId).orElseThrow(() -> bad("배포된 Skill 이 없어요: " + skillId));
            ObjectNode skill = skills.content(skillId, version).orElseThrow();
            db.sql("INSERT INTO session (session_id, counter_id, skill_id, skill_version, device_type, started_at) VALUES (?, ?, ?, ?, ?, ?)")
                    .params(sid, counterId, skillId, version, deviceType, startedAt).update();
            s = new Live(counterId, skillId, version, skill, new Verifier(skill, startedAt.getYear()),
                    ConcurrentHashMap.newKeySet(), new AtomicInteger(), new CopyOnWriteArrayList<>());
            live.put(sid, s);
        }
        ObjectNode out = JSON.createObjectNode().put("sessionId", sid);
        out.putObject("skill").put("skillId", s.skillId).put("name", s.skill.get("name").asText()).put("version", s.version);
        return out;
    }

    /** 4.5 되묻기 판단. confirm 이면 confirmId 를 발급하고 기록을 남긴다. */
    public JsonNode verify(JsonNode req) {
        String sid = text(req, "sessionId"), captionId = text(req, "captionId");
        if (!req.path("words").isArray()) throw bad("words 가 필요해요.");
        Live s = session(sid);
        ObjectNode r = s.verifier.verify(req.get("words"), s.confirmed);
        if (r.get("decision").asText().equals("confirm")) {
            String confirmId = "CF-%s-%03d".formatted(sessionNo(sid), s.confirmSeq.incrementAndGet());
            r.put("confirmId", confirmId).put("timeoutMs", s.skill.at("/policy/confirm/timeoutMs").asInt(15000));
            db.sql("INSERT INTO confirmation (session_id, confirm_id, caption_id, items) VALUES (?, ?, ?, ?::jsonb)")
                    .params(sid, confirmId, captionId, r.get("items").toString()).update();
        }
        return r;
    }

    /** 4.6 되묻기 결과. confirmed 면 고른 고위험 단어를 "이미 확인함"에, 아니면 검수 대상. */
    public JsonNode confirmationResult(String confirmId, JsonNode req) {
        String sid = text(req, "sessionId"), outcome = text(req, "outcome");
        if (!OUTCOMES.contains(outcome)) throw bad("outcome 은 confirmed, none_matched, timeout 중 하나예요.");
        Live s = session(sid);
        boolean needsReview = !outcome.equals("confirmed");
        Integer respondedMs = req.has("respondedMs") ? req.get("respondedMs").asInt() : null;
        int updated = db.sql("UPDATE confirmation SET outcome = ?, picks = ?::jsonb, responded_ms = ?, needs_review = ? WHERE session_id = ? AND confirm_id = ? AND outcome IS NULL")
                .params(outcome, req.path("picks").toString(), respondedMs, needsReview, sid, confirmId).update();
        if (updated == 0) throw bad("없는 되묻기이거나 이미 결과가 있어요: " + confirmId);
        if (!needsReview)
            for (JsonNode p : req.path("picks")) {
                String key = s.verifier.riskKey(p.path("gloss").asText());
                if (key != null) s.confirmed.add(key);
            }
        return JSON.createObjectNode().put("confirmId", confirmId).put("needsReview", needsReview);
    }

    /** 4.8 상담 종료 기록. 상담일지는 이어지는 커밋에서 이 뒤에 비동기로 만든다. */
    public void endSession(String sid, JsonNode req) {
        String reason = text(req, "reason");
        OffsetDateTime endedAt;
        try {
            endedAt = OffsetDateTime.parse(text(req, "endedAt"));
        } catch (DateTimeParseException e) {
            throw bad("endedAt 은 ISO 8601 이어야 해요.");
        }
        int n = db.sql("UPDATE session SET ended_at = ?, end_reason = ? WHERE session_id = ? AND ended_at IS NULL")
                .params(endedAt, reason, sid).update();
        if (n == 0) throw new AgentException("SESSION_NOT_FOUND", "없거나 이미 끝난 상담이에요: " + sid, false);
        live.remove(sid);
    }

    Live session(String sid) {
        Live s = live.get(sid);
        if (s == null) throw new AgentException("SESSION_NOT_FOUND", "없는 상담이에요: " + sid, false);
        return s;
    }

    /** S-20261217-0007 → 0007 (2.2 세션 안 id 의 번호) */
    static String sessionNo(String sid) {
        return sid.substring(sid.lastIndexOf('-') + 1);
    }

    private static String text(JsonNode req, String field) {
        JsonNode v = req.get(field);
        if (v == null || !v.isTextual() || v.asText().isEmpty()) throw bad(field + " 가 필요해요.");
        return v.asText();
    }

    private static AgentException bad(String message) {
        return new AgentException("BAD_REQUEST", message, false);
    }
}
