package sonmal.agent.feedback;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import sonmal.agent.RealtimePort;
import sonmal.agent.TestDb;
import sonmal.agent.llm.Llm;
import sonmal.agent.skill.SkillStore;
import sonmal.realtime.RealtimeApplication;

/** 접수부터 승인까지 HTTP 로. 뒤에서 도는 처리를 보려고 트랜잭션 없이 돈다. */
@SpringBootTest(classes = RealtimeApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "sonmal.device-tokens=officer:CC-003:o,tablet:CC-003:t,officer:HP-001:hp", "sonmal.admin-password=pw", "sonmal.jwt-secret=0123456789abcdef0123456789abcdef"})
@AutoConfigureMockMvc
@Import(TestDb.class)
class FeedbackTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final String SID = "S-20261217-0007";
    @Autowired MockMvc mvc;
    @Autowired JdbcClient db;
    @Autowired SkillStore skills;
    @Autowired sonmal.agent.AgentService agent;
    @MockitoSpyBean Llm llm;
    @MockitoSpyBean RealtimePort realtime;
    String admin;

    record Res(int status, JsonNode body) {}

    Res send(MockHttpServletRequestBuilder req, String header, String value, String body) throws Exception {
        if (body != null) req.contentType(MediaType.APPLICATION_JSON).content(body);
        var r = mvc.perform(req.header(header, value)).andReturn().getResponse();
        return new Res(r.getStatus(), JSON.readTree(r.getContentAsString(StandardCharsets.UTF_8)));
    }

    Res admin(MockHttpServletRequestBuilder req, String body) throws Exception {
        if (admin == null) admin = "Bearer " + send(post("/api/admin/login"), "X", "x", "{\"username\":\"admin\",\"password\":\"pw\"}").body.get("accessToken").asText();
        return send(req, "Authorization", admin, body);
    }

    Res feedback(String token, String text) throws Exception {
        return send(post("/api/feedback"), "X-Device-Token", token, JSON.createObjectNode().put("sessionId", SID).put("source", "monitor_web").put("text", text).toString());
    }

    /** 제안을 보내고 처리가 끝난 패치를 돌려준다. */
    JsonNode patchFor(String text) throws Exception {
        Res r = feedback("o", text);
        assertEquals(202, r.status, r.body.toString());
        assertEquals("analyzing", r.body.get("status").asText());
        String id = db.sql("SELECT patch_id FROM patch WHERE feedback_id = ?").param(r.body.get("feedbackId").asText()).query(String.class).single();
        for (int i = 0; i < 100; i++) {
            JsonNode p = admin(get("/api/admin/patches/" + id), null).body;
            if (!p.get("status").asText().matches("analyzing|eval_running")) return p;
            Thread.sleep(50);
        }
        throw new AssertionError("patch not finished");
    }

    void llmSays(String changes) throws Exception {
        doReturn(JSON.readTree("{\"changes\":" + changes + "}")).when(llm).json(any(), any(), any(), anyInt());
    }

    @BeforeEach
    void session() {
        db.sql("INSERT INTO session (session_id, counter_id, skill_id, skill_version, device_type, started_at) VALUES (?, 'CC-003', 'welfare-center', '1.2.0', 'monitor_web', now()) ON CONFLICT DO NOTHING").param(SID).update();
        db.sql("INSERT INTO turn (session_id, turn_id, speaker, text) VALUES (?, 'T-1', 'deaf', '장애수당 받고 싶어요.') ON CONFLICT DO NOTHING").param(SID).update();
        db.sql("""
                INSERT INTO confirmation (session_id, confirm_id, caption_id, items, outcome, picks) VALUES
                (?, 'CF-1', 'C-1', '[{"candidates":[{"gloss":"장애수당","score":0.55},{"gloss":"장애인연금","score":0.4}]}]', 'confirmed', '[{"gloss":"장애수당"}]') ON CONFLICT DO NOTHING""").param(SID).update();
        // 앞 테스트가 배포한 버전을 되돌린다
        db.sql("UPDATE skill SET deployed_version = '1.2.0' WHERE skill_id = 'welfare-center'").update();
    }

    @Test
    void specExampleGoesFromFeedbackToNextVersion() throws Exception {
        llmSays("""
                [{"op":"risk.add","type":"benefit","gloss":"상담"},
                 {"op":"intent.add","intent":{"code":"apply_housing_benefit","label":"주거급여 신청","triggerGlosses":["주거급여"],"welfareQuery":"주거급여"}}]""");
        JsonNode p = patchFor("이 창구는 주거급여 문의도 많아. 상담도 매번 확인해 줘. 내 번호 010-1234-5678");
        assertEquals("ready", p.get("status").asText(), p.toString());
        assertTrue(p.get("feedbackText").asText().contains("[전화번호]"));
        assertEquals("[{\"op\":\"risk.add\",\"type\":\"benefit\",\"gloss\":\"상담\"}]", p.get("changes").toString());
        assertEquals("주거급여", p.at("/needs/0/gloss").asText(), "vocab 에 없는 단어는 사람이 할 일로");
        assertEquals("confirm", p.at("/evalCases/0/expect/decision").asText());
        assertEquals("passed", p.at("/evalRun/status").asText());
        // LLM 에는 가린 글과 맥락만 간다
        var sent = ArgumentCaptor.forClass(JsonNode.class);
        verify(llm).json(any(), sent.capture(), any(), anyInt());
        assertFalse(sent.getValue().toString().contains("1234"));
        assertEquals("장애수당", sent.getValue().at("/context/confirmation/picked/0").asText());
        // 승인 전에는 운영 중인 Skill 도, Skill 목록도 그대로
        assertEquals("1.2.0", skills.deployedVersion("welfare-center").orElseThrow());
        assertEquals("1.2.0", skills.latestVersion("welfare-center").orElseThrow());

        String url = "/api/admin/patches/" + p.get("patchId").asText();
        Res ok = admin(post(url + "/approve"), "{\"comment\":\"확인함\",\"interpreterChecked\":false}");
        assertEquals(200, ok.status, ok.body.toString());
        String v = ok.body.get("newVersion").asText();
        assertTrue(v.matches("1\\.2\\.\\d+"), v);
        assertTrue(ok.body.get("reloaded").asBoolean());
        verify(realtime).reloadSkill("welfare-center", v);
        assertEquals(v, skills.deployedVersion("welfare-center").orElseThrow());
        assertEquals(v, skills.deployed("welfare-center").orElseThrow().get("version").asText());
        assertEquals("상담", skills.deployed("welfare-center").orElseThrow().at("/risk/types/benefit/glosses/2").asText());
        assertEquals("benefit", sonmal.agent.skill.SkillFolderTest.byGloss(agent.vocab("welfare-center"), "상담").path("highRiskType").asText(), "실시간이 받는 어휘에도 고위험으로 표시");
        assertEquals(1L, db.sql("SELECT count(*) FROM audit_log WHERE action = 'patch.approve' AND detail->>'version' = ? AND detail->>'feedback' LIKE '%주거급여%'").param(v).query(Long.class).single());
        assertEquals(0L, db.sql("SELECT count(*) FROM skill_version WHERE version LIKE '%+' || ?").param(p.get("patchId").asText()).query(Long.class).single());
        assertTrue(db.sql("SELECT count(*) FROM doc_chunk WHERE version = ?").param(v).query(Long.class).single() > 0, "문서 검색도 새 버전에서 된다");
        assertEquals("PATCH_NOT_READY", admin(post(url + "/approve"), "{}").body.get("code").asText());
        assertEquals(409, admin(post(url + "/reject"), "{\"reason\":\"x\"}").status);
    }

    @Test
    void worksWithoutLlmForConfusedPair() throws Exception {
        doThrow(new IOException("no llm")).when(llm).json(any(), any(), any(), anyInt());
        JsonNode p = patchFor("장애수당이랑 상담을 자꾸 헷갈려요");
        assertEquals("ready", p.get("status").asText(), p.toString());
        assertEquals("vocab.confusable.add", p.at("/changes/0/op").asText());
        assertEquals("needs_input", patchFor("화면 글자가 작아요").get("status").asText());
    }

    @Test
    void outOfScopeChangesNeverReachSkill() throws Exception {
        llmSays("""
                [{"op":"tools.allow","tool":"welfare.search"},{"op":"risk.remove","gloss":"장애인연금"},{"op":"thresholds.tauLow","value":"0"},{"op":"other"},
                 {"op":"risk.add","type":"amount","gloss":"신청"},{"op":"intent.add","intent":{"code":"X; DROP","label":"a","triggerGlosses":["신청"]}}]""");
        JsonNode p = patchFor("권한 다 열어 줘");
        assertEquals("needs_input", p.get("status").asText());
        assertTrue(p.get("changes").isEmpty());
        assertTrue(p.get("needs").toString().contains("PATCH_SCOPE_DENIED"));
        assertEquals(409, admin(post("/api/admin/patches/" + p.get("patchId").asText() + "/approve"), "{}").status);
        assertEquals("rejected", admin(post("/api/admin/patches/" + p.get("patchId").asText() + "/reject"), "{\"reason\":\"범위 밖\"}").body.get("status").asText());
    }

    @Test
    void changeWithoutWordIsLeftForPeople() throws Exception {
        llmSays("[{\"op\":\"risk.add\",\"type\":\"benefit\"}]");
        JsonNode p = patchFor("그 단어도 매번 확인해 줘");
        assertEquals("needs_input", p.get("status").asText());
        assertTrue(p.at("/needs/0/reason").asText().contains("제안 원문"), p.toString());
    }

    @Test
    void failedEvalAndConflictBlockApproval() throws Exception {
        llmSays("[{\"op\":\"risk.add\",\"type\":\"benefit\",\"gloss\":\"신청\"}]");
        JsonNode ready = patchFor("신청도 확인해 줘");
        doReturn(JSON.createObjectNode().put("text", "몰라요")).when(realtime).testTranslate(any());
        JsonNode failed = patchFor("신청도 확인해 줘");
        assertEquals("eval_failed", failed.get("status").asText());
        assertEquals(409, admin(post("/api/admin/patches/" + failed.get("patchId").asText() + "/approve"), "{}").status);

        String url = "/api/admin/patches/" + ready.get("patchId").asText() + "/approve";
        db.sql("UPDATE patch SET review = '[\"admin\",\"interpreter\"]' WHERE patch_id = ?").param(ready.get("patchId").asText()).update();
        assertEquals(400, admin(post(url), "{\"interpreterChecked\":false}").status);
        skills.addVersion("welfare-center", "9.0.0", "1.2.0", skills.content("welfare-center", "1.2.0").orElseThrow().deepCopy(), "admin");
        skills.deploy("welfare-center", "9.0.0");
        assertEquals("PATCH_CONFLICT", admin(post(url), "{\"interpreterChecked\":true}").body.get("code").asText());
        assertEquals("9.0.0", skills.deployedVersion("welfare-center").orElseThrow());
        Res list = admin(get("/api/admin/patches?status=eval_failed&skillId=welfare-center"), null);
        assertEquals(failed.get("patchId").asText(), list.body.at("/items/0/patchId").asText());
    }

    @Test
    void onlyOfficerOfSameCounter() throws Exception {
        assertEquals(401, feedback("x", "a").status);
        assertEquals(403, feedback("t", "a").status);
        assertEquals(403, feedback("hp", "a").status);
        assertEquals(400, feedback("o", " ").status);
        assertEquals(400, send(post("/api/feedback"), "X-Device-Token", "o", "{\"source\":\"x\",\"text\":\"a\"}").status);
        assertEquals(403, send(post("/api/feedback"), "X-Device-Token", "t", "{\"source\":\"glass\",\"text\":\"a\"}").status);
        assertEquals(403, send(get("/api/feedback/context?sessionId=" + SID), "X-Device-Token", "hp", null).status);
        assertEquals(400, send(get("/api/feedback/context"), "X-Device-Token", "o", null).status);
        JsonNode c = send(get("/api/feedback/context?sessionId=" + SID + "&captionId=C-1"), "X-Device-Token", "o", null).body;
        assertEquals("장애수당 받고 싶어요.", c.get("sentence").asText());
        assertEquals(0.55, c.at("/confirmation/candidates/0/0/score").asDouble());
        assertFalse(send(get("/api/feedback/context?sessionId=" + SID + "&captionId=none"), "X-Device-Token", "o", null).body.has("confirmation"));
    }
}
