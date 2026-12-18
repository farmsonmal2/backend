package sonmal.agent.api;

import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import sonmal.agent.AgentException;

/** /api 공통: ALLOWED_ORIGINS(2.4)와 ErrorBody 응답(2.6, 9장). */
@Configuration
class ApiConfig implements WebMvcConfigurer {
    private final String[] origins;
    private final AdminAuth admin;

    ApiConfig(@Value("${sonmal.allowed-origins}") String[] origins, AdminAuth admin) {
        this.origins = origins;
        this.admin = admin;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(admin).addPathPatterns("/api/admin/**").excludePathPatterns("/api/admin/login");
    }

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        registry.addMapping("/api/**").allowedOrigins(origins).allowedMethods("GET", "POST", "PUT");
    }

    @RestControllerAdvice(basePackageClasses = ApiConfig.class)
    static class Errors {
        private static final Logger log = LoggerFactory.getLogger(Errors.class);
        private static final Map<String, Integer> STATUS = Map.ofEntries(
                Map.entry("BAD_REQUEST", 400), Map.entry("UNAUTHORIZED", 401), Map.entry("FORBIDDEN", 403),
                Map.entry("SESSION_NOT_FOUND", 404), Map.entry("JOURNAL_NOT_READY", 404),
                Map.entry("EVAL_RUNNING", 409), Map.entry("EVAL_GATE_FAILED", 409),
                Map.entry("PATCH_NOT_READY", 409), Map.entry("PATCH_CONFLICT", 409), Map.entry("UPSTREAM_TIMEOUT", 504), Map.entry("RATE_LIMITED", 429));

        record ErrorBody(String code, String message, boolean retryable) {}

        @ExceptionHandler
        ResponseEntity<ErrorBody> agent(AgentException e) {
            return ResponseEntity.status(STATUS.getOrDefault(e.code(), 500)).body(new ErrorBody(e.code(), e.getMessage(), e.retryable()));
        }

        @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class, MissingServletRequestParameterException.class})
        ResponseEntity<ErrorBody> unreadable(Exception e) {
            return ResponseEntity.badRequest().body(new ErrorBody("BAD_REQUEST", "요청 형식이 틀려요.", false));
        }

        @ExceptionHandler
        ResponseEntity<ErrorBody> other(RuntimeException e) {
            log.error("api 오류", e);
            return ResponseEntity.status(500).body(new ErrorBody("INTERNAL", "서버 오류가 났어요. 잠시 후 다시 시도해 주세요.", true));
        }
    }
}
