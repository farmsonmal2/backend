package sonmal.realtime;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import org.springframework.web.util.UriComponentsBuilder;

/** /ws 연결: 토큰 인증, hello, peer.status, ping/pong (명세서 2장). 세션·인식 이벤트는 아직 없다. */
@Component
public class GatewayHandler extends TextWebSocketHandler {
    private static final Logger log = LoggerFactory.getLogger(GatewayHandler.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final CloseStatus UNAUTHORIZED = new CloseStatus(4001, "UNAUTHORIZED");
    private static final CloseStatus REPLACED = new CloseStatus(4009, "REPLACED");

    /** 서버→클라이언트 seq 는 연결마다 1부터. */
    private record Conn(String role, String counter, WebSocketSession ws, AtomicLong seq) {}

    private final Map<String, String> tokens = new HashMap<>(); // "role:counter" -> token
    private final Map<String, Conn> conns = new ConcurrentHashMap<>(); // "role:counter" -> 현재 연결

    GatewayHandler(@Value("${sonmal.device-tokens}") String deviceTokens) {
        for (String e : deviceTokens.split(",")) {
            String[] p = e.trim().split(":", 3);
            if (p.length == 3) tokens.put(p[0] + ":" + p[1], p[2]);
        }
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession raw) throws IOException {
        var q = UriComponentsBuilder.fromUri(raw.getUri()).build().getQueryParams();
        String role = q.getFirst("role"), counter = q.getFirst("counter"), token = q.getFirst("token");
        String key = role + ":" + counter;
        String expected = tokens.get(key);
        boolean ok = expected != null && token != null
                && MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), token.getBytes(StandardCharsets.UTF_8));
        if (!ok) {
            raw.close(UNAUTHORIZED);
            return;
        }
        // shortcut: 창구명·Skill 은 임시 값, agent 의 GET /internal/counters 연동 때 교체
        var conn = new Conn(role, counter, new ConcurrentWebSocketSessionDecorator(raw, 5_000, 256 * 1024), new AtomicLong());
        raw.getAttributes().put("conn", conn);
        Conn old = conns.put(key, conn);
        if (old != null) old.ws.close(REPLACED);

        var hello = JSON.createObjectNode();
        hello.put("role", role);
        hello.putObject("counter").put("counterId", counter).put("name", counter);
        hello.putObject("skill").put("skillId", "welfare-center").put("name", "주민센터 복지 상담").put("version", "1.0.0");
        peer(hello.putObject("peer"), counter);
        hello.putObject("config").put("kpFpsActive", 30).put("kpFpsIdle", 2).put("confirmTimeoutMs", 15000)
                .put("pingIntervalMs", 10000).put("serverTs", System.currentTimeMillis());
        send(conn, "hello", hello);
        broadcastPeer(counter);
    }

    @Override
    protected void handleTextMessage(WebSocketSession raw, TextMessage text) {
        Conn c = (Conn) raw.getAttributes().get("conn");
        if (c == null) return;
        JsonNode msg;
        try {
            msg = JSON.readTree(text.getPayload());
        } catch (JsonProcessingException e) {
            error(c, "BAD_MESSAGE", "JSON 을 읽을 수 없어요.", null);
            return;
        }
        JsonNode seq = msg.get("seq");
        Long refSeq = seq != null && seq.isIntegralNumber() ? seq.asLong() : null;
        if (!msg.path("type").isTextual() || msg.path("v").asInt() != 1 || !msg.path("payload").isObject()) {
            error(c, "BAD_MESSAGE", "type, v=1, payload 가 필요해요.", refSeq);
            return;
        }
        switch (msg.get("type").asText()) {
            case "ping" -> send(c, "pong", JSON.createObjectNode().put("serverTs", System.currentTimeMillis()));
            default -> error(c, "BAD_EVENT_TYPE", "아직 지원하지 않는 이벤트예요.", refSeq);
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession raw, CloseStatus status) {
        Conn c = (Conn) raw.getAttributes().get("conn");
        // 교체당한 옛 연결은 새 연결을 지우지 않는다
        if (c != null && conns.remove(c.role + ":" + c.counter, c)) broadcastPeer(c.counter);
    }

    private void peer(ObjectNode into, String counter) {
        into.put("officer", conns.containsKey("officer:" + counter)).put("tablet", conns.containsKey("tablet:" + counter));
    }

    private void broadcastPeer(String counter) {
        for (String role : new String[] {"officer", "tablet"}) {
            Conn c = conns.get(role + ":" + counter);
            if (c != null) {
                var p = JSON.createObjectNode();
                peer(p, counter);
                send(c, "peer.status", p);
            }
        }
    }

    private void error(Conn c, String code, String message, Long refSeq) {
        var p = JSON.createObjectNode().put("code", code).put("message", message).put("retryable", false);
        if (refSeq != null) p.put("refSeq", refSeq);
        send(c, "error", p);
    }

    private void send(Conn c, String type, ObjectNode payload) {
        var m = JSON.createObjectNode().put("type", type).put("v", 1).put("seq", c.seq.incrementAndGet())
                .put("ts", System.currentTimeMillis());
        m.set("payload", payload);
        try {
            c.ws.sendMessage(new TextMessage(m.toString()));
        } catch (IOException | RuntimeException e) {
            log.warn("send {} to {}:{} failed: {}", type, c.role, c.counter, e.toString());
        }
    }
}
