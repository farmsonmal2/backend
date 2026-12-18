package sonmal.agent.llm;

import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.anthropic.core.JsonValue;
import com.anthropic.core.RequestOptions;
import com.anthropic.errors.AnthropicException;
import com.anthropic.models.messages.JsonOutputFormat;
import com.anthropic.models.messages.Message;
import com.anthropic.models.messages.MessageCreateParams;
import com.anthropic.models.messages.OutputConfig;
import com.anthropic.models.messages.StopReason;
import com.anthropic.models.messages.TextBlock;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * LLM 하나 (명세서 7.2). 문장 만들기, 상담일지, 개선 제안, 대화로 Skill 만들기가 같이 쓴다.
 * 모델 이름이 claude- 로 시작하면 Claude API, 아니면 vLLM 의 OpenAI 호환 API.
 */
@Component
public class Llm {
    private static final ObjectMapper JSON = new ObjectMapper();
    // vLLM(uvicorn)은 HTTP/2 업그레이드 요청을 못 받는다
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(3)).build();
    private final String url, model, key;
    private final AnthropicClient claude; // vLLM 이면 null

    public Llm(@Value("${sonmal.llm-url}") String url, @Value("${sonmal.llm-model}") String model, @Value("${sonmal.llm-key}") String key) {
        this.url = url;
        this.model = model;
        this.key = key;
        if (model.startsWith("claude-") && !key.isBlank()) {
            // 다시 시도하지 않는다: 부르는 쪽마다 시간 제한과 대체 동작이 있다
            var b = AnthropicOkHttpClient.builder().apiKey(key).maxRetries(0);
            if (!url.isBlank()) b.baseUrl(url);
            claude = b.build();
        } else claude = null;
    }

    /** 설정이 되어 있는지. 아니면 부르는 쪽은 바로 대체 동작을 한다. */
    public boolean configured() { return claude != null || !url.isBlank(); }

    /** 서버가 답하는지 (문장은 만들지 않는다). 모델 목록은 OpenAI 호환 서버면 다 있다. */
    public boolean up() {
        if (!configured()) return false;
        if (claude != null) {
            try {
                claude.models().retrieve(model, options(Duration.ofMillis(2500))); // /health 가 뒤에서 3초까지 기다린다
                return true;
            } catch (AnthropicException e) {
                return false;
            }
        }
        var req = HttpRequest.newBuilder(URI.create(url + "/v1/models")).timeout(Duration.ofMillis(700));
        if (!key.isBlank()) req.header("Authorization", "Bearer " + key);
        try {
            return http.send(req.build(), BodyHandlers.discarding()).statusCode() == 200;
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** 답의 모양을 JSON Schema 로 강제한다. 모양이 맞아도 내용은 부르는 쪽이 검사한다. */
    public JsonNode json(String system, JsonNode user, String schema, int maxTokens) throws IOException {
        return json(system, user, schema, maxTokens, Duration.ofSeconds(30));
    }

    /** @param limit 이 시간 안에 답이 없으면 IOException */
    public JsonNode json(String system, JsonNode user, String schema, int maxTokens, Duration limit) throws IOException {
        if (!configured()) throw new IOException("LLM 설정이 비어 있어요 (.env LLM_URL 또는 LLM_API_KEY)");
        if (claude != null) return claudeJson(system, user, schema, maxTokens, limit);
        ObjectNode body = JSON.createObjectNode().put("model", model).put("temperature", 0).put("max_tokens", maxTokens);
        var messages = body.putArray("messages");
        messages.addObject().put("role", "system").put("content", system);
        messages.addObject().put("role", "user").put("content", user.toString());
        body.putObject("response_format").put("type", "json_schema").putObject("json_schema").put("name", "answer").set("schema", JSON.readTree(schema));
        var req = HttpRequest.newBuilder(URI.create(url + "/v1/chat/completions")).timeout(limit)
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body.toString()));
        if (!key.isBlank()) req.header("Authorization", "Bearer " + key);
        try {
            var res = http.send(req.build(), BodyHandlers.ofString());
            if (res.statusCode() != 200) throw new IOException("LLM HTTP " + res.statusCode());
            return JSON.readTree(JSON.readTree(res.body()).at("/choices/0/message/content").asText());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        }
    }

    private JsonNode claudeJson(String system, JsonNode user, String schema, int maxTokens, Duration limit) throws IOException {
        var shape = JsonOutputFormat.Schema.builder();
        JSON.readTree(schema).fields().forEachRemaining(e -> shape.putAdditionalProperty(e.getKey(), JsonValue.fromJsonNode(e.getValue())));
        var params = MessageCreateParams.builder().model(model)
                .maxTokens(maxTokens + 4000L) // 생각하는 데 쓰는 토큰도 여기서 나간다
                .system(system).addUserMessage(user.toString())
                // 짧은 변환·요약이라 가장 빠른 설정. temperature 는 이 모델들이 받지 않는다
                .outputConfig(OutputConfig.builder().effort(OutputConfig.Effort.LOW).format(JsonOutputFormat.builder().schema(shape.build()).build()).build())
                .build();
        try {
            Message m = claude.messages().create(params, options(limit));
            // 거절(refusal)이나 잘린 답(max_tokens)은 쓰지 않는다
            if (!m.stopReason().map(StopReason.END_TURN::equals).orElse(false)) throw new IOException("Claude 답이 끝나지 않음: " + m.stopReason());
            return JSON.readTree(m.content().stream().flatMap(c -> c.text().stream()).map(TextBlock::text).collect(Collectors.joining()));
        } catch (AnthropicException e) {
            throw new IOException("Claude 호출 실패: " + e.getMessage(), e);
        }
    }

    private static RequestOptions options(Duration limit) { return RequestOptions.builder().timeout(limit).build(); }
}
