package sonmal.realtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.handler.TextWebSocketHandler;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "sonmal.device-tokens=officer:CC-003:tok-o,tablet:CC-003:tok-t")
class GatewayTest {
    static final ObjectMapper JSON = new ObjectMapper();
    @LocalServerPort int port;

    static class Client extends TextWebSocketHandler {
        final LinkedBlockingQueue<JsonNode> in = new LinkedBlockingQueue<>();
        final CompletableFuture<CloseStatus> closed = new CompletableFuture<>();
        WebSocketSession ws;

        @Override protected void handleTextMessage(WebSocketSession s, TextMessage m) throws Exception { in.add(JSON.readTree(m.getPayload())); }
        @Override public void afterConnectionClosed(WebSocketSession s, CloseStatus st) { closed.complete(st); }
        JsonNode next() throws Exception { return in.poll(5, TimeUnit.SECONDS); }
    }

    Client connect(String query) throws Exception {
        var c = new Client();
        c.ws = new StandardWebSocketClient().execute(c, new WebSocketHttpHeaders(), URI.create("ws://localhost:" + port + "/ws?" + query)).get(5, TimeUnit.SECONDS);
        return c;
    }

    static Set<String> keys(JsonNode n) { var s = new HashSet<String>(); n.fieldNames().forEachRemaining(s::add); return s; }

    @Test
    void helloMatchesContractExample() throws Exception {
        var c = connect("role=officer&counter=CC-003&token=tok-o");
        JsonNode hello = c.next();
        JsonNode example = JSON.readTree(Files.readString(Path.of("../contracts/examples/hello.json")));
        assertEquals(keys(example), keys(hello));
        assertEquals(keys(example.get("payload")), keys(hello.get("payload")));
        assertEquals(keys(example.at("/payload/config")), keys(hello.at("/payload/config")));
        assertEquals(1, hello.get("seq").asInt());
        c.ws.close();
    }

    @Test
    void badTokenIsClosedWith4001() throws Exception {
        var c = connect("role=officer&counter=CC-003&token=wrong");
        assertEquals(4001, c.closed.get(5, TimeUnit.SECONDS).getCode());
    }

    @Test
    void secondConnectionReplacesFirst() throws Exception {
        var first = connect("role=tablet&counter=CC-003&token=tok-t");
        first.next(); // hello
        var second = connect("role=tablet&counter=CC-003&token=tok-t");
        assertEquals(4009, first.closed.get(5, TimeUnit.SECONDS).getCode());
        assertEquals("hello", second.next().get("type").asText());
        second.ws.close();
    }

    @Test
    void peerStatusReachesOfficerWhenTabletJoinsAndLeaves() throws Exception {
        var officer = connect("role=officer&counter=CC-003&token=tok-o");
        officer.next(); // hello
        officer.next(); // peer.status (자기 자신)
        var tablet = connect("role=tablet&counter=CC-003&token=tok-t");
        JsonNode joined = officer.next();
        assertEquals("peer.status", joined.get("type").asText());
        assertTrue(joined.at("/payload/tablet").asBoolean());
        tablet.ws.close();
        while (true) { // 태블릿 쪽 입장 알림이 먼저 올 수 있어 끊김 알림까지 읽는다
            JsonNode n = officer.next();
            if (!n.at("/payload/tablet").asBoolean(true)) break;
        }
        officer.ws.close();
    }

    @Test
    void pingGetsPongAndGarbageGetsError() throws Exception {
        var c = connect("role=officer&counter=CC-003&token=tok-o");
        c.next(); c.next();
        c.ws.sendMessage(new TextMessage("{\"type\":\"ping\",\"v\":1,\"seq\":1,\"ts\":1,\"payload\":{}}"));
        assertEquals("pong", c.next().get("type").asText());
        c.ws.sendMessage(new TextMessage("not json"));
        assertEquals("BAD_MESSAGE", c.next().at("/payload/code").asText());
        c.ws.sendMessage(new TextMessage("{\"type\":\"nope.x\",\"v\":1,\"seq\":9,\"ts\":1,\"payload\":{}}"));
        JsonNode err = c.next();
        assertEquals("BAD_EVENT_TYPE", err.at("/payload/code").asText());
        assertEquals(9, err.at("/payload/refSeq").asInt());
        c.ws.close();
    }
}
