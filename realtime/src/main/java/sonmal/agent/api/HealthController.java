package sonmal.agent.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import sonmal.agent.RealtimePort;
import sonmal.agent.llm.Llm;

/** 4.11 GET /health. 인증이 없으므로 up/down 만 알려 주고, 자주 불려도 실제 확인은 5초에 한 번만 한다. */
@RestController
class HealthController {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long KEEP_NS = TimeUnit.SECONDS.toNanos(5);
    private final Map<String, BooleanSupplier> checks = new LinkedHashMap<>();
    private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
    private final String version;
    private JsonNode last;
    private long checkedAt;

    HealthController(JdbcClient db, Llm llm, RealtimePort realtime, @Value("${sonmal.version}") String version) {
        this.version = version;
        checks.put("db", () -> db.sql("SELECT 1").query(Integer.class).single() == 1);
        checks.put("llm", llm::up);
        // TODO(유현): 음성 인식이 생기면 실제 확인으로 바꿔 주세요. 지금은 없으므로 down
        checks.put("stt", () -> false);
        checks.put("recognizer", realtime::recognizerUp);
    }

    @GetMapping("/health")
    synchronized JsonNode health() {
        if (last != null && System.nanoTime() - checkedAt < KEEP_NS) return last;
        Map<String, CompletableFuture<Boolean>> running = new LinkedHashMap<>();
        // 명세서 4.1 제한 1초. DB 연결 대기는 기본 30초라 여기서 끊는다
        checks.forEach((name, check) -> running.put(name, CompletableFuture.supplyAsync(check::getAsBoolean, threads)
                .completeOnTimeout(false, 800, TimeUnit.MILLISECONDS).exceptionally(e -> false)));
        ObjectNode out = JSON.createObjectNode().put("status", "up");
        ObjectNode components = out.putObject("components");
        running.forEach((name, up) -> {
            components.put(name, up.join() ? "up" : "down");
            if (!up.join()) out.put("status", "degraded");
        });
        last = out.put("version", version);
        checkedAt = System.nanoTime();
        return last;
    }
}
