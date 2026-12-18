package sonmal.realtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** 에이전트 서버 내부 REST (명세서 4장). 404 는 NotFound, 그 외 실패는 IOException. */
@Component
class AgentClient {
    static class NotFound extends IOException {}

    private static final ObjectMapper JSON = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private final String base, key;
    // shortcut: Skill 정보는 한 번 받으면 계속 쓴다. POST /internal/skills/{id}/reload 를 만들 때 비운다.
    private final Map<String, ObjectNode> skills = new ConcurrentHashMap<>();

    AgentClient(@Value("${sonmal.agent-url}") String base, @Value("${sonmal.internal-key}") String key) {
        this.base = base;
        this.key = key;
    }

    JsonNode get(String path) throws IOException {
        return call(HttpRequest.newBuilder(URI.create(base + path)).GET());
    }

    JsonNode post(String path, JsonNode body) throws IOException {
        return call(HttpRequest.newBuilder(URI.create(base + path)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString())));
    }

    /** hello.skill 용 {skillId, name, version}. version 은 vocab 에서 온다. name 은 출처가 없어 skillId 로 둔다. */
    ObjectNode skill(String skillId) throws IOException {
        ObjectNode cached = skills.get(skillId);
        if (cached != null) return cached;
        JsonNode vocab;
        try {
            vocab = get("/internal/skills/" + skillId + "/vocab");
        } catch (NotFound e) {
            throw new IOException("skill not found: " + skillId);
        }
        ObjectNode s = JSON.createObjectNode().put("skillId", skillId).put("name", skillId).put("version", vocab.path("version").asText());
        skills.put(skillId, s);
        return s;
    }

    private JsonNode call(HttpRequest.Builder b) throws IOException {
        try {
            var res = http.send(b.header("X-Internal-Key", key).timeout(Duration.ofSeconds(3)).build(), BodyHandlers.ofString());
            if (res.statusCode() == 404) throw new NotFound();
            if (res.statusCode() / 100 != 2) throw new IOException("agent returned " + res.statusCode());
            return JSON.readTree(res.body());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        }
    }
}
