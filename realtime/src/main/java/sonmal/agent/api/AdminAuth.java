package sonmal.agent.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import sonmal.agent.AgentException;

/** 관리자 로그인과 JWT(HS256) 검사 (명세서 2.4, 5.3). 계정은 .env 의 하나뿐. */
@Component
class AdminAuth implements HandlerInterceptor {
    static final int EXPIRES_IN = 3600;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();
    private static final String HEADER = B64.encodeToString("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
    private final LoginLimiter limiter = new LoginLimiter();
    private final String username, password, secret;

    AdminAuth(@Value("${sonmal.admin-username}") String username, @Value("${sonmal.admin-password}") String password,
              @Value("${sonmal.jwt-secret}") String secret) {
        if (!secret.isEmpty() && secret.length() < 32) throw new IllegalStateException("JWT_SECRET 은 32자 이상이어야 해요 (openssl rand -hex 32)");
        if (password.isEmpty() || secret.isEmpty()) LoggerFactory.getLogger(AdminAuth.class).warn("ADMIN_PASSWORD 또는 JWT_SECRET 이 비어 있어 관리자 로그인을 막아요.");
        this.username = username;
        this.password = password;
        this.secret = secret;
    }

    String login(String user, String pass, String address) {
        limiter.attempt(address, System.currentTimeMillis());
        boolean ok = !password.isEmpty() && !secret.isEmpty() && same(username, user) & same(password, pass);
        if (!ok) throw new AgentException("UNAUTHORIZED", "아이디나 비밀번호가 틀려요.", false);
        limiter.success(address);
        return issue(Instant.now().getEpochSecond() + EXPIRES_IN);
    }

    String issue(long exp) {
        String body = HEADER + "." + B64.encodeToString(JSON.createObjectNode().put("sub", "admin").put("exp", exp).toString().getBytes(StandardCharsets.UTF_8));
        return body + "." + sign(body);
    }

    /** "Bearer {JWT}" 가 아니거나 서명·만료가 틀리면 UNAUTHORIZED. */
    void require(String authorization) {
        if (!valid(authorization)) throw new AgentException("UNAUTHORIZED", "다시 로그인해 주세요.", false);
    }

    private boolean valid(String authorization) {
        if (secret.isEmpty() || authorization == null || !authorization.startsWith("Bearer ")) return false;
        String[] p = authorization.substring(7).split("\\.", -1);
        // 우리가 만든 헤더만 받는다 (alg 바꿔치기 방지)
        if (p.length != 3 || !p[0].equals(HEADER) || !same(sign(p[0] + "." + p[1]), p[2])) return false;
        try {
            JsonNode claims = JSON.readTree(Base64.getUrlDecoder().decode(p[1]));
            return claims.path("exp").asLong() > Instant.now().getEpochSecond();
        } catch (IOException | IllegalArgumentException e) {
            return false;
        }
    }

    /** /api/admin/** 의 모든 컨트롤러 앞에서 검사. CORS 사전 요청과 없는 주소는 컨트롤러가 아니라 그냥 지나간다. */
    @Override
    public boolean preHandle(HttpServletRequest req, HttpServletResponse res, Object handler) {
        if (handler instanceof HandlerMethod) require(req.getHeader("Authorization"));
        return true;
    }

    private String sign(String body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return B64.encodeToString(mac.doFinal(body.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean same(String a, String b) {
        return b != null && MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }
}
