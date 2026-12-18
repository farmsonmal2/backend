package sonmal.agent.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import sonmal.agent.RealtimePort;
import sonmal.agent.llm.Llm;

/**
 * 4.11 GET /health. 인증이 없으므로 up/down 만 알려 주고, 자주 불려도 실제 확인은 5초에 한 번만 한다.
 * 외부 API(Claude, Google STT) 확인은 1초 제한(4.1)보다 오래 걸릴 수 있어, 확인은 뒤에서 3초까지 기다리고
 * 응답은 0.8초 안에 끝난 것만 새 값으로, 나머지는 직전 값으로 한다.
 */
@RestController
class HealthController {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long KEEP_NS = TimeUnit.SECONDS.toNanos(5);
    private final Map<String, BooleanSupplier> checks = new LinkedHashMap<>();
    private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
    private final String version;
    private final Map<String, Boolean> known = new ConcurrentHashMap<>();
    private CompletableFuture<Void> refreshing = CompletableFuture.completedFuture(null);
    private JsonNode last;
    private long checkedAt;

    HealthController(JdbcClient db, Llm llm, RealtimePort realtime, @Value("${sonmal.version}") String version) {
        this.version = version;
        checks.put("db", () -> db.sql("SELECT 1").query(Integer.class).single() == 1);
        checks.put("llm", llm::up);
        checks.put("stt", realtime::sttUp);
        checks.put("recognizer", realtime::recognizerUp);
    }

    @GetMapping("/health")
    synchronized JsonNode health() {
        if (last != null && System.nanoTime() - checkedAt < KEEP_NS) return last;
        if (refreshing.isDone()) {
            // DB 연결 대기는 기본 30초라 확인마다 3초에서 끊는다
            refreshing = CompletableFuture.allOf(checks.entrySet().stream().map(e -> CompletableFuture.supplyAsync(e.getValue()::getAsBoolean, threads)
                    .completeOnTimeout(false, 3, TimeUnit.SECONDS).exceptionally(x -> false)
                    .thenAccept(up -> known.put(e.getKey(), up))).toArray(CompletableFuture[]::new));
        }
        try {
            refreshing.get(800, TimeUnit.MILLISECONDS); // 명세서 4.1 제한 1초
        } catch (TimeoutException e) {
            // 아직 안 끝난 확인은 직전 값으로 답한다 (처음이면 down)
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException e) {
            throw new IllegalStateException(e); // exceptionally 로 막혀 있어 오지 않는다
        }
        ObjectNode out = JSON.createObjectNode().put("status", "up");
        ObjectNode components = out.putObject("components");
        checks.keySet().forEach(name -> {
            boolean up = known.getOrDefault(name, false);
            components.put(name, up ? "up" : "down");
            if (!up) out.put("status", "degraded");
        });
        out.put("version", version);
        if (refreshing.isDone()) { // 모든 확인이 끝난 답만 5초 동안 둔다
            last = out;
            checkedAt = System.nanoTime();
        }
        return out;
    }
}
