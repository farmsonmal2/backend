package sonmal.agent.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import sonmal.agent.AgentException;
import sonmal.agent.feedback.FeedbackService;

/** 공무원 웹의 개선 제안 (명세서 12.6). officer 기기만, 세션은 같은 창구 것만. */
@RestController
class FeedbackController {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final FeedbackService feedback;
    private final DeviceTokens tokens;
    private final JdbcClient db;

    FeedbackController(FeedbackService feedback, DeviceTokens tokens, JdbcClient db) {
        this.feedback = feedback;
        this.tokens = tokens;
        this.db = db;
    }

    @PostMapping("/api/feedback")
    @ResponseStatus(HttpStatus.ACCEPTED)
    JsonNode submit(@RequestHeader(name = "X-Device-Token", required = false) String token, @RequestBody JsonNode req) {
        String sid = req.path("sessionId").asText(null);
        String counter = counter(token, sid);
        return feedback.submit(counter, sid, req.path("source").asText(), req.path("text").asText(), req.path("refs"));
    }

    /** 보내기 전에 같이 갈 정보를 보여 주는 칸용. 명세서에 없어 새로 정했다. */
    @GetMapping("/api/feedback/context")
    JsonNode context(@RequestHeader(name = "X-Device-Token", required = false) String token, @RequestParam String sessionId,
                     @RequestParam(required = false) String captionId, @RequestParam(required = false) String confirmId) {
        counter(token, sessionId);
        return feedback.context(sessionId, JSON.createObjectNode().put("captionId", captionId).put("confirmId", confirmId));
    }

    private String counter(String token, String sessionId) {
        tokens.requireKnown(token);
        if (sessionId == null) return tokens.counter(token, "officer");
        String counter = db.sql("SELECT counter_id FROM session WHERE session_id = ?").param(sessionId).query(String.class).optional()
                .orElseThrow(() -> new AgentException("SESSION_NOT_FOUND", "없는 상담이에요.", false));
        tokens.require(token, "officer", counter);
        return counter;
    }
}
