package sonmal.agent.api;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.ResultActions;

class JournalApiTest extends ApiTestBase {
    ResultActions read(String sid, String token) throws Exception {
        var req = get("/api/sessions/" + sid + "/journal");
        return mvc.perform(token == null ? req : req.header("X-Device-Token", token));
    }

    @Test
    void officerOfSameCounterReadsJournal() throws Exception {
        journal("{\"code\":\"apply\",\"label\":\"장애인연금 신청\"}");
        db.sql("""
                INSERT INTO turn (session_id, turn_id, speaker, text, status, at) VALUES
                (?, 'T-0007-005', 'officer', '신분증 가져오셨나요?', NULL, '2026-12-17T14:01:45+09:00'),
                (?, 'T-0007-003', 'deaf', '장애인연금을 신청하려고 왔어요.', 'delivered', '2026-12-17T14:01:06+09:00')""").params(SID, SID).update();
        db.sql("""
                INSERT INTO confirmation (session_id, confirm_id, caption_id, items, outcome, picks, needs_review, created_at) VALUES
                (?, 'CF-0007-001', 'C-1', '[]', 'confirmed', '[{"itemId":"w0","candId":"c1","gloss":"장애인연금"}]', false, '2026-12-17T14:01:00+09:00'),
                (?, 'CF-0007-002', 'C-2', '[]', 'timeout', '[]', true, '2026-12-17T14:02:00+09:00'),
                (?, 'CF-0007-003', 'C-3', '[]', NULL, NULL, false, '2026-12-17T14:03:00+09:00')""").params(SID, SID, SID).update();

        read(SID, "tok-o").andExpect(status().isOk()).andExpect(content().json("""
                {"journalId":"J-0007","sessionId":"S-20261217-0007","counterId":"CC-003","skillId":"welfare-center",
                 "startedAt":"2026-12-17T14:00:40+09:00","endedAt":"2026-12-17T14:10:20+09:00","summary":"요약",
                 "intent":{"code":"apply","label":"장애인연금 신청"},"docs":[{"name":"신분증","source":"skill_doc"}],
                 "turns":[{"turnId":"T-0007-003","speaker":"deaf","text":"장애인연금을 신청하려고 왔어요.","status":"delivered","at":"2026-12-17T14:01:06+09:00"},
                          {"turnId":"T-0007-005","speaker":"officer","text":"신분증 가져오셨나요?","at":"2026-12-17T14:01:45+09:00"}],
                 "confirmations":[{"confirmId":"CF-0007-001","outcome":"confirmed","glosses":["장애인연금"]},
                                  {"confirmId":"CF-0007-002","outcome":"timeout","glosses":[]}],
                 "needsReview":true,"aiGenerated":true}""", org.springframework.test.json.JsonCompareMode.STRICT));
    }

    @Test
    void emptySessionStillHasRequiredFields() throws Exception {
        journal(null);
        read(SID, "tok-o").andExpect(status().isOk()).andExpect(jsonPath("$.intent").doesNotExist())
                .andExpect(jsonPath("$.turns").isEmpty()).andExpect(jsonPath("$.confirmations").isEmpty())
                .andExpect(jsonPath("$.needsReview").value(false));
    }

    @Test
    void othersAreRefused() throws Exception {
        journal(null);
        error(read(SID, null), 401, "UNAUTHORIZED");
        error(read(SID, "wrong"), 401, "UNAUTHORIZED");
        error(read(SID, ""), 401, "UNAUTHORIZED"); // 빈 토큰으로 적힌 CC-009 와 맞으면 안 된다
        error(read(SID, "tok-t"), 403, "FORBIDDEN");
        error(read(SID, "tok-hp"), 403, "FORBIDDEN");
    }

    @Test
    void notReadyAndUnknownSession() throws Exception {
        error(read(SID, "tok-o"), 404, "JOURNAL_NOT_READY");
        error(read("S-20261217-9999", "tok-o"), 404, "SESSION_NOT_FOUND");
    }

    @Test
    void onlyAllowedOrigins() throws Exception {
        var url = "/api/sessions/" + SID + "/journal";
        mvc.perform(options(url).header("Origin", "https://ok.test").header("Access-Control-Request-Method", "GET")
                        .header("Access-Control-Request-Headers", "X-Device-Token"))
                .andExpect(status().isOk()).andExpect(header().string("Access-Control-Allow-Origin", "https://ok.test"));
        mvc.perform(get(url).header("Origin", "https://evil.test").header("X-Device-Token", "tok-o")).andExpect(status().isForbidden());
    }
}
