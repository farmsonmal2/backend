package sonmal.agent.eval;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import sonmal.agent.AgentException;
import sonmal.agent.RealtimePort;
import sonmal.agent.guide.IntentMatcher;
import sonmal.agent.skill.SkillStore;
import sonmal.agent.verify.Verifier;

/** Eval 러너와 배포 게이트 (명세서 5.5, 5.6, 8.5). */
@Component
public class EvalRunner implements InitializingBean {
    public static final double ACCURACY_MIN = 0.85, HIGH_RISK_RECALL_MIN = 1.0;
    private static final Logger log = LoggerFactory.getLogger(EvalRunner.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private final JdbcClient db;
    private final SkillStore skills;
    private final RealtimePort realtime;
    private final ExecutorService background = Executors.newVirtualThreadPerTaskExecutor();

    EvalRunner(JdbcClient db, SkillStore skills, RealtimePort realtime) {
        this.db = db;
        this.skills = skills;
        this.realtime = realtime;
    }

    /** 돌던 중에 서버가 꺼진 Eval 은 끝날 수 없으므로 실패로 닫는다. */
    @Override
    public void afterPropertiesSet() {
        db.sql("UPDATE eval_run SET status = 'failed', failures = '[{\"caseId\":\"-\",\"expected\":\"\",\"got\":\"\",\"reason\":\"INTERRUPTED\"}]', finished_at = now() WHERE status = 'running'").update();
    }

    /** 5.5 Skill 의 가장 최근 버전을 시험한다. 바로 runId 를 돌려주고 뒤에서 돈다. */
    public String start(String skillId) {
        String version = skills.latestVersion(skillId).orElseThrow(() -> bad("없는 Skill 이에요: " + skillId));
        String runId = begin(skillId, version);
        background.submit(() -> execute(runId, skillId, version));
        return runId;
    }

    public String begin(String skillId, String version) {
        try {
            return db.sql("INSERT INTO eval_run (run_id, skill_id, version, status) VALUES ('EV-' || lpad(nextval('eval_run_no')::text, 4, '0'), ?, ?, 'running') RETURNING run_id")
                    .params(skillId, version).query(String.class).single();
        } catch (DuplicateKeyException e) {
            throw new AgentException("EVAL_RUNNING", "이 Skill 의 시험이 이미 돌고 있어요.", true);
        }
    }

    /** @return 통과했는지 */
    public boolean execute(String runId, String skillId, String version) {
        try {
            ObjectNode r = score(skills.content(skillId, version).orElseThrow());
            boolean passed = passed(r.get("metrics"));
            finish(runId, passed, r.get("metrics").toString(), r.get("failures").toString());
            skills.evaluated(skillId, version, passed);
            return passed;
        } catch (RuntimeException e) {
            log.error("{} 시험 실패", runId, e);
            finish(runId, false, null, JSON.createArrayNode().add(failure("-", "", e.toString(), "ERROR")).toString());
            return false;
        }
    }

    private void finish(String runId, boolean passed, String metrics, String failures) {
        db.sql("UPDATE eval_run SET status = ?, metrics = ?::jsonb, failures = ?::jsonb, finished_at = now() WHERE run_id = ?")
                .params(passed ? "passed" : "failed", metrics, failures, runId).update();
    }

    static boolean passed(JsonNode metrics) {
        return metrics.path("accuracy").asDouble() >= ACCURACY_MIN && metrics.path("highRiskRecall").asDouble() >= HIGH_RISK_RECALL_MIN;
    }

    /** {metrics, failures}. 문항 하나에서 예외가 나면 그 문항만 실패. */
    ObjectNode score(JsonNode skill) {
        Verifier verifier = new Verifier(skill);
        ArrayNode failures = JSON.createArrayNode();
        List<Long> latency = new ArrayList<>();
        int passed = 0, keyCases = 0, keyOk = 0, riskCases = 0, riskOk = 0;
        boolean[] mock = {false};
        int[] fallback = {0};
        for (JsonNode c : skill.path("evalCases")) {
            JsonNode expect = c.path("expect");
            boolean hasKeys = !expect.path("keyWords").isEmpty(), hasRisk = !expect.path("highRisk").isEmpty();
            if (hasKeys) keyCases++;
            if (hasRisk) riskCases++;
            long t0 = System.nanoTime();
            Result r;
            try {
                r = run(skill, verifier, c, mock, fallback);
            } catch (RuntimeException e) {
                r = new Result(false, false, failure(c.path("id").asText(), expect.toString(), e.toString(), "ERROR"));
            }
            latency.add((System.nanoTime() - t0) / 1_000_000);
            if (hasKeys && r.keysOk) keyOk++;
            if (hasRisk && r.riskOk) riskOk++;
            if (r.failure == null) passed++;
            else failures.add(r.failure);
        }
        latency.sort(null);
        ObjectNode out = JSON.createObjectNode();
        ObjectNode m = out.putObject("metrics").put("cases", latency.size()).put("passedCases", passed)
                .put("accuracy", keyCases == 0 ? 0 : (double) keyOk / keyCases) // keyWords 문항이 없으면 잴 수 없으므로 통과시키지 않는다
                .put("highRiskRecall", riskCases == 0 ? 1 : (double) riskOk / riskCases) // 놓친 것이 없음
                .put("p95LatencyMs", latency.isEmpty() ? 0 : latency.get((int) Math.ceil(latency.size() * 0.95) - 1));
        if (fallback[0] > 0) m.put("fallbackCases", fallback[0]); // LLM 문장이 아니라 단어를 이은 대체 자막으로 채점한 문항 수
        if (mock[0]) m.put("mock", true); // 실시간 mock 으로 낸 점수. 실제 성능이 아니다
        out.set("failures", failures);
        return out;
    }

    private record Result(boolean keysOk, boolean riskOk, ObjectNode failure) {}

    private Result run(JsonNode skill, Verifier verifier, JsonNode c, boolean[] mock, int[] fallback) {
        String id = c.path("id").asText(), skillId = skill.get("skillId").asText();
        JsonNode input = c.path("input"), expect = c.path("expect");
        JsonNode words = input.get("words");
        if (input.has("recording")) {
            JsonNode res = realtime.testRecognize(JSON.createObjectNode().put("skillId", skillId).put("recordingPath", input.get("recording").asText()));
            mock[0] |= res.path("mock").asBoolean();
            words = res.get("words");
        }
        List<String> glosses = new ArrayList<>();
        if (words != null) words.forEach(w -> glosses.add(w.at("/top3/0/gloss").asText()));
        else input.path("glosses").forEach(g -> glosses.add(g.asText()));

        JsonNode verdict = words == null ? null : verifier.verify(words, Set.of());
        String text = null;
        if (expect.has("keyWords") || (expect.has("highRisk") && words == null)) {
            ObjectNode req = JSON.createObjectNode().put("skillId", skillId);
            req.set("glosses", JSON.valueToTree(glosses));
            JsonNode res = realtime.testTranslate(req);
            mock[0] |= res.path("mock").asBoolean();
            if (res.path("fallback").asBoolean()) fallback[0]++;
            text = res.path("text").asText();
        }

        ObjectNode failure = null;
        boolean riskOk = true, keysOk = true;
        for (JsonNode h : expect.path("highRisk")) {
            boolean ok = verdict == null ? text.contains(h.asText()) : delivered(verdict, glosses, h.asText());
            if (!ok && riskOk) failure = failure(id, h.asText(), verdict == null ? text : verdict.get("decision").asText() + " " + glosses, "HIGH_RISK_MISSED");
            riskOk &= ok;
        }
        for (JsonNode k : expect.path("keyWords")) {
            if (text.contains(k.asText())) continue;
            keysOk = false;
            if (failure == null) failure = failure(id, k.asText(), text, "KEY_WORD_MISSING");
        }
        if (failure == null && expect.has("decision") && (verdict == null || !expect.get("decision").equals(verdict.get("decision"))))
            failure = failure(id, expect.get("decision").asText(), verdict == null ? "" : verdict.get("decision").asText(), "DECISION_MISMATCH");
        if (failure == null && expect.has("intent")) {
            String got = IntentMatcher.match(skill.path("intents"), List.of(glosses)).map(i -> i.get("code").asText()).orElse("");
            if (!got.equals(expect.get("intent").asText())) failure = failure(id, expect.get("intent").asText(), got, "INTENT_MISMATCH");
        }
        return new Result(keysOk, riskOk, failure);
    }

    /** 고위험 단어가 되묻기 후보에 있거나, 되묻지 않고 1순위 그대로 전달됐는지. */
    private static boolean delivered(JsonNode verdict, List<String> glosses, String gloss) {
        for (JsonNode item : verdict.path("items"))
            for (JsonNode cand : item.path("candidates")) if (cand.get("gloss").asText().equals(gloss)) return true;
        return verdict.get("decision").asText().equals("pass") && glosses.contains(gloss);
    }

    private static ObjectNode failure(String caseId, String expected, String got, String reason) {
        return JSON.createObjectNode().put("caseId", caseId).put("expected", expected).put("got", got).put("reason", reason);
    }

    /** 5.6 통과한 Eval 의 버전을 배포한다. {skillId, version, previousVersion, deployState}. */
    public ObjectNode deploy(String skillId, String runId) {
        record Run(String version, String status, String metrics) {}
        Run run = db.sql("SELECT version, status, metrics FROM eval_run WHERE run_id = ? AND skill_id = ? AND version NOT LIKE '%+%'").params(runId, skillId)
                .query((rs, n) -> new Run(rs.getString(1), rs.getString(2), rs.getString(3))).optional()
                .orElseThrow(() -> bad("이 Skill 의 Eval 실행이 아니에요: " + runId));
        if (run.status.equals("running")) throw new AgentException("EVAL_RUNNING", "시험이 아직 돌고 있어요.", true);
        if (!run.status.equals("passed")) {
            skills.evaluated(skillId, run.version, false);
            audit("skill.deploy", skillId, false, run.version, runId);
            throw new AgentException("EVAL_GATE_FAILED", gateMessage(run.metrics), false);
        }
        return switchTo(skillId, run.version, "skill.deploy", runId);
    }

    /** 이전 버전으로 되돌리기 (12.6). 배포된 적 있는 버전만 받으므로 다시 시험하지 않는다. */
    public ObjectNode rollback(String skillId, String version) {
        if (!skills.wasDeployed(skillId, version)) throw bad("배포된 적 없는 버전이에요: " + version);
        return switchTo(skillId, version, "skill.rollback", null);
    }

    private ObjectNode switchTo(String skillId, String version, String action, String runId) {
        Optional<String> previous = skills.deployedVersion(skillId);
        skills.deploy(skillId, version);
        audit(action, skillId, true, version, runId);
        realtime.reloadSkill(skillId, version);
        ObjectNode out = JSON.createObjectNode().put("skillId", skillId).put("version", version);
        previous.ifPresent(p -> out.put("previousVersion", p));
        return out.put("deployState", "deployed");
    }

    private void audit(String action, String skillId, boolean allowed, String version, String runId) {
        ObjectNode d = JSON.createObjectNode().put("version", version);
        if (runId != null) d.put("runId", runId);
        db.sql("INSERT INTO audit_log (actor, action, skill_id, allowed, detail) VALUES ('admin', ?, ?, ?, ?::jsonb)").params(action, skillId, allowed, d.toString()).update();
    }

    private static String gateMessage(String metrics) {
        try {
            JsonNode m = JSON.readTree(metrics == null ? "{}" : metrics);
            if (m.path("highRiskRecall").asDouble(1) < HIGH_RISK_RECALL_MIN) return "고위험 단어 확인율이 기준(100%)보다 낮아 배포할 수 없어요.";
            if (m.path("accuracy").asDouble(1) < ACCURACY_MIN) return "문장 통역 정확도가 기준(85%)보다 낮아 배포할 수 없어요.";
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
        return "시험이 끝까지 돌지 못해 배포할 수 없어요. 다시 시험해 주세요.";
    }

    private static AgentException bad(String message) {
        return new AgentException("BAD_REQUEST", message, false);
    }
}
