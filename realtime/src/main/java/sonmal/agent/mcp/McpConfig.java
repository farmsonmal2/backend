package sonmal.agent.mcp;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.filter.OncePerRequestFilter;

/** MCP 서버 등록과 X-Internal-Key 검사 (명세서 2.4). INTERNAL_KEY 가 비어 있으면 /mcp 를 아무도 못 쓴다. */
@Configuration
class McpConfig {
    @Bean
    ToolCallbackProvider sonmalTools(McpTools tools) {
        return MethodToolCallbackProvider.builder().toolObjects(tools).build();
    }

    @Bean
    FilterRegistrationBean<OncePerRequestFilter> mcpKey(@Value("${sonmal.internal-key}") String key) {
        var filter = new OncePerRequestFilter() {
            @Override
            protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain) throws ServletException, IOException {
                String given = req.getHeader("X-Internal-Key");
                if (!key.isEmpty() && given != null
                        && MessageDigest.isEqual(key.getBytes(StandardCharsets.UTF_8), given.getBytes(StandardCharsets.UTF_8))) {
                    chain.doFilter(req, res);
                    return;
                }
                res.setStatus(401);
                res.setContentType("application/json;charset=UTF-8");
                res.getWriter().write("{\"code\":\"UNAUTHORIZED\",\"message\":\"X-Internal-Key 가 없거나 틀려요.\",\"retryable\":false}");
            }
        };
        var bean = new FilterRegistrationBean<OncePerRequestFilter>(filter);
        bean.addUrlPatterns("/mcp/*"); // /mcp 자체도 포함
        return bean;
    }
}
