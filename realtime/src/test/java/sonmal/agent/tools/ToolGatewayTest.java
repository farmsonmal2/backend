package sonmal.agent.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.jdbc.JdbcTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ContextConfiguration;
import sonmal.agent.AgentException;
import sonmal.agent.TestDb;
import sonmal.agent.skill.SkillFolder;
import sonmal.realtime.RealtimeApplication;

@JdbcTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({TestDb.class, ToolGateway.class})
@ContextConfiguration(classes = RealtimeApplication.class)
class ToolGatewayTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final JsonNode WELFARE = SkillFolder.read(Path.of("../skills/welfare-center"));
    static final JsonNode HOSPITAL = SkillFolder.read(Path.of("../skills/hospital"));
    @Autowired ToolGateway tools;
    @Autowired JdbcClient db;

    JsonNode args(String q) { return JSON.createObjectNode().put("query", q); }

    @Test
    void allowedCallRunsAndIsAudited() {
        JsonNode r = tools.call("S-1", WELFARE, "welfare.search", args("장애인연금"), () -> JSON.createObjectNode().set("items", JSON.createArrayNode().add(1).add(2)));
        assertEquals(2, r.get("items").size());
        var row = db.sql("SELECT action, allowed, detail->>'resultCount' FROM audit_log WHERE session_id = 'S-1'").query((rs, n) -> rs.getString(1) + rs.getBoolean(2) + rs.getString(3)).single();
        assertEquals("tool:welfare.searchtrue2", row);
    }

    @Test
    void hospitalCannotCallWelfareAndWorkNeverRuns() {
        var ran = new AtomicInteger();
        var e = assertThrows(AgentException.class, () -> tools.call("S-2", HOSPITAL, "welfare.search", args("진료비 지원"), () -> { ran.incrementAndGet(); return JSON.createObjectNode(); }));
        assertEquals("TOOL_NOT_ALLOWED", e.code());
        assertEquals(0, ran.get());
        assertFalse(db.sql("SELECT allowed FROM audit_log WHERE session_id = 'S-2'").query(Boolean.class).single());
    }

    @Test
    void maxCallsPerSessionAndForget() {
        for (int i = 0; i < 5; i++) tools.call("S-3", WELFARE, "welfare.detail", args("x"), JSON::createObjectNode);
        assertThrows(AgentException.class, () -> tools.call("S-3", WELFARE, "welfare.detail", args("x"), JSON::createObjectNode));
        tools.forget("S-3");
        assertTrue(tools.call("S-3", WELFARE, "welfare.detail", args("x"), JSON::createObjectNode).isObject());
    }

    @Test
    void argsAreMaskedInAudit() {
        tools.call("S-4", WELFARE, "docs.search", args("010-1234-5678 연락"), JSON::createObjectNode);
        String d = db.sql("SELECT detail->>'args' FROM audit_log WHERE session_id = 'S-4'").query(String.class).single();
        assertTrue(d.contains("[전화번호]") && !d.contains("1234"), d);
    }
}
