package sonmal.agent.api;

import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.annotation.Transactional;
import sonmal.agent.TestDb;
import sonmal.realtime.RealtimeApplication;

// 실제 서블릿 컨테이너가 있어야 웹소켓 설정이 뜬다 (RANDOM_PORT)
@SpringBootTest(classes = RealtimeApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "sonmal.device-tokens=officer:CC-003:tok-o,tablet:CC-003:tok-t,officer:HP-001:tok-hp,officer:CC-009:",
        "sonmal.allowed-origins=https://ok.test", "sonmal.admin-username=admin", "sonmal.admin-password=pw",
        "sonmal.jwt-secret=0123456789abcdef0123456789abcdef"})
@AutoConfigureMockMvc
@Import(TestDb.class)
@Transactional
abstract class ApiTestBase {
    static final String SID = "S-20261217-0007";
    @Autowired MockMvc mvc;
    @Autowired JdbcClient db;

    @BeforeEach
    void session() {
        db.sql("""
                INSERT INTO session (session_id, counter_id, skill_id, skill_version, device_type, started_at, ended_at, end_reason)
                SELECT ?, 'CC-003', skill_id, deployed_version, 'monitor_web', '2026-12-17T14:00:40+09:00', '2026-12-17T14:10:20+09:00', 'done'
                FROM skill WHERE skill_id = 'welfare-center'""").param(SID).update();
    }

    void journal(String intent) {
        db.sql("INSERT INTO journal (session_id, journal_id, summary, intent, docs) VALUES (?, 'J-0007', '요약', ?::jsonb, ?::jsonb)")
                .params(SID, intent, "[{\"name\":\"신분증\",\"source\":\"skill_doc\"}]").update();
    }

    void error(ResultActions r, int status, String code) throws Exception {
        r.andExpect(status().is(status)).andExpect(jsonPath("$.code").value(code))
                .andExpect(jsonPath("$.message").isNotEmpty()).andExpect(jsonPath("$.retryable").isBoolean());
    }
}
