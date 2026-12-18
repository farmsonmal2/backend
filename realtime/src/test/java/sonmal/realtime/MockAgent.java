package sonmal.realtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 에이전트 서버 흉내 (명세서 4.2, 4.3, 4.4, 4.8). 테스트와 `./gradlew mockAgent` 가 같이 쓴다.
 * 창구 CC-숫자는 모두 welfare-center 로 연결되고 CC-404 만 없는 창구다.
 */
public class MockAgent {
    private static final ObjectMapper JSON = new ObjectMapper();
    final List<String> calls = new CopyOnWriteArrayList<>(); // "METHOD path body"
    volatile boolean failSessions;
    private final HttpServer server;

    MockAgent(int port, String internalKey) throws IOException {
        server = HttpServer.create(new InetSocketAddress(port), 0);
        server.createContext("/", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            calls.add(ex.getRequestMethod() + " " + ex.getRequestURI().getPath() + " " + body);
            if (internalKey != null && !internalKey.equals(ex.getRequestHeaders().getFirst("X-Internal-Key"))) {
                reply(ex, 401, error("UNAUTHORIZED", "내부 키가 달라요."));
                return;
            }
            route(ex, body);
        });
        server.start();
    }

    int port() { return server.getAddress().getPort(); }

    void stop() { server.stop(0); }

    private void route(HttpExchange ex, String body) throws IOException {
        String m = ex.getRequestMethod(), p = ex.getRequestURI().getPath();
        if (m.equals("GET") && p.startsWith("/internal/counters/")) {
            String id = p.substring("/internal/counters/".length());
            if (!id.matches("CC-\\d+") || id.equals("CC-404")) reply(ex, 404, error("COUNTER_NOT_FOUND", "없는 창구예요."));
            else reply(ex, 200, "{\"counterId\":\"%s\",\"name\":\"테스트 창구 %s\",\"skillId\":\"welfare-center\",\"active\":true}".formatted(id, id));
        } else if (m.equals("GET") && p.equals("/internal/skills/welfare-center/vocab")) {
            reply(ex, 200, "{\"skillId\":\"welfare-center\",\"version\":\"1.0.0\",\"thresholds\":{\"tauMin\":0.35,\"tauLow\":0.70},\"vocab\":[],\"fingerspell\":{}}");
        } else if (m.equals("POST") && p.equals("/internal/sessions")) {
            if (failSessions) { reply(ex, 503, error("INTERNAL", "mock 실패")); return; }
            JsonNode req = JSON.readTree(body);
            reply(ex, 201, "{\"sessionId\":\"%s\",\"skill\":{\"skillId\":\"welfare-center\",\"name\":\"주민센터 복지 상담\",\"version\":\"1.0.0\"}}".formatted(req.path("sessionId").asText()));
        } else if (m.equals("POST") && p.matches("/internal/sessions/[^/]+/end")) {
            reply(ex, 202, "{\"sessionId\":\"%s\",\"journal\":\"pending\"}".formatted(p.split("/")[3]));
        } else {
            reply(ex, 404, error("BAD_REQUEST", "mock 에 없는 경로: " + m + " " + p));
        }
    }

    private static String error(String code, String message) {
        return "{\"code\":\"%s\",\"message\":\"%s\",\"retryable\":false}".formatted(code, message);
    }

    private static void reply(HttpExchange ex, int status, String json) throws IOException {
        byte[] b = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, b.length);
        ex.getResponseBody().write(b);
        ex.close();
    }

    public static void main(String[] args) throws IOException {
        var a = new MockAgent(8081, System.getenv("INTERNAL_KEY"));
        System.out.println("mock agent on :" + a.port());
    }
}
