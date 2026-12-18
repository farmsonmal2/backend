package sonmal.agent.api;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import sonmal.agent.AgentException;

/** X-Device-Token 검사 (명세서 2.4). DEVICE_TOKENS = 역할:창구:토큰,... */
@Component
class DeviceTokens {
    private record Device(String role, String counter, byte[] token) {}

    private final List<Device> devices = new ArrayList<>();

    DeviceTokens(@Value("${sonmal.device-tokens}") String deviceTokens) {
        for (String e : deviceTokens.split(",")) {
            String[] p = e.trim().split(":", 3);
            if (p.length == 3 && !p[2].isEmpty()) devices.add(new Device(p[0], p[1], p[2].getBytes(StandardCharsets.UTF_8)));
        }
    }

    /** 없거나 모르는 토큰이면 UNAUTHORIZED. */
    void requireKnown(String token) {
        if (matching(token).isEmpty()) throw new AgentException("UNAUTHORIZED", "기기 토큰이 없거나 틀려요.", false);
    }

    /** 그 역할·창구의 토큰이 아니면 FORBIDDEN. */
    void require(String token, String role, String counter) {
        if (matching(token).stream().noneMatch(d -> d.role.equals(role) && d.counter.equals(counter)))
            throw new AgentException("FORBIDDEN", "이 기기로는 볼 수 없어요.", false);
    }

    /** 그 역할로 등록된 창구. 다른 역할의 토큰이면 FORBIDDEN. */
    String counter(String token, String role) {
        return matching(token).stream().filter(d -> d.role.equals(role)).map(Device::counter).findFirst()
                .orElseThrow(() -> new AgentException("FORBIDDEN", "공무원 기기에서만 할 수 있어요.", false));
    }

    private List<Device> matching(String token) {
        if (token == null) return List.of();
        byte[] t = token.getBytes(StandardCharsets.UTF_8);
        return devices.stream().filter(d -> MessageDigest.isEqual(d.token, t)).toList();
    }
}
