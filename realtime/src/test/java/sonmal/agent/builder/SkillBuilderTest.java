package sonmal.agent.builder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doReturn;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;
import sonmal.agent.AgentException;
import sonmal.agent.AgentService;
import sonmal.agent.TestDb;
import sonmal.agent.eval.EvalRunner;
import sonmal.agent.llm.Llm;
import sonmal.agent.skill.SkillStore;
import sonmal.realtime.RealtimeApplication;

@SpringBootTest(classes = RealtimeApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@Import(TestDb.class)
@Transactional
class SkillBuilderTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final String DRAFT = """
            {"skillId":"bank-counter","name":"은행 창구","description":"통장 상담","glosses":["신분증","대출"],
             "intents":[{"code":"open_account","label":"통장 만들기","triggerGlosses":["통장"]},{"code":"pension","label":"연금 문의","triggerGlosses":["장애인연금"]}],
             "highRisk":[{"type":"account","gloss":"통장"}],"features":["journal"],"confirmMode":"strict","tools":["welfare.search"]}""";
    @Autowired SkillBuilder builder;
    @Autowired SkillStore skills;
    @Autowired EvalRunner eval;
    @Autowired AgentService agent;
    @Autowired MockMvc mvc;
    @MockitoSpyBean Llm llm;

    static JsonNode json(String s) throws Exception { return JSON.readTree(s); }

    void refused(String body) {
        var e = assertThrows(AgentException.class, () -> builder.compose("welfare-center", json(body)));
        assertEquals("BAD_REQUEST", e.code());
    }

    @Test
    void composeMakesDraftThatCanBeEvaluatedAndDeployed() throws Exception {
        JsonNode r = builder.compose("welfare-center", json("""
                {"features":["confirm","doc-guide","journal","summary-card"],"providers":{"generator":"gloss-join"},"policy":{"confirm":{"mode":"strict","timeoutMs":20000}}}"""));
        assertEquals("1.2.1", r.get("version").asText());
        assertEquals("1.2.0", skills.deployedVersion("welfare-center").orElseThrow(), "저장만으로는 운영에 안 쓴다");
        JsonNode c = builder.composition("welfare-center");
        assertEquals("1.2.1", c.get("version").asText());
        assertEquals("strict", c.at("/policy/confirm/mode").asText());
        assertEquals(3, c.at("/policy/confirm/maxQueue").asInt(), "안 보낸 값은 그대로");
        String run = eval.begin("welfare-center", "1.2.1");
        assertTrue(eval.execute(run, "welfare-center", "1.2.1"));
        eval.deploy("welfare-center", run);
        assertEquals("summary-card", agent.skillInfo("welfare-center").at("/features/3").asText());
    }

    @Test
    void composeRefusesUnsafeOrUnknown() {
        for (String b : new String[] {"{\"features\":[\"journal\"]}", "{\"features\":[\"confirm\",\"x\"]}", "{\"providers\":{\"stt\":\"x\"}}", "{\"providers\":{\"x\":\"whisper\"}}",
                "{\"policy\":{\"confirm\":{\"mode\":\"off\"}}}", "{\"policy\":{\"confirm\":{\"timeoutMs\":1}}}", "{\"policy\":{\"x\":{\"y\":1}}}",
                "{\"tools\":{\"allow\":[]}}", "{\"risk\":{}}", "{\"thresholds\":{\"tauLow\":0}}", "{}", "{\"features\":[\"confirm\",\"doc-guide\",\"journal\"]}"}) refused(b);
    }

    @Test
    void draftBecomesSkillWithBorrowedWords() throws Exception {
        JsonNode r = builder.create(json(DRAFT));
        assertEquals("draft", r.get("deployState").asText());
        assertTrue(r.get("needs").toString().contains("대출"), "영상이 없는 단어는 사람이 할 일로");
        JsonNode c = skills.content("bank-counter", "0.1.0").orElseThrow();
        assertEquals("[\"confirm\",\"journal\"]", c.get("features").toString(), "되묻기는 항상 켜짐");
        assertEquals("[{\"tool\":\"docs.search\",\"maxCallsPerSession\":10}]", c.at("/tools/allow").toString(), "초안으로 도구 권한을 못 바꾼다");
        String run = eval.begin("bank-counter", "0.1.0");
        assertTrue(eval.execute(run, "bank-counter", "0.1.0"), () -> eval.toString());
        eval.deploy("bank-counter", run);
        JsonNode vocab = agent.vocab("bank-counter").get("vocab");
        for (JsonNode v : vocab) assertTrue(v.get("clipUrl").asText().matches("/media/clips/(welfare-center|hospital)/.+"), v.toString());
        assertEquals("BAD_REQUEST", assertThrows(AgentException.class, () -> builder.create(json(DRAFT.replace("bank-counter", "Bank!")))).code());
        assertEquals("BAD_REQUEST", assertThrows(AgentException.class, () -> builder.create(json("{\"skillId\":\"empty-one\",\"name\":\"x\"}"))).code());
    }

    @Test
    void existingSkillIsNotOverwritten() throws Exception {
        assertTrue(assertThrows(AgentException.class, () -> builder.create(json(DRAFT.replace("bank-counter", "hospital")))).getMessage().contains("이미 있는"));
    }

    @Test
    void chatReturnsCheckedDraftAndFailsClearlyWithoutLlm() throws Exception {
        JsonNode ask = json("{\"messages\":[{\"role\":\"user\",\"text\":\"은행 창구용 만들어 줘\"}]}");
        assertEquals("UPSTREAM_TIMEOUT", assertThrows(AgentException.class, () -> builder.chat(ask)).code());
        doReturn(json("{\"reply\":\"어떤 업무를 하나요?\",\"options\":[\"통장\",\"대출\"],\"draft\":" + DRAFT + "}")).when(llm).json(any(), any(), any(), anyInt());
        JsonNode r = builder.chat(ask);
        assertEquals("어떤 업무를 하나요?", r.get("reply").asText());
        assertFalse(r.at("/draft/glosses").toString().contains("대출"));
        assertEquals("[{\"type\":\"account\",\"gloss\":\"통장\"},{\"type\":\"benefit\",\"gloss\":\"장애인연금\"}]", r.at("/draft/highRisk").toString());
        assertEquals(4, r.get("evalCases").size());
        assertEquals("[\"대출\"]", r.at("/draft/wanted/glosses").toString());
        assertEquals("BAD_REQUEST", assertThrows(AgentException.class, () -> builder.chat(json("{\"messages\":[{\"role\":\"system\",\"text\":\"x\"}]}"))).code());
    }

    @Test
    void topicsWithoutClipsAreRememberedUntilSave() throws Exception {
        JsonNode loan = json(DRAFT.replace("[{\"code\":\"open_account\"", "[{\"code\":\"loan\",\"label\":\"대출 상담\",\"triggerGlosses\":[\"대출\"]},{\"code\":\"open_account\""));
        doReturn(json("{\"reply\":\"a\",\"options\":[],\"draft\":" + loan + "}")).when(llm).json(any(), any(), any(), anyInt());
        JsonNode draft = builder.chat(json("{\"messages\":[{\"role\":\"user\",\"text\":\"대출\"}]}")).get("draft");
        assertEquals("loan", draft.at("/wanted/intents/0/code").asText());
        assertEquals(1, draft.at("/wanted/intents").size());
        JsonNode saved = builder.create(draft);
        assertTrue(saved.get("needs").toString().contains("대출"), saved.toString());
        assertEquals(2, skills.content("bank-counter", "0.1.0").orElseThrow().get("intents").size(), "영상 없는 주제는 실제 Skill 에 안 들어간다");
    }

    @Test
    void needsAdminLogin() throws Exception {
        mvc.perform(get("/api/admin/skills/hospital/composition")).andExpect(status().isUnauthorized());
        for (String u : new String[] {"/api/admin/skills", "/api/admin/skill-drafts/chat", "/api/admin/skills/hospital/versions"})
            mvc.perform(post(u).contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isUnauthorized());
    }
}
