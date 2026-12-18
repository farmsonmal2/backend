package sonmal.realtime;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.ByteArrayOutputStream;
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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import org.springframework.web.util.UriComponentsBuilder;
import sonmal.agent.AgentException;
import sonmal.agent.AgentService;
import sonmal.agent.Masking;

/**
 * /ws: 토큰 인증, hello, peer.status, ping/pong, session.start/end,
 * kp.frame → recog.state/recog.partial → 문장 끝 caption.show/retry.request,
 * 되묻기 confirm.request/pick/closed/status, 공무원 발화 audio.* → speech.text/sign.play (명세서 2~3장, 4.6, 7.1~7.4, 7.9).
 */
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
    private record Conn(String role, String counter, ObjectNode skill, WebSocketSession ws, AtomicLong seq, Map<Long, Long> sentAt) {
        Conn(String role, String counter, ObjectNode skill, WebSocketSession ws, AtomicLong seq) {
            this(role, counter, skill, ws, seq, new ConcurrentHashMap<>());
        }
    }

    /** client.ack 로 화면에 그린 시각을 받는 이벤트 (3.3). 보낸 시각을 seq 별로 기억해 7.8 의 display 를 잰다. */
    private static final Set<String> ACKED = Set.of("caption.show", "confirm.request", "sign.play");
    private static final int SENT_KEEP = 64; // 연결마다 최근 이만큼만 기억한다 (ack 가 안 오는 화면에서 쌓이지 않게)

    private static final class Session {
        final String id;
        final long startedAt;
        final AtomicInteger turns = new AtomicInteger();
        final Segmenter seg = new Segmenter();
        String state = "idle"; // 마지막으로 보낸 recog.state
        final ArrayDeque<JsonNode> frames = new ArrayDeque<>(); // 진행 중 단어의 kp.frame payload
        final List<Guess> words = new ArrayList<>(); // 이번 문장 단어별 인식 결과
        String captionId, turnId; // 이번 문장, 첫 단어가 끝날 때 정한다
        long t0 = -1; // 첫 프레임 captureTs (verify 의 startMs/endMs 기준)
        // 문장 만들기·verify 는 이 스레드에서 차례로 (7.9). 프레임 처리는 기다리지 않는다.
        final ExecutorService worker = Executors.newSingleThreadExecutor(Thread.ofVirtual().factory());
        final AtomicInteger pending = new AtomicInteger(); // 처리 중·대기 중 문장 수
        volatile boolean signing, handsInFrame, ended;
        volatile String previous; // 마지막으로 전달한 문장 (LLM 말투 맞추기용)
        volatile boolean agentWarned; // 에이전트 무응답 error 는 세션마다 한 번
        final ArrayDeque<Sentence> queue = new ArrayDeque<>(); // 문장 스레드를 기다리는 문장 (7.9). 잠금은 queue 자체
        volatile Confirm confirm; // 열려 있는 되묻기. 한 번에 하나 (문장 스레드가 하나라서)
        final AtomicInteger localConfirmSeq = new AtomicInteger(); // CF-LOCAL-순번
        final Set<String> localConfirmed = ConcurrentHashMap.newKeySet(); // CF-LOCAL 로 확인한 고위험 gloss (4.6: 이 세션 동안만)
        // 공무원 발화 (3.3). 같은 연결의 메시지는 차례로 오므로 utt 는 WS 스레드만 만진다
        String uttId; // 열린 발화의 clientUttId, 없으면 null
        ByteArrayOutputStream pcm;
        // 발화 처리는 문장과 따로, 발화끼리는 차례로 (7.9 "두 방향은 서로 기다리지 않아요")
        final ExecutorService speechWorker = Executors.newSingleThreadExecutor(Thread.ofVirtual().factory());

        Session(String id, long startedAt) {
            this.id = id;
            this.startedAt = startedAt;
        }
    }

    /** 열린 되묻기 (3.5, 4.6). 고르기·마감·상담 종료 중 먼저 온 것이 result 를 채운다. */
    private record Confirm(String id, String captionId, JsonNode items, String draftText, long openedAt, long expiresAt,
            CompletableFuture<Pick> result) {}

    /** picks 는 {itemId, candId, gloss} (4.6 요청 모양). */
    private record Pick(String outcome, JsonNode picks, long at) {}

    private static final int CONFIRM_TIMEOUT_MS = 15000; // 3.2 hello.config 와 같은 값
    private static final int MAX_QUEUE = 3; // 7.9 대기열

    private static final long ENDED_KEEP_MS = 30 * 60_000; // 4.9 끝난 세션 창구 정보를 30분 둔다

    private record Ended(String counter, long endedAt) {}

    record Guess(List<WordModel.Candidate> top3, long startMs, long endMs) {}

    record Sentence(String captionId, String turnId, List<Guess> words) {
        List<String> glosses() { return words.stream().map(w -> w.top3().get(0).gloss()).toList(); }
    }

    private final AgentService agent;
    private final LlmClient llm;
    private final SpeechToText stt;
    private final Map<String, String> tokens = new HashMap<>(); // "role:counter" -> token
    private final Map<String, Conn> conns = new ConcurrentHashMap<>(); // "role:counter" -> 현재 연결
    private final Map<String, Session> sessions = new ConcurrentHashMap<>(); // counter -> 진행 중인 상담
    private final Map<String, Ended> ended = new ConcurrentHashMap<>(); // sessionId -> 끝난 상담 (journal.ready 용)
    private String lastDay = "";
    private long lastNo;

    private final WordModel model;
    private final Map<String, Set<Integer>> allowed = new ConcurrentHashMap<>(); // skillId -> 어휘의 modelIndex

    private final java.time.Duration verifyLimit; // 4.5: 150ms
    private static final ExecutorService VERIFY = Executors.newVirtualThreadPerTaskExecutor(); // 시간 제한을 걸려고 따로 돌린다

    GatewayHandler(AgentService agent, LlmClient llm, SpeechToText stt, @Value("${sonmal.device-tokens}") String deviceTokens,
            @Value("${sonmal.model-dir}") String modelDir, @Value("${sonmal.verify-timeout-ms:150}") long verifyTimeoutMs) throws Exception {
        this.agent = agent;
        this.llm = llm;
        this.stt = stt;
        this.verifyLimit = java.time.Duration.ofMillis(verifyTimeoutMs);
        this.model = loadModel(Path.of(modelDir).toAbsolutePath().normalize());
        log.info("word model {} loaded from {} ({} labels)", model.version, modelDir, model.labels.size());
        for (String e : deviceTokens.split(",")) {
            String[] p = e.trim().split(":", 3);
            if (p.length == 3) tokens.put(p[0] + ":" + p[1], p[2]);
        }
    }

    // 테스트는 Spring 컨텍스트를 여러 개 띄운다. 컨텍스트마다 모델을 다시 읽지 않게 JVM 에 하나만 둔다
    private static final Map<Path, WordModel> MODELS = new HashMap<>();

    private static synchronized WordModel loadModel(Path dir) throws Exception {
        WordModel m = MODELS.get(dir);
        if (m == null) MODELS.put(dir, m = new WordModel(dir));
        return m;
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
        hello.putObject("config").put("kpFpsActive", 30).put("kpFpsIdle", 2).put("confirmTimeoutMs", CONFIRM_TIMEOUT_MS)
                .put("pingIntervalMs", 10000).put("serverTs", System.currentTimeMillis());
        send(conn, "hello", null, hello);
        broadcastPeer(counter);
        // 3.2 재연결 복구: 열려 있는 되묻기를 남은 시간으로 다시 보낸다
        Confirm open = active == null ? null : active.confirm;
        if (open != null && !open.result().isDone()) sendConfirm(conn, active.id, open);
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
            case "client.ack" -> clientAck(c, msg, refSeq);
            case "session.start" -> startSession(c, msg, refSeq);
            case "session.end" -> endSession(c, msg, refSeq);
            case "kp.frame" -> kpFrame(c, msg, refSeq);
            case "confirm.pick" -> confirmPick(c, msg, refSeq);
            case "audio.start" -> audioStart(c, msg, refSeq);
            case "audio.end" -> audioEnd(c, msg, refSeq);
            default -> error(c, "BAD_EVENT_TYPE", "아직 지원하지 않는 이벤트예요.", false, refSeq);
        }
    }

    /** client.ack (3.3): 보낸 시각과 shownAt(서버 시각으로 보정됨)의 차이를 7.8 의 display 로 남긴다. 응답은 없다. */
    private void clientAck(Conn c, JsonNode msg, Long refSeq) {
        JsonNode p = msg.get("payload");
        if (!ACKED.contains(p.path("refType").asText()) || !p.path("refSeq").isIntegralNumber() || !p.path("shownAt").isIntegralNumber()) {
            error(c, "BAD_MESSAGE", "refType(caption.show, confirm.request, sign.play), refSeq, shownAt 이 필요해요.", false, refSeq);
            return;
        }
        Long sent = c.sentAt.remove(p.get("refSeq").asLong());
        if (sent == null) return; // 오래됐거나 다시 연결하기 전의 seq: 잴 수 없으니 버린다
        // shortcut: 7.8 은 문장마다 모든 구간을 Langfuse 에 남기는데, 지금은 display 만 로그로. 지연 기록을 만들 때 이 값을 같이 넣는다
        log.info("latency {} seq {} on {}:{} display {}ms", p.get("refType").asText(), p.get("refSeq").asLong(), c.role, c.counter,
                p.get("shownAt").asLong() - sent);
    }

    private static final int MAX_UTTERANCE_BYTES = 60 * 32000; // 60초 (16kHz × 2바이트). 넘는 음성은 버린다

    /** 공무원 음성 바이너리 프레임 (3.3). 열린 발화가 없으면 버린다. */
    @Override
    protected void handleBinaryMessage(WebSocketSession raw, BinaryMessage message) {
        Conn c = (Conn) raw.getAttributes().get("conn");
        if (c == null || !c.role.equals("officer")) return;
        Session s = sessions.get(c.counter);
        if (s == null || s.pcm == null) return;
        var buf = message.getPayload();
        if (s.pcm.size() + buf.remaining() > MAX_UTTERANCE_BYTES) return;
        byte[] b = new byte[buf.remaining()];
        buf.get(b);
        s.pcm.writeBytes(b);
    }

    private Session officerSession(Conn c, JsonNode msg, Long refSeq) {
        if (!c.role.equals("officer")) {
            error(c, "FORBIDDEN", "공무원 화면만 음성을 보낼 수 있어요.", false, refSeq);
            return null;
        }
        Session s = sessions.get(c.counter);
        String sid = msg.path("sessionId").asText(null);
        if (s == null || (sid != null && !sid.equals(s.id))) {
            error(c, "SESSION_NOT_ACTIVE", "진행 중인 상담이 없어요.", false, refSeq);
            return null;
        }
        return s;
    }

    private void audioStart(Conn c, JsonNode msg, Long refSeq) {
        Session s = officerSession(c, msg, refSeq);
        if (s == null) return;
        JsonNode p = msg.get("payload");
        if (p.path("clientUttId").asText().isBlank() || p.path("sampleRate").asInt() != 16000 || !p.path("format").asText().equals("pcm_s16le")) {
            error(c, "BAD_REQUEST", "clientUttId, sampleRate 16000, format pcm_s16le 이 필요해요.", false, refSeq);
            return;
        }
        if (s.uttId != null) {
            error(c, "AUDIO_ALREADY_OPEN", "이전 발화를 먼저 끝내 주세요.", false, refSeq);
            return;
        }
        s.uttId = p.get("clientUttId").asText();
        s.pcm = new ByteArrayOutputStream();
    }

    private void audioEnd(Conn c, JsonNode msg, Long refSeq) {
        Session s = officerSession(c, msg, refSeq);
        if (s == null) return;
        String id = msg.at("/payload/clientUttId").asText();
        if (s.uttId == null || !s.uttId.equals(id)) {
            error(c, "BAD_REQUEST", "열려 있는 발화가 아니에요: " + id, false, refSeq);
            return;
        }
        byte[] pcm = s.pcm.toByteArray();
        s.uttId = null;
        s.pcm = null;
        String skillId = c.skill.get("skillId").asText();
        try {
            s.speechWorker.execute(() -> {
                try {
                    speech(c.counter, skillId, s, id, pcm);
                } catch (RuntimeException e) {
                    log.error("utterance {} failed in {}", id, s.id, e);
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException e) { // 상담 종료와 엇갈림: 버린다
            log.info("utterance {} dropped, session {} ended", id, s.id);
        }
    }

    /**
     * 공무원 발화 하나 (명세서 10장 21~25): STT → speech.text (공무원 웹) → 쉬운 한국어·gloss → sign.play (태블릿) → /internal/turns.
     */
    private void speech(String counter, String skillId, Session s, String clientUttId, byte[] pcm) {
        if (s.ended) return;
        String text;
        try {
            text = stt.transcribe(pcm);
        } catch (IOException e) {
            log.warn("stt failed for {} in {}: {}", clientUttId, s.id, e.toString());
            Conn o = conns.get("officer:" + counter);
            if (o != null) error(o, "UPSTREAM_TIMEOUT", "음성 인식이 응답하지 않았어요. 다시 말해 주세요.", true, null);
            return;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        }
        Conn o = conns.get("officer:" + counter);
        if (text.isEmpty()) {
            if (o != null) error(o, "STT_EMPTY", "말을 알아듣지 못했어요. 다시 말해 주세요.", true, null);
            return;
        }
        String no = s.id.substring(s.id.lastIndexOf('-') + 1);
        int turn = s.turns.incrementAndGet();
        String utteranceId = "U-%s-%03d".formatted(no, turn), turnId = "T-%s-%03d".formatted(no, turn);
        if (o != null) send(o, "speech.text", s.id, JSON.createObjectNode().put("clientUttId", clientUttId)
                .put("utteranceId", utteranceId).put("turnId", turnId).put("text", text));

        Map<String, JsonNode> vocab = vocab(skillId);
        List<String> keep = highRisk(vocab).stream().filter(text::contains).toList();
        LlmClient.Speech sp = llm.koreanToGloss(text, vocab.keySet(), keep);
        var p = JSON.createObjectNode().put("playId", "P-%s-%03d".formatted(no, turn)).put("utteranceId", utteranceId)
                .put("turnId", turnId).put("text", text).put("easyText", sp.easyText());
        var clips = p.putArray("clips");
        long total = 0;
        List<String> glosses = new ArrayList<>();
        for (JsonNode item : sp.sequence()) {
            JsonNode w = vocab.get(item.path("gloss").asText());
            // shortcut: spell(지문자)은 아직 클립이 없어(4.3 fingerspell 비어 있음) 자막으로만. 지문자 클립이 생기면 자모로 나눠 붙인다 (7.4)
            if (w == null) continue;
            glosses.add(w.get("gloss").asText());
            clips.addObject().put("gloss", w.get("gloss").asText()).put("kind", "word").put("label", w.path("label").asText())
                    .put("clipUrl", w.path("clipUrl").asText()).put("durationMs", w.path("durationMs").asInt());
            total += w.path("durationMs").asInt();
        }
        p.put("totalMs", total);
        Conn t = conns.get("tablet:" + counter);
        if (t != null) send(t, "sign.play", s.id, p);

        var body = JSON.createObjectNode().put("sessionId", s.id).put("turnId", turnId).put("speaker", "officer").put("text", Masking.mask(text));
        Masking.maskGlosses(glosses).forEach(body.putArray("glosses")::add);
        try {
            agent.turn(body);
        } catch (RuntimeException e) {
            log.warn("turn {} not delivered: {}", turnId, e.toString());
        }
    }

    /** 4.11 /health 의 stt. */
    boolean sttUp() { return stt.up(); }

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
        if (s.t0 < 0) s.t0 = f.ts();
        s.frames.add(msg.get("payload"));
        if (s.frames.size() > MAX_WORD_FRAMES) s.frames.poll();
        Segmenter.Step step = s.seg.push(f);
        if (step != null && step.word() != null) recognize(c, s, step.word());
        if (!s.seg.inWord()) s.frames.clear();
        if (step != null && step.sentence() != null && !s.words.isEmpty()) {
            var sentence = new Sentence(s.captionId, s.turnId, List.copyOf(s.words));
            s.words.clear();
            s.captionId = s.turnId = null;
            log.info("sentence {} in {}: {}", sentence.captionId(), s.id, Masking.maskGlosses(sentence.glosses()));
            String skillId = c.skill.get("skillId").asText();
            // 7.9: 대기는 최대 3문장, 넘치면 가장 오래된 것부터 withheld. 작업 하나가 대기열에서 하나를 꺼내므로 버린 문장 몫의 작업은 다음 문장을 맡는다
            Sentence dropped;
            synchronized (s.queue) {
                s.queue.add(sentence);
                dropped = s.queue.size() > MAX_QUEUE ? s.queue.poll() : null;
            }
            if (dropped != null) {
                // shortcut: 검수 기록은 로그에만. 에이전트에 버린 문장을 받는 API 가 생기면 그쪽으로 보낸다
                log.warn("queue full in {}: {} withheld {}", s.id, dropped.captionId(), Masking.maskGlosses(dropped.glosses()));
                caption(c.counter, s, dropped, "withheld", null);
            }
            s.pending.incrementAndGet();
            Runnable job = () -> {
                Sentence next;
                synchronized (s.queue) {
                    next = s.queue.poll();
                }
                try {
                    if (next != null) finishSentence(c.counter, skillId, s, next);
                } catch (RuntimeException e) {
                    log.error("sentence {} failed in {}", next.captionId(), s.id, e);
                    caption(c.counter, s, next, "withheld", null); // 회색 미리 보기만 남지 않게 닫는다
                } finally {
                    s.pending.decrementAndGet();
                    refreshState(c.counter, s);
                }
            };
            try {
                s.worker.execute(job);
            } catch (java.util.concurrent.RejectedExecutionException e) { // 상담 종료와 엇갈림
                s.pending.decrementAndGet();
                boolean mine;
                synchronized (s.queue) {
                    mine = s.queue.remove(sentence);
                }
                if (mine) caption(c.counter, s, sentence, "withheld", null);
            }
        }
        s.signing = s.seg.active();
        s.handsInFrame = f.handsVisible();
        refreshState(c.counter, s);
    }

    /**
     * 문장 하나를 끝낸다 (명세서 7.2, 4.5, 4.7). LLM 초안 → verify → pass 면 caption.show + /internal/turns,
     * retry 면 retry.request. 세션이 이미 끝났으면 withheld (7.9).
     */
    private void finishSentence(String counter, String skillId, Session s, Sentence sentence) {
        if (s.ended) {
            caption(counter, s, sentence, "withheld", null);
            return;
        }
        Map<String, JsonNode> vocab = vocab(skillId);
        Set<String> risk = highRisk(vocab);
        LlmClient.Draft draft = translate(sentence.glosses(), risk, s.previous);

        var req = JSON.createObjectNode().put("sessionId", s.id).put("captionId", sentence.captionId()).put("draftText", draft.text());
        var words = req.putArray("words");
        for (int i = 0; i < sentence.words().size(); i++) {
            Guess g = sentence.words().get(i);
            var w = words.addObject().put("i", i);
            var top = w.putArray("top3");
            g.top3().forEach(cand -> top.addObject().put("gloss", cand.gloss()).put("score", Math.round(cand.score() * 1000) / 1000.0));
            w.put("startMs", g.startMs() - s.t0).put("endMs", g.endMs() - s.t0);
        }
        String decision;
        JsonNode v;
        try {
            v = CompletableFuture.supplyAsync(() -> agent.verify(req), VERIFY).get(verifyLimit.toMillis(), TimeUnit.MILLISECONDS);
            decision = v.path("decision").asText();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            caption(counter, s, sentence, "withheld", null);
            return;
        } catch (ExecutionException | TimeoutException e) {
            // 4.5 를 150ms 안에 못 받음: 실시간 기본 규칙. 고위험 단어가 top3 에 있으면 되묻기, 아니면 통과.
            log.warn("verify unavailable for {}: {}", sentence.captionId(), e.toString());
            if (!s.agentWarned) {
                s.agentWarned = true;
                Conn o = conns.get("officer:" + counter);
                if (o != null) error(o, "AGENT_UNAVAILABLE", "에이전트가 응답하지 않아 기본 규칙으로 확인해요.", true, null);
            }
            v = null;
            decision = localItems(sentence, vocab, s.localConfirmed).isEmpty() ? "pass" : "confirm";
        }
        switch (decision) {
            case "pass" -> deliver(counter, s, sentence, draft, null, null);
            case "retry" -> {
                var p = JSON.createObjectNode().put("captionId", sentence.captionId()).put("reason", "RECOGNITION_LOW")
                        .put("message", v != null && v.hasNonNull("retryMessage") ? v.get("retryMessage").asText() : "수어를 알아보지 못했어요. 다시 한 번 해 주세요.");
                both(counter, "retry.request", s.id, p);
            }
            case "confirm" -> confirm(counter, s, sentence, draft, v, vocab);
            default -> {
                log.error("verify returned unknown decision {} for {}", decision, sentence.captionId());
                caption(counter, s, sentence, "withheld", null);
            }
        }
    }


    /** pass 또는 확인된 문장을 내보낸다: caption.show (delivered·fallback) + /internal/turns. */
    private void deliver(String counter, Session s, Sentence sentence, LlmClient.Draft draft, String confirmId, JsonNode confirmed) {
        String status = draft.fallback() ? "fallback" : "delivered";
        caption(counter, s, sentence, status, draft.text(), confirmId, confirmed);
        if (!draft.fallback()) s.previous = draft.text();
        turn(s, sentence, status, draft.text());
    }

    /**
     * 되묻기 (명세서 3.4~3.6, 4.6, 10장 11~16). 문장 스레드에서 농인이 고르거나 마감될 때까지 기다린다.
     * 그동안 끝난 다음 문장은 대기열에서 기다리고, 닫힌 뒤 바뀐 "이미 확인함"으로 verify 한다 (7.9).
     * v 가 null 이면 에이전트 무응답: CF-LOCAL 되묻기로, 결과를 에이전트에 보내지 않는다.
     */
    private void confirm(String counter, Session s, Sentence sentence, LlmClient.Draft draft, JsonNode v, Map<String, JsonNode> vocab) {
        boolean local = v == null;
        String id = local ? "CF-LOCAL-" + s.localConfirmSeq.incrementAndGet() : v.path("confirmId").asText();
        JsonNode items = local ? localItems(sentence, vocab, s.localConfirmed) : v.path("items");
        if (id.isEmpty() || !items.isArray() || items.isEmpty()) {
            log.error("confirm without confirmId or items for {}", sentence.captionId());
            caption(counter, s, sentence, "withheld", null);
            return;
        }
        int timeoutMs = local ? CONFIRM_TIMEOUT_MS : v.path("timeoutMs").asInt(CONFIRM_TIMEOUT_MS);
        long now = System.currentTimeMillis();
        var cf = new Confirm(id, sentence.captionId(), items, draft.text(), now, now + timeoutMs, new CompletableFuture<>());
        s.confirm = cf;
        caption(counter, s, sentence, "verifying", null, id, null);
        for (String role : new String[] {"tablet", "officer"}) {
            Conn c = conns.get(role + ":" + counter);
            if (c != null) sendConfirm(c, s.id, cf);
        }
        // 마감은 서버가 잰다 (3.5). 태블릿이 끊겨 있어도 시간은 간다
        Pick pick = cf.result().completeOnTimeout(new Pick("timeout", JSON.createArrayNode(), -1), timeoutMs, TimeUnit.MILLISECONDS).join();
        s.confirm = null;

        Conn t = conns.get("tablet:" + counter), o = conns.get("officer:" + counter);
        if (t != null) send(t, "confirm.closed", s.id, JSON.createObjectNode().put("confirmId", id).put("outcome", pick.outcome()));
        if (o != null) send(o, "confirm.status", s.id, JSON.createObjectNode().put("confirmId", id).put("captionId", cf.captionId())
                .put("state", "closed").put("itemCount", items.size()).put("outcome", pick.outcome()));

        boolean ok = pick.outcome().equals("confirmed");
        Sentence chosen = ok ? withPicks(sentence, items, pick.picks()) : sentence;
        LlmClient.Draft finalDraft = !ok || chosen.glosses().equals(sentence.glosses()) ? draft : translate(chosen.glosses(), highRisk(vocab), s.previous);
        if (local) {
            log.info("local confirm {} in {}: {} {}", id, s.id, pick.outcome(), pick.picks());
            if (ok) pick.picks().forEach(p -> { if (vocab.containsKey(p.get("gloss").asText()) && vocab.get(p.get("gloss").asText()).hasNonNull("highRiskType")) s.localConfirmed.add(p.get("gloss").asText()); });
        } else {
            var body = JSON.createObjectNode().put("sessionId", s.id).put("captionId", cf.captionId()).put("outcome", pick.outcome());
            body.set("picks", pick.picks());
            if (ok) body.put("respondedMs", pick.at() - cf.openedAt()).put("finalText", Masking.mask(finalDraft.text()));
            try {
                agent.confirmationResult(id, body);
            } catch (RuntimeException e) {
                log.warn("confirmation result {} not delivered: {}", id, e.toString());
            }
        }
        switch (pick.outcome()) {
            case "confirmed" -> {
                var confirmed = JSON.createArrayNode();
                for (JsonNode p : pick.picks()) {
                    var c = confirmed.addObject().put("gloss", p.get("gloss").asText());
                    JsonNode item = item(items, p.get("itemId").asText());
                    if (item.hasNonNull("highRiskType")) c.put("highRiskType", item.get("highRiskType").asText());
                }
                deliver(counter, s, chosen, finalDraft, id, confirmed);
            }
            case "none_matched" -> {
                caption(counter, s, sentence, "withheld", null, id, null);
                both(counter, "retry.request", s.id, JSON.createObjectNode().put("captionId", sentence.captionId())
                        .put("reason", "NONE_MATCHED").put("message", "맞는 단어가 없었어요. 다시 한 번 해 주세요."));
            }
            default -> caption(counter, s, sentence, "withheld", null, id, null); // timeout: /internal/turns 는 보내지 않는다
        }
    }

    /** 태블릿에는 confirm.request, 공무원 웹에는 confirm.status (waiting). 남은 시간이 없으면 보내지 않는다 (3.2). */
    private void sendConfirm(Conn c, String sessionId, Confirm cf) {
        long remaining = cf.expiresAt() - System.currentTimeMillis();
        if (remaining <= 0) return;
        if (c.role.equals("tablet")) {
            var p = JSON.createObjectNode().put("confirmId", cf.id()).put("captionId", cf.captionId()).put("draftText", cf.draftText());
            p.set("items", cf.items());
            p.put("timeoutMs", remaining).put("expiresAt", cf.expiresAt());
            send(c, "confirm.request", sessionId, p);
        } else {
            send(c, "confirm.status", sessionId, JSON.createObjectNode().put("confirmId", cf.id()).put("captionId", cf.captionId())
                    .put("state", "waiting").put("itemCount", cf.items().size()).put("remainingMs", remaining));
        }
    }

    /** confirm.pick (3.6): 모든 item 을 하나씩 골랐는지 확인하고 되묻기를 닫는다. */
    private void confirmPick(Conn c, JsonNode msg, Long refSeq) {
        if (!c.role.equals("tablet")) {
            error(c, "FORBIDDEN", "태블릿만 되묻기에 답할 수 있어요.", false, refSeq);
            return;
        }
        Session s = sessions.get(c.counter);
        String sid = msg.path("sessionId").asText(null);
        if (s == null || (sid != null && !sid.equals(s.id))) {
            error(c, "SESSION_NOT_ACTIVE", "진행 중인 상담이 없어요.", false, refSeq);
            return;
        }
        JsonNode p = msg.get("payload");
        Confirm cf = s.confirm;
        if (cf == null || !cf.id().equals(p.path("confirmId").asText()) || cf.result().isDone()) {
            error(c, "CONFIRM_EXPIRED", "확인 시간이 지났어요.", false, refSeq);
            return;
        }
        if (!p.path("noneMatched").isBoolean() || !p.path("picks").isArray()) {
            error(c, "BAD_PICK", "confirmId, picks, noneMatched 가 필요해요.", false, refSeq);
            return;
        }
        boolean none = p.get("noneMatched").asBoolean();
        var picks = JSON.createArrayNode();
        if (!none) {
            Map<String, String> chosen = new HashMap<>();
            for (JsonNode pk : p.get("picks")) chosen.put(pk.path("itemId").asText(), pk.path("candId").asText());
            for (JsonNode item : cf.items()) {
                String itemId = item.get("itemId").asText(), cand = chosen.remove(itemId);
                JsonNode found = null;
                for (JsonNode cd : item.path("candidates")) if (cd.path("candId").asText().equals(cand)) found = cd;
                if (found == null) {
                    error(c, "BAD_PICK", "고르지 않은 단어가 있어요: " + itemId, false, refSeq); // 창은 그대로, 다시 고르게 한다
                    return;
                }
                picks.addObject().put("itemId", itemId).put("candId", cand).put("gloss", found.get("gloss").asText());
            }
            if (!chosen.isEmpty()) {
                error(c, "BAD_PICK", "없는 단어예요: " + chosen.keySet(), false, refSeq);
                return;
            }
        }
        if (!cf.result().complete(new Pick(none ? "none_matched" : "confirmed", picks, System.currentTimeMillis())))
            error(c, "CONFIRM_EXPIRED", "확인 시간이 지났어요.", false, refSeq); // 마감과 엇갈림
    }

    private static JsonNode item(JsonNode items, String itemId) {
        for (JsonNode it : items) if (it.get("itemId").asText().equals(itemId)) return it;
        return JSON.createObjectNode();
    }

    /** 고른 후보를 그 단어의 1순위로 올린 문장. */
    private static Sentence withPicks(Sentence sentence, JsonNode items, JsonNode picks) {
        List<Guess> words = new ArrayList<>(sentence.words());
        for (JsonNode p : picks) {
            int i = item(items, p.get("itemId").asText()).path("i").asInt(-1);
            if (i < 0 || i >= words.size()) continue;
            String gloss = p.get("gloss").asText();
            Guess g = words.get(i);
            List<WordModel.Candidate> top = new ArrayList<>();
            top.add(g.top3().stream().filter(cd -> cd.gloss().equals(gloss)).findFirst().orElse(new WordModel.Candidate(-1, gloss, 0)));
            g.top3().stream().filter(cd -> !cd.gloss().equals(gloss)).forEach(top::add);
            words.set(i, new Guess(top, g.startMs(), g.endMs()));
        }
        return new Sentence(sentence.captionId(), sentence.turnId(), words);
    }

    /**
     * 에이전트 무응답 때 실시간 기본 규칙 (10장): top3 에 아직 확인 안 한 고위험 단어가 있는 단어를 되묻는다.
     * 후보는 top3 중 어휘에 있는 것 2~3개.
     */
    private static JsonNode localItems(Sentence sentence, Map<String, JsonNode> vocab, Set<String> confirmed) {
        var items = JSON.createArrayNode();
        for (int i = 0; i < sentence.words().size(); i++) {
            List<WordModel.Candidate> top = sentence.words().get(i).top3();
            JsonNode risky = top.stream().map(cd -> vocab.get(cd.gloss()))
                    .filter(w -> w != null && w.hasNonNull("highRiskType") && !confirmed.contains(w.get("gloss").asText())).findFirst().orElse(null);
            if (risky == null) continue;
            var cands = JSON.createArrayNode();
            for (WordModel.Candidate cd : top) {
                JsonNode w = vocab.get(cd.gloss());
                if (w == null) continue;
                String candId = "c" + (cands.size() + 1);
                cands.addObject().put("candId", candId).put("gloss", cd.gloss()).put("label", w.path("label").asText(cd.gloss()))
                        .put("clipUrl", w.path("clipUrl").asText()).put("thumbUrl", w.path("thumbUrl").asText())
                        .put("score", Math.round(cd.score() * 1000) / 1000.0);
            }
            if (cands.size() < 2) continue; // 고를 것이 하나뿐이면 물을 수 없다
            var item = items.addObject().put("itemId", "w" + i).put("i", i).put("reason", "high_risk")
                    .put("highRiskType", risky.get("highRiskType").asText());
            item.set("candidates", cands);
        }
        return items;
    }

    /** Skill 어휘 gloss → 항목. 못 받으면 빈 맵 (고위험 단어 보존 검사 없이 문장을 만든다). */
    private Map<String, JsonNode> vocab(String skillId) {
        Map<String, JsonNode> out = new HashMap<>();
        try {
            agent.vocab(skillId).path("vocab").forEach(v -> out.put(v.get("gloss").asText(), v));
        } catch (RuntimeException e) {
            log.warn("vocab unavailable for {}: {}", skillId, e.toString());
        }
        return out;
    }

    private static Set<String> highRisk(Map<String, JsonNode> vocab) {
        Set<String> out = new HashSet<>();
        vocab.forEach((g, v) -> { if (v.hasNonNull("highRiskType")) out.add(g); });
        return out;
    }

    /** 7.2 문장 만들기. 고위험 단어는 keepAsIs 로 글자 그대로 남긴다. */
    private LlmClient.Draft translate(List<String> glosses, Set<String> risk, String previous) {
        return llm.glossToKorean(glosses, glosses.stream().filter(risk::contains).distinct().toList(), previous);
    }

    /** 4.10 test/translate: 세션 없이 문장 만들기만. */
    LlmClient.Draft testTranslate(String skillId, List<String> glosses) {
        return translate(glosses, highRisk(vocab(skillId)), null);
    }

    /**
     * 4.10 test/recognize: 녹화 파일(6.3)의 frames 를 상담 때와 같은 분할기(7.1)·단어 모델(6.4)로 돌린다.
     * startMs/endMs 는 첫 프레임 기준 (사람 segments 와 같은 기준). 형식이 틀린 프레임이 있으면 IllegalArgumentException.
     */
    ArrayNode recognizeRecording(String skillId, JsonNode frames) throws ai.onnxruntime.OrtException {
        List<JsonNode> fr = new ArrayList<>();
        frames.forEach(fr::add);
        fr.sort(java.util.Comparator.comparingLong(p -> p.path("captureTs").asLong()));
        var out = JSON.createArrayNode();
        if (fr.isEmpty()) return out;
        long t0 = fr.get(0).path("captureTs").asLong();
        Set<Integer> ids = allowed(skillId);
        var seg = new Segmenter();
        List<Segmenter.Word> words = new ArrayList<>();
        for (JsonNode p : fr) {
            Segmenter.Frame f = frame(p);
            if (f == null) throw new IllegalArgumentException("kp.frame 형식이 다른 프레임: " + p.path("frameId").asText("?"));
            Segmenter.Step st = seg.push(f);
            if (st != null && st.word() != null) words.add(st.word());
        }
        Segmenter.Step last = seg.flush();
        if (last != null && last.word() != null) words.add(last.word());
        for (Segmenter.Word w : words) {
            List<JsonNode> in = fr.stream().filter(p -> p.get("captureTs").asLong() >= w.startMs() && p.get("captureTs").asLong() <= w.endMs()).toList();
            List<WordModel.Candidate> top3 = in.isEmpty() ? List.of() : model.top3(model.logits(Preprocess.tensor(in)), ids);
            if (top3.isEmpty()) continue; // 상담 때처럼 결과 없는 구간은 버린다
            var word = out.addObject().put("i", out.size() - 1);
            var top = word.putArray("top3");
            top3.forEach(c -> top.addObject().put("gloss", c.gloss()).put("score", Math.round(c.score() * 1000) / 1000.0));
            word.put("startMs", w.startMs() - t0).put("endMs", w.endMs() - t0);
        }
        return out;
    }

    /** 4.11 recognizer: 단어 모델이 빈 입력 하나를 추론할 수 있으면 up. */
    boolean recognizerUp() {
        try {
            return model.logits(new float[Preprocess.T][Preprocess.F]).length == model.labels.size();
        } catch (ai.onnxruntime.OrtException e) {
            log.warn("recognizer health check failed: {}", e.toString());
            return false;
        }
    }

    /** caption.show 를 두 화면에 (명세서 3.4). text 는 delivered·fallback 에서만. */
    private void caption(String counter, Session s, Sentence sentence, String status, String text) {
        caption(counter, s, sentence, status, text, null, null);
    }

    private void caption(String counter, Session s, Sentence sentence, String status, String text, String confirmId, JsonNode confirmed) {
        var p = JSON.createObjectNode().put("captionId", sentence.captionId()).put("turnId", sentence.turnId())
                .put("direction", "deaf_to_officer").put("status", status);
        if (text != null) p.put("text", text);
        sentence.glosses().forEach(p.putArray("glosses")::add);
        p.put("speak", text != null);
        if (confirmId != null) p.put("confirmId", confirmId);
        if (confirmed != null) p.set("confirmed", confirmed);
        both(counter, "caption.show", s.id, p);
    }

    /** 전달된 농인 문장을 업무 에이전트에 (4.7). 개인정보를 가린 뒤 보낸다 (7.6). 실패해도 화면은 이미 나갔으므로 로그만. */
    private void turn(Session s, Sentence sentence, String status, String text) {
        List<String> glosses = Masking.maskGlosses(sentence.glosses());
        // 대체 자막은 "#010 #1234" 처럼 숫자 gloss 가 띄어 있어 정규식에 안 걸린다: 이어 붙여 가린 gloss 로 다시 만든다
        String masked = status.equals("fallback") ? LlmClient.fallback(glosses).text() : Masking.mask(text);
        var body = JSON.createObjectNode().put("sessionId", s.id).put("turnId", sentence.turnId()).put("speaker", "deaf")
                .put("text", masked).put("status", status);
        glosses.forEach(body.putArray("glosses")::add);
        try {
            agent.turn(body);
        } catch (RuntimeException e) {
            log.warn("turn {} not delivered: {}", sentence.turnId(), e.toString());
        }
    }

    /** recog.state: 수어 중 > 문장 처리 중 > 대기. 바뀔 때만 공무원 웹에 보낸다 (명세서 3.4). */
    private void refreshState(String counter, Session s) {
        // 계산·비교·전송을 한 번에: 프레임 스레드와 문장 스레드가 엇갈려 화면 상태가 굳지 않게
        synchronized (s) {
            String state = s.signing ? "signing" : s.pending.get() > 0 ? "processing" : "idle";
            if (state.equals(s.state)) return;
            s.state = state;
            Conn o = conns.get("officer:" + counter);
            if (o != null) send(o, "recog.state", s.id, JSON.createObjectNode().put("state", state).put("handsInFrame", s.handsInFrame));
        }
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
        s.words.add(new Guess(top3, w.startMs(), w.endMs()));
        var p = JSON.createObjectNode().put("captionId", s.captionId);
        var glosses = p.putArray("glosses");
        s.words.forEach(g -> glosses.add(g.top3().get(0).gloss()));
        send(c, "recog.partial", s.id, p);
    }

    /** 새 Skill 이 배포되면 (4.12) 다음 단어에서 어휘를 다시 받는다. */
    void forgetVocab(String skillId) { allowed.remove(skillId); }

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
        // 처리 중인 문장은 끝내고, 대기 중인 문장은 withheld 로 닫은 뒤 session.ended (7.9)
        s.ended = true;
        Confirm open = s.confirm;
        if (open != null) open.result().complete(new Pick("timeout", JSON.createArrayNode(), -1)); // 기다리지 않고 마감으로 닫는다
        s.worker.shutdown();
        s.speechWorker.shutdown(); // 끝나지 않은 발화는 기다리고, 열린 발화(audio.end 전)는 버린다
        try {
            // 문장 하나 최악: LLM 2s + verify + turns 3s. 발화는 STT 3s + LLM 2s 라 같은 시간 안에 같이 끝난다
            if (!s.worker.awaitTermination(7, TimeUnit.SECONDS)) log.warn("sentences still running at end of {}", s.id);
            if (!s.speechWorker.awaitTermination(1, TimeUnit.SECONDS)) log.warn("utterances still running at end of {}", s.id);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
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
        // 한 연결에 프레임 스레드와 문장 스레드가 같이 보낸다: seq 발급과 전송을 묶어야 받는 쪽 순서가 seq 와 같다 (2.1)
        synchronized (c) {
            long seq = c.seq.incrementAndGet(), now = System.currentTimeMillis();
            var m = JSON.createObjectNode().put("type", type).put("v", 1).put("seq", seq).put("ts", now);
            if (ACKED.contains(type)) {
                c.sentAt.put(seq, now);
                if (c.sentAt.size() > SENT_KEEP) c.sentAt.keySet().removeIf(k -> k <= seq - SENT_KEEP);
            }
            if (sessionId != null) m.put("sessionId", sessionId);
            m.set("payload", payload);
            try {
                c.ws.sendMessage(new TextMessage(m.toString()));
            } catch (IOException | RuntimeException e) {
                log.warn("send {} to {}:{} failed: {}", type, c.role, c.counter, e.toString());
            }
        }
    }
}
