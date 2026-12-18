package sonmal.agent.api;

import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import sonmal.agent.AgentException;

/** /api 공통: ALLOWED_ORIGINS(2.4)와 ErrorBody 응답(2.6, 9장). */
@Configuration
class ApiConfig implements WebMvcConfigurer {
    private final String[] origins;

    ApiConfig(@Value("${sonmal.allowed-origins}") String[] origins) {
        this.origins = origins;
    }

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        registry.addMapping("/api/**").allowedOrigins(origins);
    }

    @RestControllerAdvice(basePackageClasses = ApiConfig.class)
    static class Errors {
        private static final Logger log = LoggerFactory.getLogger(Errors.class);
        private static final Map<String, Integer> STATUS = Map.of("BAD_REQUEST", 400, "UNAUTHORIZED", 401, "FORBIDDEN", 403,
                "SESSION_NOT_FOUND", 404, "JOURNAL_NOT_READY", 404);

        record ErrorBody(String code, String message, boolean retryable) {}

        @ExceptionHandler
        ResponseEntity<ErrorBody> agent(AgentException e) {
            return ResponseEntity.status(STATUS.getOrDefault(e.code(), 500)).body(new ErrorBody(e.code(), e.getMessage(), e.retryable()));
        }

        @ExceptionHandler
        ResponseEntity<ErrorBody> other(RuntimeException e) {
            log.error("api 오류", e);
            return ResponseEntity.status(500).body(new ErrorBody("INTERNAL", "서버 오류가 났어요. 잠시 후 다시 시도해 주세요.", true));
        }
    }
}
