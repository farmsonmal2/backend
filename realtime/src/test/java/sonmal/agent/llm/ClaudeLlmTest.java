package sonmal.agent.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Claude API 자리에 같은 모양으로 답하는 가짜 서버를 두고 요청 모양을 본다. */
class ClaudeLlmTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final String SCHEMA = "{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\"}},\"required\":[\"text\"],\"additionalProperties\":false}";
    HttpServer server;
    JsonNode asked;
    String apiKey, stop = "end_turn";
    int status = 200;
    long delayMs;
    final AtomicInteger calls = new AtomicInteger();

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/v1/messages", ex -> {
            calls.incrementAndGet();
            asked = JSON.readTree(ex.getRequestBody());
            apiKey = ex.getRequestHeaders().getFirst("Authorization");
            try { Thread.sleep(delayMs); } catch (InterruptedException e) { return; }
            byte[] b = (status == 200 ? """
                    {"id":"msg_1","type":"message","role":"assistant","model":"claude-opus-5-5","stop_reason":"%s","stop_sequence":null,
                     "content":[{"type":"thinking","thinking":"","signature":"s"},{"type":"text","text":"{\\"text\\":\\"안녕하세요.\\"}"}],
                     "usage":{"input_tokens":1,"output_tokens":1}}""".formatted(stop)
                    : "{\"type\":\"error\",\"error\":{\"type\":\"invalid_request_error\",\"message\":\"credit balance is too low\"}}").getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(status, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        server.start();
    }

    @AfterEach
    void stop() { server.stop(0); }

    Llm llm() { return new Llm("http://127.0.0.1:" + server.getAddress().getPort(), "claude-opus-5-5", "k"); }

    JsonNode ask(Duration limit) throws IOException {
        return llm().json("규칙", JSON.createObjectNode().put("task", "t"), SCHEMA, 128, limit);
    }

    @Test
    void sendsMessagesApiRequestAndReadsJsonAnswer() throws Exception {
        assertEquals("안녕하세요.", ask(Duration.ofSeconds(5)).get("text").asText());
        assertEquals("Bearer k", apiKey);
        assertEquals("claude-opus-5-5", asked.get("model").asText());
        assertEquals("low", asked.at("/output_config/effort").asText());
        assertEquals("json_schema", asked.at("/output_config/format/type").asText());
        assertEquals(JSON.readTree(SCHEMA), asked.at("/output_config/format/schema"));
        assertEquals("규칙", asked.get("system").asText());
        assertFalse(asked.has("temperature"), "이 모델은 temperature 를 거부한다");
    }

    @Test
    void failuresBecomeIOExceptionWithoutRetry() {
        status = 400;
        assertTrue(assertThrows(IOException.class, () -> ask(Duration.ofSeconds(5))).getMessage().contains("credit"));
        assertEquals(1, calls.get());
        status = 200;
        stop = "refusal";
        assertThrows(IOException.class, () -> ask(Duration.ofSeconds(5)));
        stop = "max_tokens";
        assertThrows(IOException.class, () -> ask(Duration.ofSeconds(5)));
    }

    @Test
    void timeLimitIsKept() {
        delayMs = 3000;
        long t = System.nanoTime();
        assertThrows(IOException.class, () -> ask(Duration.ofMillis(500)));
        assertTrue((System.nanoTime() - t) / 1_000_000 < 2000);
        assertEquals(1, calls.get());
    }

    @Test
    void configuredByKeyForClaudeAndByUrlForVllm() {
        assertTrue(new Llm("", "claude-opus-5-5", "k").configured());
        assertFalse(new Llm("", "claude-opus-5-5", "").configured());
        assertFalse(new Llm("", "sonmal-ko", "k").configured());
        assertTrue(new Llm("http://llm:8000", "sonmal-ko", "").configured());
    }
}
