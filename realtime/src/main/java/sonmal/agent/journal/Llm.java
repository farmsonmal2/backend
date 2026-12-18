package sonmal.agent.journal;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** vLLM 의 OpenAI 호환 API (명세서 7.2 와 같은 서버). */
@Component
class Llm {
    private static final ObjectMapper JSON = new ObjectMapper();
    // vLLM(uvicorn)은 HTTP/2 업그레이드 요청을 못 받는다
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(3)).build();
    private final String url, model, key;

    Llm(@Value("${sonmal.llm-url}") String url, @Value("${sonmal.llm-model}") String model, @Value("${sonmal.llm-key}") String key) {
        this.url = url;
        this.model = model;
        this.key = key;
    }

    /** 답은 {"text": "..."} 모양으로 강제하고 text 만 돌려준다. */
    String text(String system, JsonNode user) throws IOException {
        if (url.isBlank()) throw new IOException("LLM_URL 이 비어 있어요");
        ObjectNode body = JSON.createObjectNode().put("model", model).put("temperature", 0).put("max_tokens", 400);
        var messages = body.putArray("messages");
        messages.addObject().put("role", "system").put("content", system);
        messages.addObject().put("role", "user").put("content", user.toString());
        body.set("response_format", JSON.readTree("""
                {"type":"json_schema","json_schema":{"name":"answer","strict":true,"schema":
                 {"type":"object","properties":{"text":{"type":"string"}},"required":["text"],"additionalProperties":false}}}"""));
        var req = HttpRequest.newBuilder(URI.create(url + "/v1/chat/completions")).timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body.toString()));
        if (!key.isBlank()) req.header("Authorization", "Bearer " + key);
        try {
            var res = http.send(req.build(), BodyHandlers.ofString());
            if (res.statusCode() != 200) throw new IOException("LLM HTTP " + res.statusCode());
            return JSON.readTree(JSON.readTree(res.body()).at("/choices/0/message/content").asText()).path("text").asText();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        }
    }
}
