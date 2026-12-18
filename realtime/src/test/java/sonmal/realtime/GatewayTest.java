package sonmal.realtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import sonmal.agent.AgentException;
import sonmal.agent.AgentService;
import sonmal.agent.RealtimePort;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(sonmal.agent.TestDb.class) // 에이전트 DB (Docker 필요)
class GatewayTest {
    static final ObjectMapper JSON = new ObjectMapper();
    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        var tokens = new StringBuilder();
        for (String c : new String[] {"CC-003", "CC-101", "CC-102", "CC-103", "CC-104", "CC-105", "CC-106", "CC-107", "CC-108", "CC-109", "CC-110", "CC-111", "CC-112", "CC-113", "CC-114", "CC-115", "CC-116", "CC-404", "HP-001"})
            tokens.append("officer:").append(c).append(":tok-o,tablet:").append(c).append(":tok-t,");
        r.add("sonmal.device-tokens", tokens::toString);
        r.add("sonmal.model-dir", () -> "../models/sign-word/v0"); // 이 테스트는 4단어짜리 v0 모델에 맞춰 쓰였다
        r.add("sonmal.llm-url", () -> "http://localhost:" + llm.port());
        r.add("sonmal.stt-url", () -> "http://localhost:" + stt.getAddress().getPort());
        r.add("sonmal.stt-key", () -> "test-stt-key");
        r.add("sonmal.verify-timeout-ms", () -> "1000"); // 느린 PC 에서 기본 규칙으로 새지 않게. 무응답 테스트는 이보다 길게 늦춘다
    }

    static final MockLlm llm = startLlm();

    static final String SPOKEN = "장애인연금 신청하러 오셨어요?";

    /** Google STT 흉내: 소리가 모두 0 이면 결과 없음, 아니면 SPOKEN. /v1/operations 는 /health 용. */
    static final com.sun.net.httpserver.HttpServer stt = startStt();

    static com.sun.net.httpserver.HttpServer startStt() {
        try {
            var s = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
            s.createContext("/v1/", ex -> {
                String body = "{}";
                if (ex.getRequestURI().getPath().equals("/v1/speech:recognize")) {
                    byte[] pcm = java.util.Base64.getDecoder().decode(JSON.readTree(ex.getRequestBody().readAllBytes()).at("/audio/content").asText());
                    boolean silent = true;
                    for (byte b : pcm) silent &= b == 0;
                    body = silent ? "{}" : JSON.createObjectNode().set("results", JSON.readTree(
                            "[{\"alternatives\":[{\"transcript\":\"" + SPOKEN + "\",\"confidence\":0.9}]}]")).toString();
                }
                byte[] b = body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, b.length);
                try (var out = ex.getResponseBody()) { out.write(b); }
            });
            s.start();
            return s;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    static MockLlm startLlm() {
        try {
            return new MockLlm();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @MockitoSpyBean AgentService agent; // 실제 에이전트. 실패 시험에서만 한 번 예외를 낸다
    @Autowired RealtimePort realtime;
    @Autowired JdbcClient db;

    /** 테스트끼리 세션이 겹치지 않게 창구를 더 만든다. CC-003 은 skills/counters.csv, CC-404 는 없는 창구. */
    @BeforeEach
    void counters() {
        for (String c : new String[] {"CC-101", "CC-102", "CC-103", "CC-104", "CC-105", "CC-106", "CC-107", "CC-108", "CC-109", "CC-110", "CC-111", "CC-112", "CC-113", "CC-114", "CC-115", "CC-116"})
            db.sql("INSERT INTO counter (counter_id, name, skill_id) VALUES (?, ?, 'welfare-center') ON CONFLICT DO NOTHING").params(c, "테스트 창구 " + c).update();
    }

    @LocalServerPort int port;

    static class Client extends TextWebSocketHandler {
        final LinkedBlockingQueue<JsonNode> in = new LinkedBlockingQueue<>();
        final CompletableFuture<CloseStatus> closed = new CompletableFuture<>();
        WebSocketSession ws;

        @Override protected void handleTextMessage(WebSocketSession s, TextMessage m) throws Exception { in.add(JSON.readTree(m.getPayload())); }
        @Override public void afterConnectionClosed(WebSocketSession s, CloseStatus st) { closed.complete(st); }
        JsonNode next() throws Exception { return in.poll(5, TimeUnit.SECONDS); }

        /** 원하는 type 이 올 때까지 읽는다. 5초 안에 안 오면 실패. */
        JsonNode until(String type) throws Exception {
            for (JsonNode n; (n = next()) != null; ) if (n.get("type").asText().equals(type)) return n;
            throw new AssertionError("no " + type + " received");
        }

        void send(String type, String sessionId, String payload) throws IOException {
            ws.sendMessage(new TextMessage("{\"type\":\"%s\",\"v\":1,\"seq\":1,\"ts\":1,%s\"payload\":%s}"
                    .formatted(type, sessionId == null ? "" : "\"sessionId\":\"" + sessionId + "\",", payload)));
        }
    }

    Client connect(String role, String counter, String token) throws Exception {
        var c = new Client();
        var uri = URI.create("ws://localhost:" + port + "/ws?role=" + role + "&counter=" + counter + "&token=" + token);
        c.ws = new StandardWebSocketClient().execute(c, new WebSocketHttpHeaders(), uri).get(5, TimeUnit.SECONDS);
        return c;
    }

    Client officer(String counter) throws Exception { return connect("officer", counter, "tok-o"); }
    Client tablet(String counter) throws Exception { return connect("tablet", counter, "tok-t"); }

    static Set<String> keys(JsonNode n) { var s = new HashSet<String>(); n.fieldNames().forEachRemaining(s::add); return s; }

    static JsonNode example(String name) throws IOException { return JSON.readTree(Files.readString(Path.of("../contracts/examples/" + name + ".json"))); }

    @Test
    void helloMatchesContractExampleAndUsesAgentData() throws Exception {
        var c = officer("CC-003");
        JsonNode hello = c.next();
        JsonNode ex = example("hello");
        assertEquals(keys(ex), keys(hello));
        assertEquals(keys(ex.get("payload")), keys(hello.get("payload")));
        assertEquals(keys(ex.at("/payload/config")), keys(hello.at("/payload/config")));
        assertEquals(1, hello.get("seq").asInt());
        assertEquals("○○동 주민센터 3번 창구", hello.at("/payload/counter/name").asText());
        assertEquals("주민센터 복지 상담", hello.at("/payload/skill/name").asText());
        assertEquals("1.2.0", hello.at("/payload/skill/version").asText());
        c.ws.close();
    }

    @Test
    void unknownCounterIsClosedWith4004() throws Exception {
        assertEquals(4004, officer("CC-404").closed.get(5, TimeUnit.SECONDS).getCode());
    }

    @Test
    void badTokenIsClosedWith4001() throws Exception {
        assertEquals(4001, connect("officer", "CC-003", "wrong").closed.get(5, TimeUnit.SECONDS).getCode());
    }

    @Test
    void secondConnectionReplacesFirst() throws Exception {
        var first = tablet("CC-003");
        first.next(); // hello
        var second = tablet("CC-003");
        assertEquals(4009, first.closed.get(5, TimeUnit.SECONDS).getCode());
        assertEquals("hello", second.next().get("type").asText());
        second.ws.close();
    }

    @Test
    void peerStatusReachesOfficerWhenTabletJoinsAndLeaves() throws Exception {
        var officer = officer("CC-003");
        officer.next(); // hello
        officer.next(); // peer.status (자기 자신)
        var tablet = tablet("CC-003");
        JsonNode joined = officer.next();
        assertEquals("peer.status", joined.get("type").asText());
        assertTrue(joined.at("/payload/tablet").asBoolean());
        tablet.ws.close();
        while (true) { // 태블릿 쪽 입장 알림이 먼저 올 수 있어 끊김 알림까지 읽는다
            JsonNode n = officer.next();
            if (!n.at("/payload/tablet").asBoolean(true)) break;
        }
        officer.ws.close();
    }

    @Test
    void pingGetsPongAndGarbageGetsError() throws Exception {
        var c = officer("CC-003");
        c.next(); c.next();
        c.send("ping", null, "{}");
        assertEquals("pong", c.next().get("type").asText());
        c.ws.sendMessage(new TextMessage("not json"));
        assertEquals("BAD_MESSAGE", c.next().at("/payload/code").asText());
        c.send("nope.x", null, "{}");
        JsonNode err = c.next();
        assertEquals("BAD_EVENT_TYPE", err.at("/payload/code").asText());
        assertEquals(1, err.at("/payload/refSeq").asInt());
        c.ws.close();
    }

    @Test
    void sessionStartAndEndFlow() throws Exception {
        var o = officer("CC-101");
        var t = tablet("CC-101");
        t.until("hello");

        o.send("session.start", null, "{\"deviceType\":\"monitor_web\"}");
        JsonNode started = o.until("session.started");
        assertEquals("session.started", t.until("session.started").get("type").asText());
        String sid = started.get("sessionId").asText();
        assertTrue(sid.matches("S-\\d{8}-\\d{4,}"), sid);
        assertEquals(sid, started.at("/payload/sessionId").asText());
        JsonNode ex = example("session.started");
        assertEquals(keys(ex), keys(started));
        assertEquals(keys(ex.get("payload")), keys(started.get("payload")));
        assertEquals(keys(ex.at("/payload/skill")), keys(started.at("/payload/skill")));
        assertEquals("CC-101", db.sql("SELECT counter_id FROM session WHERE session_id = ?").param(sid).query(String.class).single());

        o.send("session.start", null, "{\"deviceType\":\"monitor_web\"}");
        assertEquals("BAD_REQUEST", o.until("error").at("/payload/code").asText());

        o.send("session.end", sid, "{\"reason\":\"done\"}");
        JsonNode ended = o.until("session.ended");
        assertEquals("session.ended", t.until("session.ended").get("type").asText());
        assertEquals(keys(example("session.ended").get("payload")), keys(ended.get("payload")));
        assertEquals(0, ended.at("/payload/turns").asInt());
        assertEquals(sid, o.until("journal.ready").at("/payload/sessionId").asText()); // session.ended 다음에 온다
        assertEquals("대화 없이 끝난 상담이에요.", db.sql("SELECT summary FROM journal WHERE session_id = ?").param(sid).query(String.class).single());
        assertEquals("done", db.sql("SELECT end_reason FROM session WHERE session_id = ?").param(sid).query(String.class).single());

        o.send("session.end", sid, "{\"reason\":\"done\"}");
        assertEquals("SESSION_NOT_ACTIVE", o.until("error").at("/payload/code").asText());
        o.ws.close();
        t.ws.close();
    }

    @Test
    void sessionStartNeedsTabletAndOfficer() throws Exception {
        var o = officer("CC-102");
        o.until("hello");
        o.send("session.start", null, "{\"deviceType\":\"monitor_web\"}");
        JsonNode offline = o.until("error");
        assertEquals("PEER_OFFLINE", offline.at("/payload/code").asText());
        assertTrue(offline.at("/payload/retryable").asBoolean());
        assertEquals(1, offline.at("/payload/refSeq").asInt());

        var t = tablet("CC-102");
        t.until("hello");
        t.send("session.start", null, "{\"deviceType\":\"monitor_web\"}");
        assertEquals("FORBIDDEN", t.until("error").at("/payload/code").asText());
        o.ws.close();
        t.ws.close();
    }

    @Test
    void agentFailureLeavesNoSessionAndCanRetry() throws Exception {
        var o = officer("CC-103");
        var t = tablet("CC-103");
        t.until("hello");
        doThrow(new IllegalStateException("db down")).doCallRealMethod().when(agent).startSession(any());
        o.send("session.start", null, "{\"deviceType\":\"monitor_web\"}");
        JsonNode err = o.until("error");
        assertEquals("AGENT_UNAVAILABLE", err.at("/payload/code").asText());
        assertTrue(err.at("/payload/retryable").asBoolean());
        o.send("session.start", null, "{\"deviceType\":\"monitor_web\"}");
        JsonNode started = o.until("session.started");
        assertNotNull(started.get("sessionId"));
        o.send("session.end", started.get("sessionId").asText(), "{\"reason\":\"abort\"}");
        o.until("session.ended");
        o.ws.close();
        t.ws.close();
    }

    @Test
    void agentPushReachesTargetAndJournalAfterEnd() throws Exception {
        var o = officer("CC-102");
        var t = tablet("CC-102");
        t.until("hello");
        o.send("session.start", null, "{\"deviceType\":\"monitor_web\"}");
        String sid = o.until("session.started").get("sessionId").asText();
        t.until("session.started");

        JsonNode cards = example("doc.cards").get("payload");
        assertTrue(realtime.push(sid, "officer", "doc.cards", cards));
        JsonNode got = o.until("doc.cards");
        assertEquals(sid, got.get("sessionId").asText());
        assertEquals(cards, got.get("payload"));
        assertEquals("BAD_EVENT_TYPE", assertThrows(AgentException.class, () -> realtime.push(sid, "officer", "caption.show", cards)).code());

        o.send("session.end", sid, "{\"reason\":\"done\"}");
        o.until("session.ended");
        assertFalse(realtime.push(sid, "officer", "doc.cards", cards), "끝난 세션에는 doc.cards 안 보냄 (4.9)");
        o.until("journal.ready"); // 에이전트가 만든 일지
        JsonNode journal = example("journal.ready").get("payload");
        assertTrue(realtime.push(sid, "officer", "journal.ready", journal));
        assertEquals("journal.ready", o.until("journal.ready").get("type").asText());
        assertFalse(realtime.push("S-20000101-0001", "officer", "journal.ready", journal));
        o.ws.close();
        t.ws.close();
    }

    void turn(String sid, int n, String glosses) throws Exception {
        agent.turn(JSON.readTree("{\"sessionId\":\"%s\",\"turnId\":\"T-%d\",\"speaker\":\"deaf\",\"text\":\"전화 010-1234-5678\",\"glosses\":[%s],\"status\":\"delivered\"}".formatted(sid, n, glosses)));
    }

    @Test
    void scenario3SendsAllowanceCardsOnce() throws Exception {
        var o = officer("CC-101");
        var t = tablet("CC-101");
        t.until("hello");
        o.send("session.start", null, "{\"deviceType\":\"monitor_web\"}");
        String sid = o.until("session.started").get("sessionId").asText();
        turn(sid, 1, "\"장애인연금\",\"상담\",\"오다\"");
        turn(sid, 2, "\"장애수당\",\"받다\",\"원하다\"");
        turn(sid, 3, "\"신청\",\"어떻게\"");
        JsonNode p = o.until("doc.cards").get("payload");
        assertEquals("T-3", p.get("turnId").asText(), "급여명만 나온 1·2번에서는 안 뜬다");
        assertEquals("apply_disability_allowance", p.at("/intent/code").asText());
        assertEquals("신분증", p.at("/cards/0/name").asText());
        assertEquals("통장 사본", p.at("/cards/1/name").asText());
        assertEquals("본인 명의, 계좌 확인이 안 될 때만", p.at("/cards/1/note").asText());
        assertEquals("docs/disability-allowance.md#구비서류", p.at("/cards/1/sourceRef").asText());
        turn(sid, 4, "\"신청\",\"어떻게\"");
        assertEquals("전화 [전화번호]", db.sql("SELECT text FROM turn WHERE session_id = ? AND turn_id = 'T-4'").param(sid).query(String.class).single());
        o.send("session.end", sid, "{\"reason\":\"done\"}");
        for (JsonNode n; !(n = o.next()).get("type").asText().equals("session.ended"); ) assertFalse(n.get("type").asText().equals("doc.cards"), "같은 의도는 한 번만");
        JsonNode ready = o.until("journal.ready");
        assertEquals(keys(example("journal.ready").get("payload")), keys(ready.get("payload")));
        // 테스트에는 LLM 이 없어 기록으로 정리한 일지가 남는다
        var row = db.sql("SELECT summary, intent->>'code' AS code, docs->1->>'name' AS doc FROM journal WHERE session_id = ?").param(sid).query().singleRow();
        assertTrue(row.get("summary").toString().startsWith("장애수당 신청 상담이에요. 안내한 내용: 신분증, 통장 사본"), row.toString());
        assertEquals("apply_disability_allowance", row.get("code"));
        assertEquals("통장 사본", row.get("doc"));
        o.ws.close();
        t.ws.close();
    }

    @Test
    void scenario9HospitalWelfareIsDeniedButCardsCome() throws Exception {
        var o = officer("HP-001");
        var t = tablet("HP-001");
        t.until("hello");
        o.send("session.start", null, "{\"deviceType\":\"monitor_web\"}");
        String sid = o.until("session.started").get("sessionId").asText();
        turn(sid, 1, "\"신청\",\"원하다\"");
        JsonNode p = o.until("doc.cards").get("payload");
        assertEquals("신분증", p.at("/cards/0/name").asText());
        assertFalse(p.has("service"));
        assertFalse(db.sql("SELECT allowed FROM audit_log WHERE session_id = ? AND action = 'tool:welfare.search'").param(sid).query(Boolean.class).single());
        turn(sid, 2, "\"코감기\",\"심하다\",\"오다\"");
        assertEquals("이비인후과", o.until("doc.cards").at("/payload/cards/0/name").asText());
        o.send("session.end", sid, "{\"reason\":\"done\"}");
        o.until("session.ended");
        o.ws.close();
        t.ws.close();
    }

    @Test
    void summaryCardReachesTabletOnlyUntilNextSession() throws Exception {
        db.sql("INSERT INTO skill (skill_id, name) VALUES ('summary-test', 'x') ON CONFLICT DO NOTHING").update();
        db.sql("""
                INSERT INTO skill_version (skill_id, version, status, content, origin)
                SELECT 'summary-test', '1.2.0', 'deployed', content || '{"skillId":"summary-test","features":["confirm","doc-guide","journal","summary-card"]}', 'admin'
                FROM skill_version WHERE skill_id = 'welfare-center' AND version = '1.2.0' ON CONFLICT DO NOTHING""").update();
        db.sql("UPDATE skill SET deployed_version = '1.2.0' WHERE skill_id = 'summary-test'").update();
        db.sql("UPDATE counter SET skill_id = 'summary-test' WHERE counter_id = 'CC-103'").update();
        var o = officer("CC-103");
        var t = tablet("CC-103");
        assertEquals("summary-card", t.until("hello").at("/payload/skill/features/3").asText());
        o.send("session.start", null, "{\"deviceType\":\"monitor_web\"}");
        String sid = o.until("session.started").get("sessionId").asText();
        turn(sid, 1, "\"장애수당\",\"신청\"");
        o.until("doc.cards");
        o.send("session.end", sid, "{\"reason\":\"done\"}");
        t.until("session.ended");
        JsonNode card = t.until("module.summary-card.show");
        assertEquals(keys(example("module.summary-card.show").get("payload")), keys(card.get("payload")));
        assertEquals("장애수당 신청", card.at("/payload/topics/0").asText());
        o.send("session.start", null, "{\"deviceType\":\"monitor_web\"}");
        String nextSid = o.until("session.started").get("sessionId").asText();
        assertFalse(realtime.push(sid, "tablet", "module.summary-card.show", card.get("payload")), "다음 민원인에게 앞 상담의 요약이 보이면 안 된다");
        o.send("session.end", nextSid, "{\"reason\":\"done\"}");
        o.until("session.ended");
        o.ws.close();
        t.ws.close();
        db.sql("UPDATE counter SET skill_id = 'welfare-center' WHERE counter_id = 'CC-103'").update();
    }

    @Test
    void testTranslateRunsRealSentencePipeline() throws Exception {
        JsonNode req = JSON.readTree("{\"skillId\":\"welfare-center\",\"glosses\":[\"장애인연금\",\"신청\"]}");
        JsonNode ok = realtime.testTranslate(req);
        assertEquals(Set.of("text", "llmMs", "fallback"), keys(ok)); // 4.10, mock 표시 없음
        assertEquals("장애인연금 신청요.", ok.get("text").asText());
        assertFalse(ok.get("fallback").asBoolean());
        llm.fails = true;
        JsonNode fb = realtime.testTranslate(req);
        assertTrue(fb.get("fallback").asBoolean());
        assertEquals("장애인연금 신청", fb.get("text").asText());
    }

    /** 손목 (x, 0.5) 한 개짜리 kp.frame payload. low=true 면 손목이 엉덩이보다 아래. */
    static String kp(long ts, boolean hands, double x, boolean low) {
        var pose = new double[75];
        pose[23 * 3 + 1] = pose[24 * 3 + 1] = 0.6;
        var lh = new double[63];
        lh[0] = x;
        lh[1] = low ? 0.9 : 0.5;
        return "{\"frameId\":0,\"captureTs\":%d,\"frameW\":1280,\"frameH\":720,\"handsVisible\":%b,%s\"pose\":%s}"
                .formatted(ts, hands, hands ? "\"lh\":" + java.util.Arrays.toString(lh) + "," : "", java.util.Arrays.toString(pose));
    }

    /**
     * 저장소의 단어 모델 v0 은 4단어라 16단어 번호표 어휘와 대조에 실패한다. 인식 시험은 v0 에 맞춘 어휘를 쓴다
     * (오다는 일부러 뺌: 어휘 밖 출력 막기 확인용).
     */
    void useModelV0Vocab() throws IOException {
        doReturn(JSON.readTree("""
                {"skillId":"welfare-center","version":"1.0.0","thresholds":{"tauMin":0.35,"tauLow":0.70},"vocab":[
                {"gloss":"장애인연금","label":"장애인연금","highRiskType":"benefit","modelIndex":0,"confusable":["장애수당"]},
                {"gloss":"장애수당","label":"장애수당","highRiskType":"benefit","modelIndex":1,"confusable":["장애인연금"]},
                {"gloss":"신청","label":"신청","modelIndex":2,"confusable":[]},
                {"gloss":"신분증","label":"신분증","confusable":[]}],"fingerspell":{}}""")).when(agent).vocab("welfare-center");
    }

    @Test
    void kpFramesDriveRecogState() throws Exception {
        verifyAnswers("{\"decision\":\"pass\",\"rule\":4}"); // 되묻기가 열리면 idle 로 안 돌아온다
        var o = officer("CC-104");
        var t = tablet("CC-104");
        t.until("hello");
        o.send("session.start", null, "{\"deviceType\":\"monitor_web\"}");
        String sid = o.until("session.started").get("sessionId").asText();

        long ts = 1000;
        for (int i = 0; i < 20; i++, ts += 33) o.send("kp.frame", sid, kp(ts, true, 0.3 + i * 0.01, false));
        JsonNode signing = o.until("recog.state");
        assertEquals("signing", signing.at("/payload/state").asText());
        assertTrue(signing.at("/payload/handsInFrame").asBoolean());
        assertEquals(keys(example("recog.state")), keys(signing));
        assertEquals(keys(example("recog.state").get("payload")), keys(signing.get("payload")));
        for (int i = 0; i < 40; i++, ts += 33) o.send("kp.frame", sid, kp(ts, false, 0, false));
        JsonNode partial = o.until("recog.partial");
        assertEquals(keys(example("recog.partial")), keys(partial));
        assertEquals(keys(example("recog.partial").get("payload")), keys(partial.get("payload")));
        String no = sid.substring(sid.lastIndexOf('-') + 1);
        assertEquals("C-" + no + "-001", partial.at("/payload/captionId").asText());
        assertEquals(1, partial.at("/payload/glosses").size());
        // v0 어휘에 없는 "오다"(modelIndex 3)는 나오지 않는다
        assertTrue(Set.of("장애인연금", "장애수당", "신청").contains(partial.at("/payload/glosses/0").asText()));
        assertEquals("processing", o.until("recog.state").at("/payload/state").asText());
        assertEquals("idle", o.until("recog.state").at("/payload/state").asText());

        t.send("ping", null, "{}"); // 태블릿은 recog.* 를 받지 않는다 (명세서 3.4·3.5)
        for (JsonNode n; !(n = t.next()).get("type").asText().equals("pong"); )
            assertFalse(n.get("type").asText().startsWith("recog."), "tablet got " + n);
        o.send("session.end", sid, "{\"reason\":\"done\"}");
        o.until("session.ended");
        o.ws.close();
        t.ws.close();
    }

    @Test
    void deployedSkillVocabIsUsedWithoutRestart() throws Exception {
        verifyAnswers("{\"decision\":\"pass\",\"rule\":4}");
        // 장애인연금을 modelIndex 1 로 적은 어휘: labels.json 과 안 맞아 인식 결과를 내지 않는다 (6.4)
        doReturn(JSON.readTree("""
                {"skillId":"welfare-center","version":"9.9.9","vocab":[
                {"gloss":"장애인연금","label":"장애인연금","modelIndex":1,"confusable":[]}],"fingerspell":{}}""")).when(agent).vocab("welfare-center");
        realtime.reloadSkill("welfare-center", "9.9.9");
        try {
            var o = officer("CC-113");
            var t = tablet("CC-113");
            t.until("hello");
            o.send("session.start", null, "{\"deviceType\":\"monitor_web\"}");
            String sid = o.until("session.started").get("sessionId").asText();
            long ts = 1000;
            for (int i = 0; i < 20; i++, ts += 33) o.send("kp.frame", sid, kp(ts, true, 0.3 + i * 0.01, false));
            for (int i = 0; i < 40; i++, ts += 33) o.send("kp.frame", sid, kp(ts, false, 0, false));
            o.send("ping", null, "{}");
            for (JsonNode n; !(n = o.next()).get("type").asText().equals("pong"); )
                assertFalse(n.get("type").asText().equals("recog.partial"), "mismatched vocab must not recognize: " + n);

            useModelV0Vocab(); // 고친 어휘를 배포
            realtime.reloadSkill("welfare-center", "1.0.0");
            for (int i = 0; i < 20; i++, ts += 33) o.send("kp.frame", sid, kp(ts, true, 0.3 + i * 0.01, false));
            for (int i = 0; i < 40; i++, ts += 33) o.send("kp.frame", sid, kp(ts, false, 0, false));
            assertTrue(Set.of("장애인연금", "장애수당", "신청").contains(o.until("recog.partial").at("/payload/glosses/0").asText()));
            end(o, t, sid);
        } finally {
            realtime.reloadSkill("welfare-center", "test"); // 다른 테스트에 틀린 어휘가 남지 않게
        }
    }

    /** 상담을 열고 공무원이 0.3초 말한다 (100ms 프레임 3개). 반환: [공무원, 태블릿, sessionId] */
    Object[] speak(String counter, byte fill) throws Exception {
        var o = officer(counter);
        var t = tablet(counter);
        t.until("hello");
        o.send("session.start", null, "{\"deviceType\":\"monitor_web\"}");
        String sid = o.until("session.started").get("sessionId").asText();
        o.send("audio.start", sid, "{\"clientUttId\":\"u-1\",\"sampleRate\":16000,\"format\":\"pcm_s16le\"}");
        byte[] frame = new byte[3200];
        java.util.Arrays.fill(frame, fill);
        for (int i = 0; i < 3; i++) o.ws.sendMessage(new org.springframework.web.socket.BinaryMessage(frame));
        o.send("audio.end", sid, "{\"clientUttId\":\"u-1\",\"durationMs\":300}");
        return new Object[] {o, t, sid};
    }

    @Test
    void officerSpeechGoesToBothScreensAndAgent() throws Exception {
        var r = speak("CC-114", (byte) 1);
        Client o = (Client) r[0], t = (Client) r[1];
        String sid = (String) r[2];
        JsonNode st = o.until("speech.text");
        assertEquals(keys(example("speech.text").get("payload")), keys(st.get("payload")));
        assertEquals("u-1", st.at("/payload/clientUttId").asText());
        assertEquals(SPOKEN, st.at("/payload/text").asText());
        String no = sid.substring(sid.lastIndexOf('-') + 1);
        assertEquals("U-" + no + "-001", st.at("/payload/utteranceId").asText());

        JsonNode play = t.until("sign.play");
        assertEquals(keys(example("sign.play").get("payload")), keys(play.get("payload")));
        assertEquals(keys(example("sign.play").at("/payload/clips/0")), keys(play.at("/payload/clips/0")));
        assertEquals(st.at("/payload/turnId"), play.at("/payload/turnId"));
        assertEquals(SPOKEN, play.at("/payload/easyText").asText());
        assertEquals("장애인연금", play.at("/payload/clips/0/gloss").asText());
        assertEquals("신청", play.at("/payload/clips/1/gloss").asText());
        assertTrue(play.at("/payload/clips/0/clipUrl").asText().startsWith("/media/clips/"));
        assertEquals(play.at("/payload/clips/0/durationMs").asInt() + play.at("/payload/clips/1/durationMs").asInt(), play.at("/payload/totalMs").asInt());

        end(o, t, sid);
        var turns = ArgumentCaptor.forClass(JsonNode.class);
        Mockito.verify(agent, atLeastOnce()).turn(turns.capture());
        assertTrue(turns.getAllValues().stream().anyMatch(b -> b.path("sessionId").asText().equals(sid) && b.path("speaker").asText().equals("officer")
                && b.path("text").asText().equals(SPOKEN) && b.at("/glosses/0").asText().equals("장애인연금")), turns.getAllValues().toString());
    }

    @Test
    void silenceGivesSttEmptyAndSecondStartIsRefused() throws Exception {
        var r = speak("CC-115", (byte) 0);
        Client o = (Client) r[0], t = (Client) r[1];
        String sid = (String) r[2];
        assertEquals("STT_EMPTY", o.until("error").at("/payload/code").asText());
        o.send("audio.start", sid, "{\"clientUttId\":\"u-2\",\"sampleRate\":16000,\"format\":\"pcm_s16le\"}");
        o.send("audio.start", sid, "{\"clientUttId\":\"u-3\",\"sampleRate\":16000,\"format\":\"pcm_s16le\"}");
        assertEquals("AUDIO_ALREADY_OPEN", o.until("error").at("/payload/code").asText());
        t.send("audio.start", sid, "{\"clientUttId\":\"u-4\",\"sampleRate\":16000,\"format\":\"pcm_s16le\"}");
        assertEquals("FORBIDDEN", t.until("error").at("/payload/code").asText());
        end(o, t, sid);
    }

    @Test
    void testRecognizeRunsRecordingThroughSegmenterAndModel() throws Exception {
        useModelV0Vocab(); // 테스트 설정은 4단어 v0 모델
        realtime.reloadSkill("welfare-center", "test");
        try {
            JsonNode res = realtime.testRecognize(JSON.readTree("{\"skillId\":\"welfare-center\",\"recordingPath\":\"eval/recordings/장애인연금__P01__05.kp.json\"}"));
            assertFalse(res.has("mock"));
            assertTrue(res.get("recognizeMs").asLong() >= 0);
            JsonNode words = res.get("words");
            assertFalse(words.isEmpty(), res.toString());
            JsonNode w = words.get(0);
            assertEquals(0, w.get("i").asInt());
            assertTrue(w.get("top3").size() >= 1 && w.get("top3").size() <= 3);
            assertTrue(Set.of("장애인연금", "장애수당", "신청").contains(w.at("/top3/0/gloss").asText()), w.toString()); // v0 어휘 안에서만
            // 녹화의 사람 구간(약 300~1900ms)과 겹친다
            assertTrue(w.get("startMs").asLong() < 1900 && w.get("endMs").asLong() > 300, w.toString());

            for (String bad : new String[] {"../hospital/eval/recordings/x.kp.json", "eval/recordings/없음.kp.json", "SKILL.md"}) {
                var e = assertThrows(AgentException.class, () -> realtime.testRecognize(
                        JSON.createObjectNode().put("skillId", "welfare-center").put("recordingPath", bad)));
                assertEquals("BAD_REQUEST", e.code(), bad);
            }
        } finally {
            realtime.reloadSkill("welfare-center", "test");
        }
    }

    @Test
    void kpFrameEdgeCases() throws Exception {
        var o = officer("CC-102");
        o.until("hello");
        o.send("kp.frame", null, kp(1000, true, 0.3, false)); // 상담 전: 조용히 버린다
        o.send("ping", null, "{}");
        for (JsonNode n; !(n = o.next()).get("type").asText().equals("pong"); )
            assertTrue(!n.get("type").asText().equals("error"), "frame before session must not answer with error: " + n);

        var t = tablet("CC-102");
        t.until("hello");
        t.send("kp.frame", null, kp(1000, true, 0.3, false));
        assertEquals("FORBIDDEN", t.until("error").at("/payload/code").asText());
        o.ws.close();
        t.ws.close();
    }

    @AfterEach
    void resetLlm() { llm.fails = false; }

    /** verify(4.5) 답을 정해 둔다. 어휘도 v0 에 맞춘다. */
    void verifyAnswers(String json) throws IOException {
        useModelV0Vocab();
        doReturn(JSON.readTree(json)).when(agent).verify(any());
    }

    /** 상담을 열고 한 단어짜리 문장을 수어한다 (움직임 20프레임 → 손 내림 1.3초). 반환: [공무원, 태블릿, sessionId] */
    Object[] signOneWordSentence(String counter) throws Exception {
        var o = officer(counter);
        var t = tablet(counter);
        t.until("hello");
        o.send("session.start", null, "{\"deviceType\":\"monitor_web\"}");
        String sid = o.until("session.started").get("sessionId").asText();
        long ts = 1000;
        for (int i = 0; i < 20; i++, ts += 33) o.send("kp.frame", sid, kp(ts, true, 0.3 + i * 0.01, false));
        for (int i = 0; i < 40; i++, ts += 33) o.send("kp.frame", sid, kp(ts, false, 0, false));
        return new Object[] {o, t, sid};
    }

    void end(Client o, Client t, String sid) throws Exception {
        o.send("session.end", sid, "{\"reason\":\"done\"}");
        o.until("session.ended");
        o.ws.close();
        t.ws.close();
    }

    @Test
    void sentenceIsDeliveredToBothScreensAndSentToAgent() throws Exception {
        verifyAnswers("{\"decision\":\"pass\",\"rule\":4}");
        var r = signOneWordSentence("CC-105");
        Client o = (Client) r[0], t = (Client) r[1];
        String sid = (String) r[2];
        String gloss = o.until("recog.partial").at("/payload/glosses/0").asText();

        JsonNode cap = o.until("caption.show");
        assertEquals("delivered", cap.at("/payload/status").asText());
        assertEquals(gloss + "요.", cap.at("/payload/text").asText());
        assertEquals(gloss, cap.at("/payload/glosses/0").asText());
        assertTrue(cap.at("/payload/speak").asBoolean());
        assertEquals("deaf_to_officer", cap.at("/payload/direction").asText());
        assertEquals(cap.at("/payload/captionId").asText().replace("C-", "T-"), cap.at("/payload/turnId").asText());
        assertTrue(keys(example("caption.show.delivered").get("payload")).containsAll(keys(cap.get("payload"))));
        while (!o.until("recog.state").at("/payload/state").asText().equals("idle")) {} // 문장을 끝내면 idle 로 돌아온다
        assertEquals(cap.get("payload"), t.until("caption.show").get("payload"));

        var vreqs = ArgumentCaptor.forClass(JsonNode.class);
        Mockito.verify(agent, atLeastOnce()).verify(vreqs.capture());
        JsonNode vreq = vreqs.getValue();
        assertEquals(gloss + "요.", vreq.get("draftText").asText());
        assertEquals(gloss, vreq.at("/words/0/top3/0/gloss").asText());
        assertTrue(vreq.at("/words/0/startMs").asLong() >= 0);
        end(o, t, sid);
        var turns = ArgumentCaptor.forClass(JsonNode.class);
        Mockito.verify(agent, atLeastOnce()).turn(turns.capture());
        assertTrue(turns.getAllValues().stream().anyMatch(b -> b.path("speaker").asText().equals("deaf")
                && b.path("status").asText().equals("delivered") && b.path("sessionId").asText().equals(sid)), turns.getAllValues().toString());
    }

    @Test
    void clientAckIsAcceptedWithoutError() throws Exception {
        verifyAnswers("{\"decision\":\"pass\",\"rule\":4}");
        var r = signOneWordSentence("CC-116");
        Client o = (Client) r[0], t = (Client) r[1];
        JsonNode cap = o.until("caption.show");
        o.send("client.ack", (String) r[2], "{\"refType\":\"caption.show\",\"refSeq\":%d,\"shownAt\":%d}"
                .formatted(cap.get("seq").asLong(), System.currentTimeMillis()));
        o.send("client.ack", (String) r[2], "{\"refType\":\"caption.show\",\"refSeq\":99999,\"shownAt\":1}"); // 모르는 seq 도 조용히
        o.send("ping", null, "{}");
        for (JsonNode n; !(n = o.next()).get("type").asText().equals("pong"); )
            assertFalse(n.get("type").asText().equals("error"), "client.ack must not answer with error: " + n);
        o.send("client.ack", (String) r[2], "{\"refType\":\"hello\",\"refSeq\":1,\"shownAt\":1}");
        assertEquals("BAD_MESSAGE", o.until("error").at("/payload/code").asText());
        end(o, t, (String) r[2]);
    }

    @Test
    void llmFailureGivesFallbackCaption() throws Exception {
        verifyAnswers("{\"decision\":\"pass\",\"rule\":4}");
        llm.fails = true;
        var r = signOneWordSentence("CC-106");
        Client o = (Client) r[0];
        String gloss = o.until("recog.partial").at("/payload/glosses/0").asText();
        JsonNode cap = o.until("caption.show");
        assertEquals("fallback", cap.at("/payload/status").asText());
        assertEquals(gloss, cap.at("/payload/text").asText());
        end(o, (Client) r[1], (String) r[2]);
    }

    @Test
    void retryDecisionAsksAgainWithoutCaption() throws Exception {
        verifyAnswers("{\"decision\":\"retry\",\"rule\":1,\"retryMessage\":\"수어를 알아보지 못했어요. 다시 한 번 해 주세요.\"}");
        var r = signOneWordSentence("CC-107");
        Client o = (Client) r[0], t = (Client) r[1];
        JsonNode retry = o.until("retry.request");
        assertEquals(keys(example("retry.request").get("payload")), keys(retry.get("payload")));
        assertEquals("RECOGNITION_LOW", retry.at("/payload/reason").asText());
        assertEquals(retry.get("payload"), t.until("retry.request").get("payload"));
        o.send("ping", null, "{}");
        for (JsonNode n; !(n = o.next()).get("type").asText().equals("pong"); ) assertFalse(n.get("type").asText().equals("caption.show"));
        end(o, t, (String) r[2]);
    }

    static final String CONFIRM_ITEMS = """
            [{"itemId":"w0","i":0,"reason":"high_risk","highRiskType":"benefit","candidates":[
            {"candId":"c1","gloss":"장애인연금","label":"장애인연금","clipUrl":"/a.mp4","thumbUrl":"/a.jpg","score":0.612},
            {"candId":"c2","gloss":"장애수당","label":"장애수당","clipUrl":"/b.mp4","thumbUrl":"/b.jpg","score":0.301}]}]""";

    void confirmAnswers(String confirmId, int timeoutMs) throws IOException {
        verifyAnswers("{\"decision\":\"confirm\",\"rule\":2,\"confirmId\":\"%s\",\"timeoutMs\":%d,\"items\":%s}".formatted(confirmId, timeoutMs, CONFIRM_ITEMS));
        doReturn(JSON.readTree("{\"needsReview\":false}")).when(agent).confirmationResult(any(), any());
    }

    @Test
    void confirmPickDeliversChosenWordAndReportsResult() throws Exception {
        confirmAnswers("CF-TEST-001", 15000);
        var r = signOneWordSentence("CC-108");
        Client o = (Client) r[0], t = (Client) r[1];
        String sid = (String) r[2];

        JsonNode verifying = o.until("caption.show");
        assertEquals("verifying", verifying.at("/payload/status").asText());
        assertEquals("CF-TEST-001", verifying.at("/payload/confirmId").asText());
        JsonNode waiting = o.until("confirm.status");
        assertEquals(keys(example("confirm.status.waiting").get("payload")), keys(waiting.get("payload")));
        assertEquals("waiting", waiting.at("/payload/state").asText());

        JsonNode req = t.until("confirm.request");
        assertEquals(keys(example("confirm.request").get("payload")), keys(req.get("payload")));
        assertEquals(verifying.at("/payload/captionId"), req.at("/payload/captionId"));
        assertEquals("장애수당", req.at("/payload/items/0/candidates/1/gloss").asText());
        assertTrue(req.at("/payload/timeoutMs").asLong() <= 15000);

        t.send("confirm.pick", sid, "{\"confirmId\":\"CF-TEST-001\",\"picks\":[{\"itemId\":\"w0\",\"candId\":\"c9\"}],\"noneMatched\":false}");
        assertEquals("BAD_PICK", t.until("error").at("/payload/code").asText()); // 창은 그대로
        t.send("confirm.pick", sid, "{\"confirmId\":\"CF-TEST-001\",\"picks\":[{\"itemId\":\"w0\",\"candId\":\"c2\"}],\"noneMatched\":false}");

        JsonNode closed = t.until("confirm.closed");
        assertEquals(keys(example("confirm.closed").get("payload")), keys(closed.get("payload")));
        assertEquals("confirmed", closed.at("/payload/outcome").asText());
        JsonNode st = o.until("confirm.status");
        assertEquals(keys(example("confirm.status.closed").get("payload")), keys(st.get("payload")));
        assertEquals("confirmed", st.at("/payload/outcome").asText());

        JsonNode cap = o.until("caption.show");
        assertEquals("delivered", cap.at("/payload/status").asText());
        assertEquals("장애수당", cap.at("/payload/glosses/0").asText()); // 고른 후보로 문장을 다시 만든다
        assertEquals("장애수당요.", cap.at("/payload/text").asText());
        assertEquals("CF-TEST-001", cap.at("/payload/confirmId").asText());
        assertEquals("장애수당", cap.at("/payload/confirmed/0/gloss").asText());
        assertEquals("benefit", cap.at("/payload/confirmed/0/highRiskType").asText());
        assertEquals(cap.get("payload"), t.until("caption.show").get("payload"));

        var body = ArgumentCaptor.forClass(JsonNode.class);
        Mockito.verify(agent).confirmationResult(Mockito.eq("CF-TEST-001"), body.capture());
        assertEquals("confirmed", body.getValue().get("outcome").asText());
        assertEquals("장애수당", body.getValue().at("/picks/0/gloss").asText());
        assertEquals("장애수당요.", body.getValue().get("finalText").asText());
        assertTrue(body.getValue().get("respondedMs").asLong() >= 0);
        end(o, t, sid);
        var turns = ArgumentCaptor.forClass(JsonNode.class);
        Mockito.verify(agent, atLeastOnce()).turn(turns.capture());
        assertTrue(turns.getAllValues().stream().anyMatch(b -> b.path("sessionId").asText().equals(sid) && b.path("status").asText().equals("delivered")));
    }

    @Test
    void confirmTimeoutWithholdsAndLatePickExpires() throws Exception {
        confirmAnswers("CF-TEST-002", 300);
        var r = signOneWordSentence("CC-110");
        Client o = (Client) r[0], t = (Client) r[1];
        String sid = (String) r[2];
        t.until("confirm.request");
        assertEquals("timeout", t.until("confirm.closed").at("/payload/outcome").asText());
        JsonNode cap;
        while ((cap = o.until("caption.show")).at("/payload/status").asText().equals("verifying")) {}
        assertEquals("withheld", cap.at("/payload/status").asText());
        assertEquals("CF-TEST-002", cap.at("/payload/confirmId").asText());
        assertFalse(cap.get("payload").has("text"));
        t.send("confirm.pick", sid, "{\"confirmId\":\"CF-TEST-002\",\"picks\":[{\"itemId\":\"w0\",\"candId\":\"c1\"}],\"noneMatched\":false}");
        assertEquals("CONFIRM_EXPIRED", t.until("error").at("/payload/code").asText());
        var body = ArgumentCaptor.forClass(JsonNode.class);
        Mockito.verify(agent).confirmationResult(Mockito.eq("CF-TEST-002"), body.capture());
        assertEquals("timeout", body.getValue().get("outcome").asText());
        end(o, t, sid);
    }

    @Test
    void noneMatchedWithholdsAndAsksAgain() throws Exception {
        confirmAnswers("CF-TEST-003", 15000);
        var r = signOneWordSentence("CC-111");
        Client o = (Client) r[0], t = (Client) r[1];
        String sid = (String) r[2];
        t.until("confirm.request");
        t.send("confirm.pick", sid, "{\"confirmId\":\"CF-TEST-003\",\"picks\":[],\"noneMatched\":true}");
        assertEquals("none_matched", t.until("confirm.closed").at("/payload/outcome").asText());
        JsonNode cap;
        while ((cap = o.until("caption.show")).at("/payload/status").asText().equals("verifying")) {}
        assertEquals("withheld", cap.at("/payload/status").asText());
        assertEquals("NONE_MATCHED", o.until("retry.request").at("/payload/reason").asText());
        end(o, t, sid);
    }

    @Test
    void reconnectedTabletGetsOpenConfirmAgain() throws Exception {
        confirmAnswers("CF-TEST-004", 15000);
        var r = signOneWordSentence("CC-112");
        Client o = (Client) r[0], t = (Client) r[1];
        String sid = (String) r[2];
        t.until("confirm.request");
        var t2 = tablet("CC-112");
        t2.until("hello");
        JsonNode again = t2.until("confirm.request");
        assertEquals("CF-TEST-004", again.at("/payload/confirmId").asText());
        assertTrue(again.at("/payload/timeoutMs").asLong() < 15000);
        end(o, t2, sid); // 상담 종료가 열린 되묻기를 마감으로 닫는다
    }

    @Test
    void slowVerifyFallsBackToLocalRuleAndWarnsOnce() throws Exception {
        useModelV0Vocab();
        doAnswer(inv -> {
            Thread.sleep(1500);
            return inv.callRealMethod();
        }).when(agent).verify(any());
        var r = signOneWordSentence("CC-109");
        Client o = (Client) r[0];
        JsonNode err = o.until("error");
        assertEquals("AGENT_UNAVAILABLE", err.at("/payload/code").asText());
        // v0 어휘 top3 에는 항상 고위험 단어(장애인연금·장애수당)가 있어 기본 규칙은 CF-LOCAL 되묻기
        Client t = (Client) r[1];
        JsonNode req = t.until("confirm.request");
        String id = req.at("/payload/confirmId").asText();
        assertTrue(id.startsWith("CF-LOCAL-"), id);
        String gloss = req.at("/payload/items/0/candidates/0/gloss").asText();
        t.send("confirm.pick", (String) r[2], "{\"confirmId\":\"%s\",\"picks\":[{\"itemId\":\"%s\",\"candId\":\"c1\"}],\"noneMatched\":false}"
                .formatted(id, req.at("/payload/items/0/itemId").asText()));
        JsonNode cap;
        while ((cap = o.until("caption.show")).at("/payload/status").asText().equals("verifying")) {}
        assertEquals("delivered", cap.at("/payload/status").asText());
        assertTrue(cap.get("payload").get("glosses").toString().contains(gloss));
        Mockito.verify(agent, Mockito.never()).confirmationResult(Mockito.eq(id), any()); // CF-LOCAL 은 에이전트에 보내지 않는다 (4.6)
        end(o, t, (String) r[2]);
    }
}
