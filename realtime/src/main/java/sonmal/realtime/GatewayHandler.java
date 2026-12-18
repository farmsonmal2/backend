package sonmal.realtime;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import org.springframework.web.util.UriComponentsBuilder;
import sonmal.agent.AgentException;
import sonmal.agent.AgentService;

/** /ws: 토큰 인증, hello, peer.status, ping/pong, session.start/end, kp.frame → recog.state/recog.partial (명세서 2~3장), 에이전트 push 중계 (4.9). 문장·되묻기 이벤트는 아직 없다. */
@Component
public class GatewayHandler extends TextWebSocketHandler {
    private static final Logger log = LoggerFactory.getLogger(GatewayHandler.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    private static final CloseStatus UNAUTHORIZED = new CloseStatus(4001, "UNAUTHORIZED");
    private static final CloseStatus COUNTER_NOT_FOUND = new CloseStatus(4004, "COUNTER_NOT_FOUND");
    private static final CloseStatus REPLACED = new CloseStatus(4009, "REPLACED");
    private static final CloseStatus TRY_AGAIN_LATER = new CloseStatus(1013, "AGENT_UNAVAILABLE");

    /** 서버→클라이언트 seq 는 연결마다 1부터. */
    private record Conn(String role, String counter, ObjectNode skill, WebSocketSession ws, AtomicLong seq) {}

    private static final class Session {
        final String id;
        final long startedAt;
        final AtomicInteger turns = new AtomicInteger();
        final Segmenter seg = new Segmenter();
        String state = "idle"; // 마지막으로 보낸 recog.state
        final ArrayDeque<JsonNode> frames = new ArrayDeque<>(); // 진행 중 단어의 kp.frame payload
        final List<List<WordModel.Candidate>> words = new ArrayList<>(); // 이번 문장 단어별 top3
        String captionId, turnId; // 이번 문장, 첫 단어가 끝날 때 정한다

        Session(String id, long startedAt) {
            this.id = id;
            this.startedAt = startedAt;
        }
    }

    private static final long ENDED_KEEP_MS = 30 * 60_000; // 4.9 끝난 세션 창구 정보를 30분 둔다

    private record Ended(String counter, long endedAt) {}

    private final AgentService agent;
    private final Map<String, String> tokens = new HashMap<>(); // "role:counter" -> token
    private final Map<String, Conn> conns = new ConcurrentHashMap<>(); // "role:counter" -> 현재 연결
    private final Map<String, Session> sessions = new ConcurrentHashMap<>(); // counter -> 진행 중인 상담
    private final Map<String, Ended> ended = new ConcurrentHashMap<>(); // sessionId -> 끝난 상담 (journal.ready 용)
    private String lastDay = "";
    private long lastNo;

    private final WordModel model;
    private final Map<String, Set<Integer>> allowed = new ConcurrentHashMap<>(); // skillId -> 어휘의 modelIndex

    GatewayHandler(AgentService agent, @Value("${sonmal.device-tokens}") String deviceTokens, @Value("${sonmal.model-dir}") String modelDir)
            throws Exception {
        this.agent = agent;
        this.model = new WordModel(Path.of(modelDir));
        log.info("word model {} loaded from {} ({} labels)", model.version, modelDir, model.labels.size());
        for (String e : deviceTokens.split(",")) {
            String[] p = e.trim().split(":", 3);
            if (p.length == 3) tokens.put(p[0] + ":" + p[1], p[2]);
        }
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession raw) throws IOException {
        var q = UriComponentsBuilder.fromUri(raw.getUri()).build().getQueryParams();
        String role = q.getFirst("role"), counter = q.getFirst("counter"), token = q.getFirst("token");
        String key = role + ":" + counter;
        String expected = tokens.get(key);
        boolean ok = expected != null && token != null
                && MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), token.getBytes(StandardCharsets.UTF_8));
        if (!ok) {
            raw.close(UNAUTHORIZED);
            return;
        }
        var ws = new ConcurrentWebSocketSessionDecorator(raw, 5_000, 256 * 1024);
        JsonNode counterInfo;
        ObjectNode skill;
        try {
            counterInfo = agent.counter(counter);
            skill = agent.skillInfo(counterInfo.path("skillId").asText());
        } catch (RuntimeException e) {
            if (e instanceof AgentException a && a.code().equals("COUNTER_NOT_FOUND")) {
                raw.close(COUNTER_NOT_FOUND);
                return;
            }
            log.warn("agent lookup failed for {}: {}", counter, e.toString());
            error(new Conn(role, counter, null, ws, new AtomicLong()), "AGENT_UNAVAILABLE", "에이전트 서버에 연결하지 못했어요.", true, null);
            raw.close(TRY_AGAIN_LATER);
            return;
        }
        var conn = new Conn(role, counter, skill, ws, new AtomicLong());
        raw.getAttributes().put("conn", conn);
        Conn old = conns.put(key, conn);
        if (old != null) old.ws.close(REPLACED);

        var hello = JSON.createObjectNode();
        hello.put("role", role);
        hello.putObject("counter").put("counterId", counter).put("name", counterInfo.path("name").asText());
        hello.set("skill", skill);
        Session active = sessions.get(counter);
        if (active != null) hello.put("activeSessionId", active.id);
        peer(hello.putObject("peer"), counter);
        hello.putObject("config").put("kpFpsActive", 30).put("kpFpsIdle", 2).put("confirmTimeoutMs", 15000)
                .put("pingIntervalMs", 10000).put("serverTs", System.currentTimeMillis());
        send(conn, "hello", null, hello);
        broadcastPeer(counter);
    }

    @Override
    protected void handleTextMessage(WebSocketSession raw, TextMessage text) {
        Conn c = (Conn) raw.getAttributes().get("conn");
        if (c == null) return;
        JsonNode msg;
        try {
            msg = JSON.readTree(text.getPayload());
        } catch (JsonProcessingException e) {
            error(c, "BAD_MESSAGE", "JSON 을 읽을 수 없어요.", false, null);
            return;
        }
        JsonNode seq = msg.get("seq");
        Long refSeq = seq != null && seq.isIntegralNumber() ? seq.asLong() : null;
        if (!msg.path("type").isTextual() || msg.path("v").asInt() != 1 || !msg.path("payload").isObject()) {
            error(c, "BAD_MESSAGE", "type, v=1, payload 가 필요해요.", false, refSeq);
            return;
        }
        switch (msg.get("type").asText()) {
            case "ping" -> send(c, "pong", null, JSON.createObjectNode().put("serverTs", System.currentTimeMillis()));
            case "session.start" -> startSession(c, msg, refSeq);
            case "session.end" -> endSession(c, msg, refSeq);
            case "kp.frame" -> kpFrame(c, msg, refSeq);
            default -> error(c, "BAD_EVENT_TYPE", "아직 지원하지 않는 이벤트예요.", false, refSeq);
        }
    }

    private void startSession(Conn c, JsonNode msg, Long refSeq) {
        if (!c.role.equals("officer")) {
            error(c, "FORBIDDEN", "공무원 화면만 상담을 시작할 수 있어요.", false, refSeq);
            return;
        }
        String deviceType = msg.at("/payload/deviceType").asText();
        if (!deviceType.equals("monitor_web") && !deviceType.equals("glass")) {
            error(c, "BAD_REQUEST", "deviceType 이 필요해요.", false, refSeq);
            return;
        }
        if (!conns.containsKey("tablet:" + c.counter)) {
            error(c, "PEER_OFFLINE", "태블릿이 연결되지 않았어요.", true, refSeq);
            return;
        }
        var s = new Session(newSessionId(), System.currentTimeMillis());
        if (sessions.putIfAbsent(c.counter, s) != null) {
            error(c, "BAD_REQUEST", "이미 진행 중인 상담이 있어요.", false, refSeq);
            return;
        }
        try {
            var body = JSON.createObjectNode().put("sessionId", s.id).put("counterId", c.counter)
                    .put("skillId", c.skill.get("skillId").asText()).put("deviceType", deviceType)
                    .put("startedAt", iso(s.startedAt));
            JsonNode skill = agent.startSession(body).path("skill");
            if (!skill.isObject()) throw new IllegalStateException("agent reply has no skill");
            var p = JSON.createObjectNode().put("sessionId", s.id).put("counterId", c.counter);
            p.set("skill", skill);
            p.put("startedAt", s.startedAt);
            both(c.counter, "session.started", s.id, p);
        } catch (RuntimeException e) {
            sessions.remove(c.counter, s); // 실패한 id 는 버린다 (명세서 4.4)
            log.warn("session start failed for {}: {}", c.counter, e.toString());
            error(c, "AGENT_UNAVAILABLE", "상담을 시작하지 못했어요.", true, refSeq);
        }
    }

    private void kpFrame(Conn c, JsonNode msg, Long refSeq) {
        if (!c.role.equals("officer")) {
            error(c, "FORBIDDEN", "공무원 화면만 키포인트를 보낼 수 있어요.", false, refSeq);
            return;
        }
        Session s = sessions.get(c.counter);
        String sid = msg.path("sessionId").asText(null);
        // 상담이 끝난 직후에도 프레임이 몇 개 더 오므로 오류로 답하지 않고 버린다
        if (s == null || (sid != null && !sid.equals(s.id))) return;
        Segmenter.Frame f = frame(msg.get("payload"));
        if (f == null) {
            error(c, "BAD_MESSAGE", "kp.frame 형식이 달라요.", false, refSeq);
            return;
        }
        JsonNode last = s.frames.peekLast();
        if (last != null && last.get("captureTs").asLong() >= f.ts()) return; // 늦게 온 프레임 (분할기도 버린다)
        s.frames.add(msg.get("payload"));
        if (s.frames.size() > MAX_WORD_FRAMES) s.frames.poll();
        Segmenter.Step step = s.seg.push(f);
        if (step != null && step.word() != null) recognize(c, s, step.word());
        if (!s.seg.inWord()) s.frames.clear();
        if (step != null && step.sentence() != null && !s.words.isEmpty()) {
            log.info("sentence {} in {}: {}", s.captionId, s.id, s.words.stream().map(w -> w.get(0).gloss()).toList());
            recogState(c, s, "processing", f.handsVisible());
            // shortcut: 문장 만들기(7.2) 전이라 단어만 비우고 바로 idle 로 돌린다. caption.show 를 보낸 뒤 idle 로 옮긴다.
            s.words.clear();
            s.captionId = s.turnId = null;
        }
        recogState(c, s, s.seg.active() ? "signing" : "idle", f.handsVisible());
    }

    // shortcut: 한 단어가 30fps 로 20초를 넘으면 앞쪽 프레임을 버린다. 실제로 그렇게 긴 단어가 나오면 분할기 기준을 다시 본다.
    private static final int MAX_WORD_FRAMES = 600;

    /** 단어 구간 하나를 인식해 이번 문장에 붙이고 recog.partial 을 보낸다 (명세서 6.4, 7.1). */
    private void recognize(Conn c, Session s, Segmenter.Word w) {
        List<JsonNode> in = s.frames.stream()
                .filter(p -> p.get("captureTs").asLong() >= w.startMs() && p.get("captureTs").asLong() <= w.endMs()).toList();
        if (in.isEmpty()) return; // 프레임 0개 구간은 추론하지 않는다
        List<WordModel.Candidate> top3;
        try {
            long t = System.nanoTime();
            top3 = model.top3(model.logits(Preprocess.tensor(in)), allowed(c.skill.get("skillId").asText()));
            log.debug("word {}ms..{}ms ({} frames) -> {} in {}us", w.startMs(), w.endMs(), in.size(), top3, (System.nanoTime() - t) / 1000);
        } catch (ai.onnxruntime.OrtException e) {
            log.warn("word inference failed in {}: {}", s.id, e.toString());
            return;
        }
        if (top3.isEmpty()) return; // 어휘가 비었거나 대조에 실패한 Skill
        if (s.words.isEmpty()) {
            String no = s.id.substring(s.id.lastIndexOf('-') + 1);
            int turn = s.turns.incrementAndGet();
            s.captionId = "C-%s-%03d".formatted(no, turn);
            s.turnId = "T-%s-%03d".formatted(no, turn);
        }
        s.words.add(top3);
        var p = JSON.createObjectNode().put("captionId", s.captionId);
        var glosses = p.putArray("glosses");
        s.words.forEach(top -> glosses.add(top.get(0).gloss()));
        send(c, "recog.partial", s.id, p);
    }

    /** Skill 어휘의 modelIndex 집합. 6.4 대조에 실패하면 빈 집합(인식 결과를 내지 않음)으로 두고 로그를 남긴다. */
    private Set<Integer> allowed(String skillId) {
        Set<Integer> ids = allowed.computeIfAbsent(skillId, id -> {
            JsonNode vocab;
            try {
                vocab = agent.vocab(id);
            } catch (RuntimeException e) { // 배포된 Skill 이 없음 등: 기억하지 않고 다음 단어에 다시 묻는다
                log.warn("vocab unavailable for {}: {}", id, e.toString());
                return null;
            }
            String bad = model.checkVocab(vocab.path("vocab"));
            if (bad != null) {
                // shortcut: /health 에는 아직 안 남긴다 (명세서 6.4). /health 를 만들 때 이 결과를 같이 보여 준다.
                log.error("MODEL_VOCAB_MISMATCH skill {} model {}: {}", id, model.version, bad);
                return Set.of();
            }
            Set<Integer> out = new HashSet<>();
            vocab.path("vocab").forEach(v -> { if (v.has("modelIndex")) out.add(v.get("modelIndex").asInt()); });
            return Set.copyOf(out);
        });
        return ids == null ? Set.of() : ids;
    }

    /** 상태가 바뀔 때만 공무원 웹에 보낸다 (명세서 3.4). 프레임마다 손이 보였다 안 보였다 해도 쏟아지지 않는다. */
    private void recogState(Conn c, Session s, String state, boolean handsInFrame) {
        if (state.equals(s.state)) return;
        s.state = state;
        send(c, "recog.state", s.id, JSON.createObjectNode().put("state", state).put("handsInFrame", handsInFrame));
    }

    /** 명세서 6.1 의 길이를 확인하고 구간 분할에 필요한 값만 꺼낸다. 형식이 틀리면 null. */
    private static Segmenter.Frame frame(JsonNode p) {
        if (p == null || !p.path("captureTs").isIntegralNumber() || p.path("frameW").asInt() < 1 || p.path("frameH").asInt() < 1
                || !p.path("handsVisible").isBoolean()) return null;
        JsonNode lh = p.get("lh"), rh = p.get("rh"), pose = p.get("pose"), face = p.get("face");
        if (!sized(pose, 75) || (lh != null && !sized(lh, 63)) || (rh != null && !sized(rh, 63)) || (face != null && !sized(face, 120))) return null;
        double hipY = Math.max(pose.get(23 * 3 + 1).asDouble(), pose.get(24 * 3 + 1).asDouble());
        return new Segmenter.Frame(p.get("captureTs").asLong(), p.get("handsVisible").asBoolean(), wrist(lh), wrist(rh), hipY);
    }

    private static boolean sized(JsonNode a, int n) { return a != null && a.isArray() && a.size() == n; }

    private static double[] wrist(JsonNode hand) { return hand == null ? null : new double[] {hand.get(0).asDouble(), hand.get(1).asDouble()}; }

    private void endSession(Conn c, JsonNode msg, Long refSeq) {
        if (!c.role.equals("officer")) {
            error(c, "FORBIDDEN", "공무원 화면만 상담을 끝낼 수 있어요.", false, refSeq);
            return;
        }
        String reason = msg.at("/payload/reason").asText();
        if (!Set.of("done", "handoff", "abort").contains(reason)) {
            error(c, "BAD_REQUEST", "reason 은 done, handoff, abort 중 하나예요.", false, refSeq);
            return;
        }
        Session s = sessions.get(c.counter);
        String sid = msg.path("sessionId").asText(null);
        if (s == null || (sid != null && !sid.equals(s.id)) || !sessions.remove(c.counter, s)) {
            error(c, "SESSION_NOT_ACTIVE", "진행 중인 상담이 없어요.", false, refSeq);
            return;
        }
        long endedAt = System.currentTimeMillis();
        ended.values().removeIf(e -> endedAt - e.endedAt > ENDED_KEEP_MS);
        ended.put(s.id, new Ended(c.counter, endedAt));
        // 에이전트가 일지를 만들기 시작하기 전에 보내야 session.ended → journal.ready 순서가 지켜진다
        both(c.counter, "session.ended", s.id, JSON.createObjectNode().put("sessionId", s.id).put("reason", reason)
                .put("endedAt", endedAt).put("turns", s.turns.get()));
        try {
            agent.endSession(s.id, JSON.createObjectNode().put("reason", reason).put("endedAt", iso(endedAt)));
        } catch (RuntimeException e) {
            // 에이전트가 안 받아도 화면은 끝낸다. 일지 누락은 에이전트 쪽 복구 대상.
            log.warn("session end not delivered for {}: {}", s.id, e.toString());
        }
    }

    /**
     * 4.9 에이전트가 만든 이벤트를 단말에 그대로 전달. 끝난 세션은 30분 동안 journal.ready 와 오늘의 요약만.
     * 오늘의 요약은 같은 창구에서 다음 상담이 시작됐으면 보내지 않는다 (다음 민원인에게 보이면 안 된다).
     * @return 받을 단말이 하나라도 연결돼 있었는지
     */
    boolean push(String sessionId, String target, String type, ObjectNode payload) {
        if (!type.equals("doc.cards") && !type.equals("journal.ready") && !type.matches("module\\.[a-z0-9-]+\\.[a-z0-9-]+"))
            throw new AgentException("BAD_EVENT_TYPE", "push 할 수 없는 type: " + type, false);
        if (!Set.of("officer", "tablet", "both").contains(target)) throw new AgentException("BAD_REQUEST", "target 은 officer, tablet, both 중 하나예요.", false);
        String counter = sessions.entrySet().stream().filter(e -> e.getValue().id.equals(sessionId)).map(Map.Entry::getKey).findFirst().orElse(null);
        if (counter == null) {
            Ended e = ended.get(sessionId);
            if (e == null || System.currentTimeMillis() - e.endedAt > ENDED_KEEP_MS) return false;
            if (!type.equals("journal.ready") && !(type.equals("module.summary-card.show") && !sessions.containsKey(e.counter))) return false;
            counter = e.counter;
        }
        boolean delivered = false;
        for (String role : new String[] {"officer", "tablet"}) {
            Conn c = conns.get(role + ":" + counter);
            if (c != null && (target.equals("both") || target.equals(role))) {
                send(c, type, sessionId, payload);
                delivered = true;
            }
        }
        return delivered;
    }

    @Override
    public void afterConnectionClosed(WebSocketSession raw, CloseStatus status) {
        Conn c = (Conn) raw.getAttributes().get("conn");
        // 교체당한 옛 연결은 새 연결을 지우지 않는다
        if (c != null && conns.remove(c.role + ":" + c.counter, c)) broadcastPeer(c.counter);
    }

    /** shortcut: 날짜별 번호를 메모리에서 센다. 재시작해도 겹치지 않게 하루 중 경과 초보다 작아지지 않게 한다 (초당 1건 넘게 시작하면 번호가 밀린다). */
    private synchronized String newSessionId() {
        ZonedDateTime now = ZonedDateTime.now(SEOUL);
        String day = DateTimeFormatter.ofPattern("yyyyMMdd").format(now);
        if (!day.equals(lastDay)) {
            lastDay = day;
            lastNo = 0;
        }
        lastNo = Math.max(lastNo + 1, now.toLocalTime().toSecondOfDay());
        return "S-%s-%04d".formatted(day, lastNo);
    }

    private static String iso(long epochMs) {
        return DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(Instant.ofEpochMilli(epochMs).atZone(SEOUL));
    }

    private void peer(ObjectNode into, String counter) {
        into.put("officer", conns.containsKey("officer:" + counter)).put("tablet", conns.containsKey("tablet:" + counter));
    }

    private void both(String counter, String type, String sessionId, ObjectNode payload) {
        for (String role : new String[] {"officer", "tablet"}) {
            Conn c = conns.get(role + ":" + counter);
            if (c != null) send(c, type, sessionId, payload);
        }
    }

    private void broadcastPeer(String counter) {
        var p = JSON.createObjectNode();
        peer(p, counter);
        both(counter, "peer.status", null, p);
    }

    private void error(Conn c, String code, String message, boolean retryable, Long refSeq) {
        var p = JSON.createObjectNode().put("code", code).put("message", message).put("retryable", retryable);
        if (refSeq != null) p.put("refSeq", refSeq);
        send(c, "error", null, p);
    }

    private void send(Conn c, String type, String sessionId, ObjectNode payload) {
        var m = JSON.createObjectNode().put("type", type).put("v", 1).put("seq", c.seq.incrementAndGet())
                .put("ts", System.currentTimeMillis());
        if (sessionId != null) m.put("sessionId", sessionId);
        m.set("payload", payload);
        try {
            c.ws.sendMessage(new TextMessage(m.toString()));
        } catch (IOException | RuntimeException e) {
            log.warn("send {} to {}:{} failed: {}", type, c.role, c.counter, e.toString());
        }
    }
}
