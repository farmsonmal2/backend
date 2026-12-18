package sonmal.agent.api;

import java.util.HashMap;
import java.util.Map;
import sonmal.agent.AgentException;

/**
 * 같은 주소에서 1분에 5번 틀리면 그 1분이 끝날 때까지 막는다.
 * shortcut: 메모리에서 센다. 서버를 다시 켜면 풀리고, 서버를 여러 대로 늘리면 DB 로 옮긴다.
 */
final class LoginLimiter {
    static final int MAX = 5;
    static final long WINDOW_MS = 60_000;

    private record Tries(int count, long until) {}

    private final Map<String, Tries> tries = new HashMap<>();

    /** 비밀번호를 보기 전에 먼저 센다. 동시에 여러 번 보내도 5번을 넘지 못한다. */
    synchronized void attempt(String address, long now) {
        tries.values().removeIf(t -> t.until <= now);
        Tries t = tries.getOrDefault(address, new Tries(0, now + WINDOW_MS));
        if (t.count >= MAX) throw new AgentException("RATE_LIMITED", "로그인을 여러 번 틀렸어요. 1분 뒤에 다시 시도해 주세요.", true);
        tries.put(address, new Tries(t.count + 1, t.until));
    }

    synchronized void success(String address) {
        tries.remove(address);
    }
}
