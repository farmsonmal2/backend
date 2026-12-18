package sonmal.agent.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.spec.McpSchema;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import sonmal.agent.TestDb;
import sonmal.realtime.RealtimeApplication;

/** 공식 MCP 클라이언트로 실제 /mcp 에 붙는다. */
@SpringBootTest(classes = RealtimeApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "sonmal.internal-key=k")
@Import(TestDb.class)
class McpServerTest {
    @LocalServerPort int port;
    @Autowired JdbcClient db;

    McpSyncClient client(String skillId) {
        var c = McpClient.sync(HttpClientStreamableHttpTransport.builder("http://localhost:" + port)
                .customizeRequest(r -> { r.header("X-Internal-Key", "k"); if (skillId != null) r.header("X-Skill-Id", skillId); }).build()).build();
        c.initialize();
        return c;
    }

    static McpSchema.CallToolResult call(McpSyncClient c, String tool, Map<String, Object> args) {
        return c.callTool(new McpSchema.CallToolRequest(tool, args));
    }

    static String text(McpSchema.CallToolResult r) {
        return ((McpSchema.TextContent) r.content().get(0)).text();
    }

    List<String> audit() {
        return db.sql("SELECT skill_id || ' ' || action || ' ' || allowed FROM audit_log WHERE actor = 'mcp' ORDER BY id").query(String.class).list();
    }

    @Test
    void toolsGoThroughSkillPermissionAndAudit() throws Exception {
        try (var welfare = client("welfare-center"); var hospital = client("hospital"); var none = client(null)) {
            assertEquals(List.of("docs.search", "welfare.detail", "welfare.search"), welfare.listTools().tools().stream().map(McpSchema.Tool::name).sorted().toList());

            var found = call(welfare, "docs.search", Map.of("skillId", "welfare-center", "query", "장애인연금 구비서류", "topK", 2));
            assertFalse(Boolean.TRUE.equals(found.isError()), text(found));
            JsonNode items = new ObjectMapper().readTree(text(found)).get("items");
            assertEquals(2, items.size());
            for (String k : new String[] {"path", "heading", "text", "score"}) assertTrue(items.get(0).has(k), k);

            // 상담이 없으니 세션당 횟수(5번)로 막히지 않는다
            for (int i = 0; i < 6; i++) assertFalse(Boolean.TRUE.equals(call(welfare, "welfare.search", Map.of("query", "장애인연금")).isError()));

            var denied = call(hospital, "welfare.search", Map.of("query", "장애인연금"));
            assertTrue(denied.isError());
            assertTrue(text(denied).contains("hospital 에서 welfare.search 은 쓸 수 없어요"), text(denied));
            assertTrue(call(hospital, "docs.search", Map.of("skillId", "welfare-center", "query", "x")).isError());

            var log = audit();
            assertEquals(8, log.size(), log.toString());
            assertEquals("welfare-center tool:docs.search true", log.get(0));
            assertEquals("hospital tool:welfare.search false", log.get(7));

            assertTrue(call(none, "welfare.search", Map.of("query", "x")).isError());
            assertTrue(call(welfare, "welfare.search", Map.of("query", "x", "size", 101)).isError());
            assertTrue(call(welfare, "welfare.search", Map.of("query", " ")).isError());
            assertEquals(8, audit().size());
        }
    }

    @Test
    void keyIsRequired() throws Exception {
        for (String key : new String[] {null, "", "wrong"})
            for (String path : new String[] {"/mcp", "/mcp/"}) {
                var req = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).header("Content-Type", "application/json")
                        .header("Accept", "application/json, text/event-stream")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}"));
                if (key != null) req.header("X-Internal-Key", key);
                var res = HttpClient.newHttpClient().send(req.build(), BodyHandlers.ofString());
                assertEquals(401, res.statusCode());
                assertTrue(res.body().contains("UNAUTHORIZED"));
            }
    }
}
