package sonmal.realtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** 농인 문장 만들기 (명세서 7.2). 문장마다 한 번, vLLM OpenAI 호환 API. 실패·검사 탈락이면 대체 자막. */
@Component
class LlmClient {
    private static final Logger log = LoggerFactory.getLogger(LlmClient.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Duration LIMIT = Duration.ofMillis(2000);
    private static final Pattern NUMBER = Pattern.compile("\\d+");
    static final String SYSTEM = """
            수어 단어(glosses)를 공무원에게 전달할 한국어 문장으로 바꾼다. 답은 {"text": "..."} JSON 하나.
            1. 존댓말 한 문장으로 쓴다.
            2. glosses에 없는 금액·날짜·이름·기관명을 넣지 않는다.
            3. keepAsIs의 단어(급여명·기관명·고위험 단어)는 글자를 바꾸지 않고 그대로 쓴다.
            4. previous는 말투를 맞추는 데만 쓰고 내용을 가져오지 않는다.""";

    /** fallback 이면 text 는 glosses 를 빈칸으로 이은 대체 자막. */
    record Draft(String text, boolean fallback) {}

    // vLLM(uvicorn)은 HTTP/2 업그레이드 요청을 못 받는다
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(LIMIT).build();
    private final String base, model, key;

    /** 상담일지 LLM (sonmal.agent.journal.Llm) 과 같은 서버·설정. 주소가 비어 있으면 늘 대체 자막. */
    LlmClient(@Value("${sonmal.llm-url}") String base, @Value("${sonmal.llm-model}") String model, @Value("${sonmal.llm-key}") String key) {
        this.base = base;
        this.model = model;
        this.key = key;
    }

    Draft glossToKorean(List<String> glosses, List<String> keepAsIs, String previous) {
        var user = JSON.createObjectNode().put("task", "gloss_to_korean");
        glosses.forEach(user.putArray("glosses")::add);
        keepAsIs.forEach(user.putArray("keepAsIs")::add);
        if (previous != null) user.put("previous", previous);
        if (base.isBlank()) return fallback(glosses);
        ObjectNode req = JSON.createObjectNode().put("model", model).put("temperature", 0).put("max_tokens", 128);
        var msgs = req.putArray("messages");
        msgs.addObject().put("role", "system").put("content", SYSTEM);
        msgs.addObject().put("role", "user").put("content", user.toString());
        var schema = req.putObject("response_format").put("type", "json_schema").putObject("json_schema").put("name", "caption");
        schema.putObject("schema").put("type", "object").put("additionalProperties", false)
                .<ObjectNode>set("required", JSON.createArrayNode().add("text"))
                .putObject("properties").putObject("text").put("type", "string");
        String text;
        try {
            var r = HttpRequest.newBuilder(URI.create(base + "/v1/chat/completions")).timeout(LIMIT)
                    .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(req.toString()));
            if (!key.isBlank()) r.header("Authorization", "Bearer " + key);
            var res = http.send(r.build(), BodyHandlers.ofString());
            if (res.statusCode() / 100 != 2) throw new IllegalStateException("llm returned " + res.statusCode());
            JsonNode content = JSON.readTree(JSON.readTree(res.body()).at("/choices/0/message/content").asText());
            text = content.path("text").asText("");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return fallback(glosses);
        } catch (Exception e) { // 시간 초과, 연결 실패, JSON 아님: 모두 대체 자막 (7.2)
            log.warn("llm failed, fallback caption: {}", e.toString());
            return fallback(glosses);
        }
        String bad = check(text, glosses, keepAsIs);
        if (bad != null) {
            log.warn("llm answer rejected ({}), fallback caption", bad);
            return fallback(glosses);
        }
        return new Draft(text, false);
    }

    /** 7.2 의 답 검사. 통과면 null, 아니면 이유. */
    static String check(String text, List<String> glosses, List<String> keepAsIs) {
        if (text == null || text.isBlank()) return "empty";
        for (String k : keepAsIs) if (!text.contains(k)) return "keepAsIs missing";
        Set<String> allowed = numbers(glosses);
        var m = NUMBER.matcher(text);
        while (m.find()) if (!allowed.contains(m.group())) return "number not in glosses";
        return null;
    }

    /** glosses 의 숫자 토큰 (부분 문자열이 아니라 숫자 단위). 이어진 숫자 gloss(#)는 붙인 값도 넣는다 (7.6 v1.1 과 같은 방식). */
    static Set<String> numbers(List<String> glosses) {
        Set<String> out = new HashSet<>();
        StringBuilder run = new StringBuilder();
        for (String g : glosses) {
            var m = NUMBER.matcher(g);
            while (m.find()) out.add(m.group());
            if (g.startsWith("#") && g.substring(1).chars().allMatch(Character::isDigit)) run.append(g.substring(1));
            else { if (!run.isEmpty()) out.add(run.toString()); run.setLength(0); }
        }
        if (!run.isEmpty()) out.add(run.toString());
        return out;
    }

    static Draft fallback(List<String> glosses) { return new Draft(String.join(" ", glosses), true); }
}
