package sonmal.agent.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.jdbc.JdbcTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ContextConfiguration;
import sonmal.agent.TestDb;
import sonmal.realtime.RealtimeApplication;

/** 응답 XML 은 2026-12-18 실제 호출 결과를 줄인 것. */
@JdbcTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import(TestDb.class)
@ContextConfiguration(classes = RealtimeApplication.class)
class WelfareToolsTest {
    @Autowired JdbcClient db;
    final AtomicInteger hits = new AtomicInteger();
    volatile String xml;
    HttpServer server;
    WelfareTools tools;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/", ex -> {
            hits.incrementAndGet();
            byte[] b = xml.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        server.start();
        tools = new WelfareTools(db, "http://localhost:" + server.getAddress().getPort(), "k+/=");
    }

    @AfterEach
    void stop() { server.stop(0); }

    @Test
    void searchMapsCachesAndFallsBackToOldResult() {
        xml = "<wantedList><resultCode>0</resultCode><servList><jurMnofNm>보건복지부</jurMnofNm><servDgst>요약</servDgst><servId>WLF00003249</servId><servNm>장애인연금</servNm></servList></wantedList>";
        var r = tools.search("장애인연금", 10);
        assertEquals("{\"serviceId\":\"WLF00003249\",\"name\":\"장애인연금\",\"summary\":\"요약\",\"agency\":\"보건복지부\"}", r.at("/items/0").toString());
        assertFalse(r.get("cached").asBoolean());
        assertTrue(tools.search("장애인연금", 10).get("cached").asBoolean());
        assertEquals(1, hits.get());

        db.sql("UPDATE tool_cache SET fetched_at = now() - interval '25 hours'").update();
        xml = "<OpenAPI_ServiceResponse><cmmMsgHeader><errMsg>LIMITED</errMsg></cmmMsgHeader></OpenAPI_ServiceResponse>";
        assertTrue(tools.search("장애인연금", 10).get("cached").asBoolean(), "실패하면 오래된 결과라도");
        assertEquals(2, hits.get());
        assertThrows(IllegalStateException.class, () -> tools.search("장애수당", 10));
    }

    @Test
    void noDataAndDetail() {
        xml = "<wantedList><totalCount>0</totalCount><resultCode>40</resultCode><resultMessage>NO DATA FOUND</resultMessage></wantedList>";
        assertEquals(0, tools.search("없음", 10).get("items").size());
        xml = "<wantedDtl><servId>W1</servId><servNm>장애인연금</servNm><tgtrDtlCn>18세 이상</tgtrDtlCn><inqplCtadrList><servSeDetailLink>129</servSeDetailLink></inqplCtadrList><applmetList><servSeDetailLink>주민센터</servSeDetailLink></applmetList><resultCode>0</resultCode></wantedDtl>";
        var d = tools.detail("W1");
        assertEquals("18세 이상", d.get("target").asText());
        assertEquals("주민센터", d.get("applyMethod").asText());
        assertTrue(d.get("documents").isEmpty());
    }

    @Test
    void withoutKeyNothingIsCalled() {
        assertTrue(new WelfareTools(db, "http://localhost:1", "").search("장애인연금", 10).get("items").isEmpty());
    }
}
