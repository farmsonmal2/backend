package sonmal.agent.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import sonmal.agent.AgentException;
import sonmal.agent.skill.SkillStore;
import sonmal.agent.tools.ToolGateway;

/** 명세서 5.3~5.8 */
class AdminApiTest extends ApiTestBase {
    @Autowired AdminAuth auth;
    @Autowired ToolGateway tools;
    @Autowired SkillStore skills;

    ResultActions as(String authorization, MockHttpServletRequestBuilder req) throws Exception {
        return mvc.perform(authorization == null ? req : req.header("Authorization", authorization));
    }

    ResultActions admin(MockHttpServletRequestBuilder req) throws Exception {
        return as("Bearer " + auth.issue(Instant.now().getEpochSecond() + 60), req);
    }

    static MockHttpServletRequestBuilder body(MockHttpServletRequestBuilder req, String json) {
        return req.contentType(MediaType.APPLICATION_JSON).content(json);
    }

    @Test
    void loginTokenOpensAdminApi() throws Exception {
        String res = mvc.perform(body(post("/api/admin/login"), "{\"username\":\"admin\",\"password\":\"pw\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.expiresIn").value(3600)).andReturn().getResponse().getContentAsString();
        as("Bearer " + new ObjectMapper().readTree(res).get("accessToken").asText(), get("/api/admin/skills")).andExpect(status().isOk());
    }

    @Test
    void wrongLoginIsRefused() throws Exception {
        for (String b : new String[] {"{\"username\":\"admin\",\"password\":\"x\"}", "{\"username\":\"x\",\"password\":\"pw\"}", "{}"})
            error(mvc.perform(body(post("/api/admin/login"), b)), 401, "UNAUTHORIZED");
        error(mvc.perform(body(post("/api/admin/login"), "{")), 400, "BAD_REQUEST");
    }

    @Test
    void unsetAccountCannotLogInAndShortSecretFails() {
        String secret = "x".repeat(32);
        assertThrows(AgentException.class, () -> new AdminAuth("admin", "", secret).login("admin", "", "a"));
        assertThrows(AgentException.class, () -> new AdminAuth("admin", "pw", "").login("admin", "pw", "a"));
        assertThrows(IllegalStateException.class, () -> new AdminAuth("admin", "pw", "short"));
    }

    @Test
    void badTokensAreRefusedOnEveryAdminPath() throws Exception {
        String good = auth.issue(Instant.now().getEpochSecond() + 60), expired = auth.issue(Instant.now().getEpochSecond() - 1);
        String[] p = good.split("\\."), q = auth.issue(Instant.now().getEpochSecond() + 9999).split("\\.");
        String none = "eyJhbGciOiJub25lIn0." + p[1] + ".";
        for (String a : new String[] {null, "", "Bearer ", good, "Bearer " + expired, "Bearer " + p[0] + "." + q[1] + "." + p[2], "Bearer " + none})
            error(as(a, get("/api/admin/skills")), 401, "UNAUTHORIZED");
        for (String url : new String[] {"/api/admin/confirmations", "/api/admin/audit", "/api/admin/eval-runs/EV-1", "/api/admin/skills/hospital/tools"})
            error(mvc.perform(get(url)), 401, "UNAUTHORIZED");
        error(mvc.perform(body(put("/api/admin/skills/hospital/tools"), "{\"tools\":[]}")), 401, "UNAUTHORIZED");
    }

    @Test
    void skillsShowLatestVersionAndItsLastEval() throws Exception {
        db.sql("""
                INSERT INTO skill_version (skill_id, version, status, content, origin, created_at)
                SELECT skill_id, '9.9.9', 'blocked', content, 'admin', now() + interval '1 hour' FROM skill_version WHERE skill_id = 'hospital'""").update();
        db.sql("""
                INSERT INTO eval_run (run_id, skill_id, version, status, metrics, failures, finished_at) VALUES
                ('EV-1', 'hospital', '9.9.9', 'passed', '{"accuracy":0.9,"highRiskRecall":1.0}', '[]', '2026-12-17T11:20:00+09:00'),
                ('EV-2', 'hospital', '9.9.9', 'failed', '{"accuracy":0.79,"highRiskRecall":0.92}', '[{"caseId":"h-1"}]', '2026-12-17T11:40:00+09:00'),
                ('EV-3', 'hospital', '9.9.9', 'running', NULL, NULL, NULL)""").update();
        String version = skills.deployedVersion("welfare-center").orElseThrow();
        admin(get("/api/admin/skills")).andExpect(status().isOk()).andExpect(content().json("""
                {"items":[
                  {"skillId":"hospital","name":"병원 원무 창구","version":"9.9.9","deployState":"blocked","counters":["HP-001"],
                   "lastEval":{"runId":"EV-2","passed":false,"accuracy":0.79,"highRiskRecall":0.92,"finishedAt":"2026-12-17T11:40:00+09:00"}},
                  {"skillId":"welfare-center","name":"주민센터 복지 상담","version":"%s","deployState":"deployed","counters":["CC-003"]}],
                 "page":0,"size":20,"total":2}""".formatted(version), JsonCompareMode.STRICT));
        admin(get("/api/admin/skills?page=1&size=1")).andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].skillId").value("welfare-center")).andExpect(jsonPath("$.total").value(2));
        admin(get("/api/admin/eval-runs/EV-2")).andExpect(content().json("""
                {"runId":"EV-2","skillId":"hospital","version":"9.9.9","status":"failed","criteria":{"accuracyMin":0.85,"highRiskRecallMin":1.0},
                 "metrics":{"accuracy":0.79,"highRiskRecall":0.92},"failures":[{"caseId":"h-1"}]}""", JsonCompareMode.STRICT));
        admin(get("/api/admin/eval-runs/EV-3")).andExpect(jsonPath("$.metrics").doesNotExist());
        error(admin(get("/api/admin/eval-runs/EV-404")), 400, "BAD_REQUEST");
    }

    @Test
    void confirmationsFilterAndShape() throws Exception {
        db.sql("""
                INSERT INTO confirmation (session_id, confirm_id, caption_id, items, outcome, picks, responded_ms, needs_review, created_at) VALUES
                (?, 'CF-0007-001', 'C-1', '[{"itemId":"w0","reason":"high_risk","highRiskType":"benefit","candidates":[{"candId":"c1","gloss":"장애인연금"},{"candId":"c2","gloss":"장애수당"}]}]',
                 'confirmed', '[{"itemId":"w0","candId":"c1","gloss":"장애인연금"}]', 5190, false, '2026-12-17T00:00:00+09:00'),
                (?, 'CF-0007-002', 'C-2', '[]', 'timeout', '[]', NULL, true, '2026-12-17T23:59:59+09:00'),
                (?, 'CF-0007-003', 'C-3', '[]', NULL, NULL, NULL, false, '2026-12-17T12:00:00+09:00')""").params(SID, SID, SID).update();
        admin(get("/api/admin/confirmations?outcome=confirmed&skillId=welfare-center&needsReview=false")).andExpect(content().json("""
                {"items":[{"confirmId":"CF-0007-001","sessionId":"S-20261217-0007","skillId":"welfare-center","at":"2026-12-17T00:00:00+09:00",
                  "items":[{"reason":"high_risk","highRiskType":"benefit","candidates":["장애인연금","장애수당"]}],
                  "picked":["장애인연금"],"outcome":"confirmed","respondedMs":5190,"needsReview":false}],"page":0,"size":20,"total":1}""", JsonCompareMode.STRICT));
        admin(get("/api/admin/confirmations?from=2026-12-17&to=2026-12-17")).andExpect(jsonPath("$.total").value(2))
                .andExpect(jsonPath("$.items[0].confirmId").value("CF-0007-002")).andExpect(jsonPath("$.items[0].respondedMs").doesNotExist());
        for (String q : new String[] {"from=2026-12-18", "to=2026-12-16", "skillId=hospital", "outcome=' OR 1=1 --"})
            admin(get("/api/admin/confirmations").queryParam(q.split("=", 2)[0], q.split("=", 2)[1])).andExpect(jsonPath("$.total").value(0));
        for (String q : new String[] {"from=abc", "size=0", "size=101", "page=-1", "page=x"})
            error(admin(get("/api/admin/confirmations?" + q)), 400, "BAD_REQUEST");
    }

    @Test
    void toolChangeAppliesToCallsAndIsAudited() throws Exception {
        var hospital = skills.deployed("hospital").orElseThrow();
        var json = new ObjectMapper();
        assertThrows(AgentException.class, () -> tools.call(SID, hospital, "welfare.search", json.createObjectNode(), json::createObjectNode));
        admin(get("/api/admin/skills/hospital/tools")).andExpect(content().json("""
                {"skillId":"hospital","tools":[{"tool":"docs.search","allowed":true,"description":"참고 문서 검색"},
                 {"tool":"welfare.detail","allowed":false,"description":"복지서비스 상세 조회"},{"tool":"welfare.search","allowed":false,"description":"복지서비스 검색"}]}""", JsonCompareMode.STRICT));

        admin(body(put("/api/admin/skills/hospital/tools"), "{\"tools\":[{\"tool\":\"welfare.search\",\"allowed\":true},{\"tool\":\"docs.search\",\"allowed\":true}]}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.tools[2].allowed").value(true));
        tools.call(SID, hospital, "welfare.search", json.createObjectNode(), json::createObjectNode);
        // docs.search 는 원래 허용이라 바뀐 게 아니다
        assertEquals("welfare.search", db.sql("SELECT detail->>'tool' FROM audit_log WHERE actor = 'admin' AND action = 'skill.tools.put' AND skill_id = 'hospital'").query(String.class).single());

        admin(body(put("/api/admin/skills/hospital/tools"), "{\"tools\":[{\"tool\":\"docs.search\",\"allowed\":false}]}")).andExpect(status().isOk());
        assertThrows(AgentException.class, () -> tools.call(SID, hospital, "docs.search", json.createObjectNode(), json::createObjectNode));

        admin(get("/api/admin/audit")).andExpect(jsonPath("$.total").value(3))
                .andExpect(jsonPath("$.items[0].tool").value("docs.search")).andExpect(jsonPath("$.items[0].allowed").value(false))
                .andExpect(jsonPath("$.items[1].tool").value("welfare.search")).andExpect(jsonPath("$.items[1].allowed").value(true))
                .andExpect(jsonPath("$.items[1].resultCount").value(1)).andExpect(jsonPath("$.items[1].sessionId").value(SID));
    }

    @Test
    void badToolChangesAreRefused() throws Exception {
        for (String b : new String[] {"{}", "{\"tools\":[{\"tool\":\"rm\",\"allowed\":true}]}", "{\"tools\":[{\"tool\":\"docs.search\"}]}"})
            error(admin(body(put("/api/admin/skills/hospital/tools"), b)), 400, "BAD_REQUEST");
        error(admin(get("/api/admin/skills/none/tools")), 400, "BAD_REQUEST");
    }

    @Test
    void adminReadsAnyJournalAndItIsAudited() throws Exception {
        journal(null);
        error(as("Bearer x", get("/api/sessions/" + SID + "/journal")), 401, "UNAUTHORIZED");
        admin(get("/api/sessions/" + SID + "/journal")).andExpect(status().isOk());
        assertEquals(1L, db.sql("SELECT count(*) FROM audit_log WHERE actor = 'admin' AND action = 'journal.read' AND session_id = ?").param(SID).query(Long.class).single());
    }

    @Test
    void preflightPassesWithoutToken() throws Exception {
        mvc.perform(options("/api/admin/skills/hospital/tools").header("Origin", "https://ok.test").header("Access-Control-Request-Method", "PUT")
                        .header("Access-Control-Request-Headers", "Authorization, Content-Type"))
                .andExpect(status().isOk()).andExpect(header().string("Access-Control-Allow-Origin", "https://ok.test"));
    }

    ResultActions login(String address, String password) throws Exception {
        return mvc.perform(body(post("/api/admin/login"), "{\"username\":\"admin\",\"password\":\"" + password + "\"}").with(r -> { r.setRemoteAddr(address); return r; }));
    }

    @Test
    void fiveWrongLoginsBlockThatAddressOnly() throws Exception {
        for (int i = 0; i < 4; i++) error(login("10.0.0.1", "x"), 401, "UNAUTHORIZED");
        login("10.0.0.1", "pw").andExpect(status().isOk()); // 맞으면 다시 0부터
        for (int i = 0; i < 5; i++) error(login("10.0.0.1", "x"), 401, "UNAUTHORIZED");
        error(login("10.0.0.1", "pw"), 429, "RATE_LIMITED");
        login("10.0.0.2", "pw").andExpect(status().isOk());
    }

    @Test
    void blockEndsAfterOneMinute() {
        var l = new LoginLimiter();
        for (int i = 0; i < LoginLimiter.MAX; i++) l.attempt("a", 1000 + i);
        assertThrows(AgentException.class, () -> l.attempt("a", 1000 + LoginLimiter.WINDOW_MS - 1));
        l.attempt("a", 1000 + LoginLimiter.WINDOW_MS);
    }

    @Test
    void healthNeedsNoLoginAndReportsParts() throws Exception {
        mvc.perform(get("/health")).andExpect(status().isOk()).andExpect(content().json("""
                {"status":"degraded","components":{"db":"up","llm":"down","stt":"down","recognizer":"down"},"version":"1.0.0"}""", JsonCompareMode.STRICT));
    }
}
