package sonmal.agent.eval;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.verify;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.annotation.Transactional;
import sonmal.agent.AgentException;
import sonmal.agent.RealtimePort;
import sonmal.agent.TestDb;
import sonmal.agent.skill.SkillStore;
import sonmal.realtime.RealtimeApplication;

/** 실시간(RealtimeBridge)을 그대로 쓰고, 틀린 문장이 필요할 때만 바꾼다. 테스트에는 LLM 이 없어 문장은 대체 자막이다. */
@SpringBootTest(classes = RealtimeApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestDb.class)
class EvalDeployTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final String W = "welfare-center";
    @Autowired EvalRunner eval;
    @Autowired SkillStore skills;
    @Autowired JdbcClient db;
    @MockitoSpyBean RealtimePort realtime;

    void addVersion(String version) {
        db.sql("INSERT INTO skill_version (skill_id, version, status, content, origin) SELECT skill_id, ?, 'draft', jsonb_set(content, '{version}', to_jsonb(?::text)), 'admin' FROM skill_version WHERE skill_id = ? AND version = '1.2.0'")
                .params(version, version, W).update();
        db.sql("UPDATE skill_version SET created_at = now() + interval '1 hour' WHERE version = ?").param(version).update();
    }

    String status(String version) {
        return db.sql("SELECT status FROM skill_version WHERE skill_id = ? AND version = ?").params(W, version).query(String.class).single();
    }

    void badSentences() {
        doReturn(JSON.createObjectNode().put("text", "몰라요")).when(realtime).testTranslate(any());
    }

    @Test
    void bundledSkillsPassWithRealTranslate() {
        for (String s : new String[] {W, "hospital"}) {
            ObjectNode r = eval.score(skills.deployed(s).orElseThrow());
            assertTrue(r.get("failures").isEmpty(), r.toString());
            assertEquals(1.0, r.at("/metrics/accuracy").asDouble());
            // test/translate·test/recognize 가 실제 구현이라 임시 점수가 아니다
            assertFalse(r.at("/metrics/mock").asBoolean());
            assertTrue(r.at("/metrics/fallbackCases").asInt() > 0, "LLM 없이 낸 점수라는 표시");
            assertTrue(EvalRunner.passed(r.get("metrics")));
        }
    }

    @Test
    void scoresEachExpectation() throws Exception {
        var skill = skills.deployed(W).orElseThrow().deepCopy();
        skill.set("evalCases", JSON.readTree("""
                [{"id":"risk-miss","input":{"words":[{"i":0,"top3":[{"gloss":"신청","score":0.9}]}]},"expect":{"highRisk":["장애수당"]}},
                 {"id":"risk-ok","input":{"words":[{"i":0,"top3":[{"gloss":"장애인연금","score":0.5},{"gloss":"장애수당","score":0.4}]}]},"expect":{"decision":"confirm","highRisk":["장애수당"]}},
                 {"id":"decision","input":{"words":[{"i":0,"top3":[{"gloss":"신청","score":0.9}]}]},"expect":{"decision":"confirm"}},
                 {"id":"key","input":{"glosses":["신청"]},"expect":{"keyWords":["상담"]}},
                 {"id":"intent","input":{"glosses":["상담"]},"expect":{"intent":"apply_disability_pension"}},
                 {"id":"rec","input":{"recording":"eval/recordings/장애인연금__P04__01.kp.json"},"expect":{"keyWords":["장애인연금"],"highRisk":["장애인연금"]}},
                 {"id":"broken","input":{"words":[{"i":0}]},"expect":{"decision":"pass"}}]"""));
        // 채점만 보는 시험: 녹화 인식 결과는 정해 둔다 (실제 인식은 GatewayTest)
        doReturn(JSON.readTree("{\"words\":[{\"i\":0,\"top3\":[{\"gloss\":\"장애인연금\",\"score\":0.9}],\"startMs\":300,\"endMs\":1450}],\"recognizeMs\":1}"))
                .when(realtime).testRecognize(any());
        JsonNode r = eval.score(skill);
        assertEquals("[\"HIGH_RISK_MISSED\",\"DECISION_MISMATCH\",\"KEY_WORD_MISSING\",\"INTENT_MISMATCH\",\"ERROR\"]", JSON.valueToTree(r.get("failures").findValuesAsText("reason")).toString());
        assertEquals(0.5, r.at("/metrics/accuracy").asDouble());
        assertEquals(2 / 3.0, r.at("/metrics/highRiskRecall").asDouble(), 1e-9);
        assertEquals(2, r.at("/metrics/passedCases").asInt());
        skill.set("evalCases", JSON.createArrayNode());
        assertFalse(EvalRunner.passed(eval.score(skill).get("metrics")), "문항이 없으면 통과가 아니다");
    }

    @Test
    @Transactional
    void failedEvalBlocksDeploy() {
        addVersion("1.2.1");
        badSentences();
        String run = eval.begin(W, "1.2.1");
        assertEquals("EVAL_RUNNING", assertThrows(AgentException.class, () -> eval.deploy(W, run)).code());
        assertFalse(eval.execute(run, W, "1.2.1"));
        assertEquals("blocked", status("1.2.1"));
        var e = assertThrows(AgentException.class, () -> eval.deploy(W, run));
        assertEquals("EVAL_GATE_FAILED", e.code());
        assertTrue(e.getMessage().contains("정확도"), e.getMessage());
        assertEquals("1.2.0", skills.deployedVersion(W).orElseThrow());
        assertEquals("BAD_REQUEST", assertThrows(AgentException.class, () -> eval.deploy("hospital", run)).code());
        assertEquals("BAD_REQUEST", assertThrows(AgentException.class, () -> eval.rollback(W, "1.2.1")).code(), "배포된 적 없는 버전으로 못 되돌린다");
    }

    @Test
    @Transactional
    void passedEvalDeploysAndRollsBack() {
        addVersion("1.2.1");
        assertEquals("1.2.1", skills.latestVersion(W).orElseThrow());
        String run = eval.begin(W, "1.2.1");
        assertTrue(eval.execute(run, W, "1.2.1"));
        assertEquals("1.2.0", eval.deploy(W, run).get("previousVersion").asText());
        assertEquals("1.2.1", skills.deployedVersion(W).orElseThrow());
        verify(realtime).reloadSkill(W, "1.2.1");
        eval.rollback(W, "1.2.0");
        assertEquals("1.2.0", skills.deployedVersion(W).orElseThrow());
        assertEquals("1.2.0", skills.latestVersion(W).orElseThrow(), "되돌린 뒤에는 지금 쓰는 버전을 보여 준다");
        assertEquals(2L, db.sql("SELECT count(*) FROM audit_log WHERE action IN ('skill.deploy', 'skill.rollback')").query(Long.class).single());
    }

    @Test
    void startRunsInBackgroundAndInterruptedRunIsClosed() throws Exception {
        String run = eval.start("hospital");
        assertTrue(run.matches("EV-\\d{4,}"), run);
        String s = "running";
        for (int i = 0; i < 100 && s.equals("running"); i++) {
            Thread.sleep(50);
            s = db.sql("SELECT status FROM eval_run WHERE run_id = ?").param(run).query(String.class).single();
        }
        assertEquals("passed", s);
        String stuck = eval.begin("hospital", "0.5.0");
        assertEquals("EVAL_RUNNING", assertThrows(AgentException.class, () -> eval.start("hospital")).code());
        eval.afterPropertiesSet(); // 서버를 다시 켠 것과 같다
        assertEquals("failed", db.sql("SELECT status FROM eval_run WHERE run_id = ?").param(stuck).query(String.class).single());
    }
}
