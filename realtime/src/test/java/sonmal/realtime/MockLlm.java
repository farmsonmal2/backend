package sonmal.realtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

/**
 * vLLM 흉내 (명세서 7.2, /v1/chat/completions). glosses 를 이어 "…요." 로 끝낸다. keepAsIs 는 그대로 들어가서 검사를 통과한다.
 * 문장 만들기(gloss_to_korean)만 답하고 상담일지 요청은 500: 일지는 테스트에서 기록으로 정리된다.
 */
class MockLlm {
    private static final ObjectMapper JSON = new ObjectMapper();
    volatile boolean fails;
    private final HttpServer server;

    MockLlm() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", this::handle);
        server.start();
    }

    int port() { return server.getAddress().getPort(); }

    private void handle(HttpExchange ex) throws IOException {
        JsonNode user;
        try {
            user = JSON.readTree(JSON.readTree(ex.getRequestBody().readAllBytes()).at("/messages/1/content").asText());
        } catch (IOException e) {
            user = JSON.createObjectNode();
        }
        if (fails || !user.path("task").asText().equals("gloss_to_korean")) {
            reply(ex, 500, "{}");
            return;
        }
        var words = new StringBuilder();
        user.path("glosses").forEach(g -> words.append(words.isEmpty() ? "" : " ").append(g.asText()));
        String content = JSON.createObjectNode().put("text", words + "요.").toString();
        reply(ex, 200, JSON.createObjectNode().set("choices", JSON.createArrayNode().add(
                JSON.createObjectNode().set("message", JSON.createObjectNode().put("role", "assistant").put("content", content)))).toString());
    }

    private static void reply(HttpExchange ex, int status, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, b.length);
        try (var out = ex.getResponseBody()) { out.write(b); }
    }
}
