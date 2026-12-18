package sonmal.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.jdbc.JdbcTest;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ContextConfiguration;
import sonmal.agent.docs.DocIndex;
import sonmal.agent.guide.DocGuide;
import sonmal.agent.skill.SkillStore;
import sonmal.agent.tools.ToolGateway;
import sonmal.agent.tools.WelfareTools;
import sonmal.realtime.RealtimeApplication;

@JdbcTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({TestDb.class, DocIndex.class, SkillStore.class, AgentService.class, DocGuide.class, ToolGateway.class, WelfareTools.class})
@ComponentScan({"sonmal.agent.journal", "sonmal.agent.llm"})
@ContextConfiguration(classes = RealtimeApplication.class)
class AgentSessionTest {
    static final ObjectMapper JSON = new ObjectMapper();
    @Autowired JdbcClient db;
    @Autowired SkillStore store;
    @Autowired AgentService agent;

    @BeforeEach
    void skills() { store.load(); }

    static JsonNode json(String s) throws Exception { return JSON.readTree(s); }

    JsonNode start(String sid, String counter, String skill) throws Exception {
        return agent.startSession(json("""
                {"sessionId":"%s","counterId":"%s","skillId":"%s","deviceType":"monitor_web","startedAt":"2026-12-17T14:00:40+09:00"}""".formatted(sid, counter, skill)));
    }

    JsonNode verify(String sid, String caption, String words) throws Exception {
        return agent.verify(json("{\"sessionId\":\"%s\",\"captionId\":\"%s\",\"draftText\":\"x\",\"words\":%s}".formatted(sid, caption, words)));
    }

    static final String S1 = """
            [{"i":0,"top3":[{"gloss":"장애인연금","score":0.612},{"gloss":"장애수당","score":0.301},{"gloss":"상담","score":0.044}],"startMs":0,"endMs":900},
             {"i":1,"top3":[{"gloss":"상담","score":0.92},{"gloss":"신청","score":0.04},{"gloss":"오다","score":0.01}],"startMs":900,"endMs":1700}]""";

    @Test
    void startReturnsSkillAndIsIdempotent() throws Exception {
        JsonNode r = start("S-20261217-0007", "CC-003", "welfare-center");
        assertEquals("주민센터 복지 상담", r.at("/skill/name").asText());
        assertEquals("1.1.0", r.at("/skill/version").asText());
        assertEquals(r, start("S-20261217-0007", "CC-003", "welfare-center"));
        assertEquals(1L, db.sql("SELECT count(*) FROM session WHERE session_id = 'S-20261217-0007'").query(Long.class).single());
    }

    @Test
    void startRejectsWrongSkillOrCounter() {
        assertEquals("BAD_REQUEST", assertThrows(AgentException.class, () -> start("S-20261217-0008", "CC-003", "hospital")).code());
        assertEquals("COUNTER_NOT_FOUND", assertThrows(AgentException.class, () -> start("S-20261217-0009", "CC-999", "welfare-center")).code());
    }

    @Test
    void scenario1to2_confirmThenAskAgainOnlyWhenConfusing() throws Exception {
        start("S-20261217-0010", "CC-003", "welfare-center");
        JsonNode r = verify("S-20261217-0010", "C-0010-001", S1);
        assertEquals("confirm", r.get("decision").asText());
        assertEquals("CF-0010-001", r.get("confirmId").asText());
        assertEquals(15000, r.get("timeoutMs").asInt());

        JsonNode res = agent.confirmationResult("CF-0010-001", json("""
                {"sessionId":"S-20261217-0010","captionId":"C-0010-001","outcome":"confirmed","picks":[{"itemId":"w0","candId":"c1","gloss":"장애인연금"}],"respondedMs":5190}"""));
        assertFalse(res.get("needsReview").asBoolean());
        assertEquals("confirmed", db.sql("SELECT outcome FROM confirmation WHERE session_id = 'S-20261217-0010' AND confirm_id = 'CF-0010-001'").query(String.class).single());

        // 시나리오 4: 확인한 단어, 헷갈리는 후보 없음 → 다시 안 물음
        assertEquals("pass", verify("S-20261217-0010", "C-0010-002", """
                [{"i":0,"top3":[{"gloss":"장애인연금","score":0.90},{"gloss":"장애수당","score":0.05},{"gloss":"얼마","score":0.02}],"startMs":0,"endMs":900}]""").get("decision").asText());
        // 시나리오 2: 장애수당이 0.30 → 다시 물음, 번호는 002
        JsonNode again = verify("S-20261217-0010", "C-0010-003", """
                [{"i":0,"top3":[{"gloss":"장애인연금","score":0.60},{"gloss":"장애수당","score":0.30},{"gloss":"받다","score":0.02}],"startMs":0,"endMs":900}]""");
        assertEquals("CF-0010-002", again.get("confirmId").asText());
    }

    @Test
    void timeoutNeedsReviewAndResultOnlyOnce() throws Exception {
        start("S-20261217-0011", "CC-003", "welfare-center");
        verify("S-20261217-0011", "C-0011-001", S1);
        String body = """
                {"sessionId":"S-20261217-0011","captionId":"C-0011-001","outcome":"timeout","picks":[]}""";
        assertTrue(agent.confirmationResult("CF-0011-001", json(body)).get("needsReview").asBoolean());
        assertEquals("BAD_REQUEST", assertThrows(AgentException.class, () -> agent.confirmationResult("CF-0011-001", json(body))).code());
        // timeout 이면 확인함에 안 들어가서 다음 문장에서 또 묻는다
        assertEquals("confirm", verify("S-20261217-0011", "C-0011-002", S1).get("decision").asText());
    }

    @Test
    void unknownSession() {
        assertEquals("SESSION_NOT_FOUND", assertThrows(AgentException.class, () -> verify("S-20261217-9999", "C-1", S1)).code());
    }
}
