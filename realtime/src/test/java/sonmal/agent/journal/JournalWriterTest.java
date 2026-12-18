package sonmal.agent.journal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.jdbc.JdbcTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ContextConfiguration;
import sonmal.agent.RealtimePort;
import sonmal.agent.TestDb;
import sonmal.agent.llm.Llm;
import sonmal.agent.skill.SkillFolder;
import sonmal.realtime.RealtimeApplication;

/** vLLM 자리에 같은 모양으로 답하는 가짜 HTTP 서버를 둔다. */
@JdbcTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import(TestDb.class)
@ContextConfiguration(classes = RealtimeApplication.class)
class JournalWriterTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final JsonNode SKILL = SkillFolder.read(Path.of("../skills/welfare-center"));
    static final String SID = "S-20261217-0007";
    @Autowired JdbcClient db;
    HttpServer server;
    int status = 200;
    String answer;
    final AtomicReference<JsonNode> asked = new AtomicReference<>();
    final RealtimePort realtime = mock(RealtimePort.class);

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", ex -> {
            asked.set(JSON.readTree(ex.getRequestBody()));
            var body = JSON.createObjectNode();
            body.putArray("choices").addObject().putObject("message").put("content", answer);
            byte[] b = body.toString().getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(status, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        server.start();
        db.sql("INSERT INTO skill (skill_id, name) VALUES ('welfare-center', 'x') ON CONFLICT DO NOTHING").update();
        db.sql("INSERT INTO skill_version (skill_id, version, status, content, origin) VALUES ('welfare-center', '0.0.1', 'draft', '{}', 'folder')").update();
        db.sql("INSERT INTO counter (counter_id, name, skill_id) VALUES ('CC-J', 'x', 'welfare-center')").update();
        db.sql("INSERT INTO session (session_id, counter_id, skill_id, skill_version, device_type, started_at) VALUES (?, 'CC-J', 'welfare-center', '0.0.1', 'monitor_web', now())").param(SID).update();
    }

    @AfterEach
    void stop() { server.stop(0); }

    void turn(String id, String speaker, String text) {
        db.sql("INSERT INTO turn (session_id, turn_id, speaker, text) VALUES (?, ?, ?, ?)").params(SID, id, speaker, text).update();
    }

    @SuppressWarnings("unchecked")
    String write(String url, String answerText) throws Exception {
        answer = JSON.createObjectNode().put("text", answerText).toString();
        ObjectProvider<RealtimePort> port = mock(ObjectProvider.class);
        when(port.getObject()).thenReturn(realtime);
        var guide = JSON.readTree("""
                {"intent":{"code":"apply_disability_pension","label":"장애인연금 신청"},"cards":[
                 {"name":"신분증","source":"skill_doc","sourceRef":"a#b"},{"name":"신분증","source":"skill_doc","sourceRef":"c#d"}]}""");
        new JournalWriter(db, new Llm(url, "sonmal-ko", ""), port).write(SID, SKILL, List.of(guide));
        verify(realtime).push(eq(SID), eq("officer"), eq("journal.ready"), any());
        assertEquals(1, db.sql("SELECT jsonb_array_length(docs) FROM journal").query(Integer.class).single(), "같은 서류는 한 번만");
        return db.sql("SELECT summary FROM journal WHERE session_id = ? AND journal_id = 'J-0007'").param(SID).query(String.class).single();
    }

    String url() { return "http://127.0.0.1:" + server.getAddress().getPort(); }

    @Test
    void storesMaskedLlmSummary() throws Exception {
        turn("T-0007-001", "deaf", "장애인연금을 신청하려고 왔어요.");
        turn("T-0007-002", "officer", "신분증 가져오셨나요? 01012345678");
        String s = write(url(), "장애인연금 신청을 문의함. 신분증을 안내함. 연락처 01012345678.");
        assertEquals("장애인연금 신청을 문의함. 신분증을 안내함. 연락처 [전화번호].", s);
        assertEquals("sonmal-ko", asked.get().get("model").asText());
        JsonNode user = JSON.readTree(asked.get().at("/messages/1/content").asText());
        assertEquals("장애인연금을 신청하려고 왔어요.", user.at("/turns/0/text").asText());
        assertEquals("장애인연금 신청", user.at("/intents/0").asText());
    }

    @Test
    void inventedBenefitFallsBack() throws Exception {
        turn("T-0007-001", "deaf", "장애인연금을 신청하려고 왔어요.");
        String s = write(url(), "장애수당 신청을 문의함.");
        assertTrue(s.startsWith("장애인연금 신청 상담이에요. 안내한 내용: 신분증. (AI 요약을"), s);
    }

    @Test
    void llmErrorFallsBack() throws Exception {
        turn("T-0007-001", "deaf", "안녕하세요.");
        status = 500;
        assertTrue(write(url(), "x").contains("AI 요약을 만들지 못해"));
    }

    @Test
    void unsetLlmFallsBack() throws Exception {
        turn("T-0007-001", "deaf", "안녕하세요.");
        assertTrue(write("", "x").contains("AI 요약을 만들지 못해"));
        assertNull(asked.get());
    }

    @Test
    void noTurnsSkipsLlm() throws Exception {
        assertEquals("대화 없이 끝난 상담이에요.", write(url(), "지어낸 요약"));
        assertNull(asked.get());
    }

    @Test
    void problemFindsInventedNumbers() {
        assertNotNull(JournalWriter.problem("30만원을 안내함.", "얼마 받아요?", SKILL.path("vocab")));
        assertNull(JournalWriter.problem("30만원을 안내함.", "30만원이에요", SKILL.path("vocab")));
        assertNotNull(JournalWriter.problem("", "x", SKILL.path("vocab")));
        assertFalse(SKILL.path("vocab").isEmpty());
    }

    @Test
    void upChecksServer() {
        server.createContext("/v1/models", ex -> { ex.sendResponseHeaders(status, -1); ex.close(); });
        assertTrue(new Llm(url(), "m", "").up());
        status = 500;
        assertFalse(new Llm(url(), "m", "").up());
        assertFalse(new Llm("", "m", "").up());
    }
}
