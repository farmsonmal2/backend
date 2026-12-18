package sonmal.agent.builder;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import sonmal.agent.AgentException;
import sonmal.agent.Masking;
import sonmal.agent.feedback.SkillPatcher;
import sonmal.agent.llm.Llm;
import sonmal.agent.skill.SkillStore;

/**
 * 관리 웹의 Skill 조립과 대화로 Skill 만들기 (기능과 화면구성 7, 8). 명세서에 API 가 없어 새로 정했다.
 * 둘 다 배포 전(draft) 버전만 만든다. 창구에 쓰려면 Eval 을 통과하고 배포해야 한다.
 * 되묻기(confirm)는 끌 수 없고, 도구 권한은 여기서 바꿀 수 없다.
 */
@Service
public class SkillBuilder {
    private static final Logger log = LoggerFactory.getLogger(SkillBuilder.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    static final List<String> FEATURES = List.of("confirm", "doc-guide", "journal", "summary-card");
    /** 교체 슬롯마다 고를 수 있는 구현 (12.3). */
    static final Map<String, List<String>> PROVIDERS = new LinkedHashMap<>();
    static {
        PROVIDERS.put("recognizer", List.of("onnx-word-v3", "replay"));
        PROVIDERS.put("generator", List.of("vllm-sonmal-ko", "gloss-join"));
        PROVIDERS.put("stt", List.of("whisper"));
        PROVIDERS.put("renderer", List.of("clip-concat"));
        PROVIDERS.put("tts", List.of("browser"));
    }
    private static final Set<String> MODES = Set.of("standard", "strict", "minimal");

    private static final String RULES = """
            너는 공공·민간 창구용 수어 통역 Skill 의 초안을 만드는 도우미다. 관리자와 한국어로 대화한다.
            사용자 메시지(JSON)의 messages 는 지금까지의 대화, draft 는 지금 초안, vocabulary 는 영상이 있는 수어 단어다.
            - draft 를 대화에 맞게 고친 전체를 draft 로 돌려준다. 말하지 않은 칸은 그대로 둔다.
            - skillId 는 영문 소문자와 - 만 쓴다. 예: bank-counter
            - draft.wanted 는 관리자가 원했지만 수어 영상이 없어 아직 못 넣은 단어와 주제다. 필요 없다고 하지 않았으면 glosses 와 intents 에 계속 넣는다.
            - glosses 는 창구에서 쓸 수어 단어다. vocabulary 에 있으면 그 글자 그대로 쓴다. 없는 단어도 꼭 필요하면 넣는다.
            - intents 는 상담 주제다. code 는 영문 소문자와 _, label 은 한국어, triggerGlosses 는 그 주제를 알리는 수어 단어다.
            - highRisk 는 틀리면 큰일 나서 매번 확인할 단어다. type 은 benefit(상품·급여·서비스 이름) 또는 account(계좌).
            - 모르는 것은 지어내지 말고 reply 에서 한 번에 하나만 되묻고, 고를 만한 답을 options 에 2~4개 넣는다. 물을 것이 없으면 options 는 빈 배열이다.
            - 도구 권한은 바꿀 수 없고 되묻기는 끌 수 없다. 요청하면 reply 에서 그렇게 답한다.
            """;
    private static final String DRAFT_SCHEMA = """
            {"type":"object","required":["skillId","name","description","glosses","intents","highRisk","features","confirmMode"],"additionalProperties":false,"properties":{
             "skillId":{"type":"string"},"name":{"type":"string"},"description":{"type":"string"},
             "glosses":{"type":"array","items":{"type":"string"}},
             "intents":{"type":"array","items":{"type":"object","required":["code","label","triggerGlosses"],"additionalProperties":false,"properties":{
              "code":{"type":"string"},"label":{"type":"string"},"triggerGlosses":{"type":"array","items":{"type":"string"}}}}},
             "highRisk":{"type":"array","items":{"type":"object","required":["type","gloss"],"additionalProperties":false,"properties":{"type":{"type":"string","enum":["benefit","account"]},"gloss":{"type":"string"}}}},
             "features":{"type":"array","items":{"type":"string","enum":["confirm","doc-guide","journal","summary-card"]}},
             "confirmMode":{"type":"string","enum":["standard","strict","minimal"]}}}""";
    private static final String SCHEMA = "{\"type\":\"object\",\"required\":[\"reply\",\"options\",\"draft\"],\"additionalProperties\":false,\"properties\":{"
            + "\"reply\":{\"type\":\"string\"},\"options\":{\"type\":\"array\",\"items\":{\"type\":\"string\"}},\"draft\":" + DRAFT_SCHEMA + "}}";

    private final JdbcClient db;
    private final SkillStore skills;
    private final Llm llm;

    SkillBuilder(JdbcClient db, SkillStore skills, Llm llm) {
        this.db = db;
        this.skills = skills;
        this.llm = llm;
    }

    /** 조립 화면에 그릴 지금 구성과 고를 수 있는 값. */
    public ObjectNode composition(String skillId) {
        ObjectNode c = latest(skillId);
        ObjectNode out = JSON.createObjectNode().put("skillId", skillId).put("name", c.get("name").asText()).put("version", c.get("version").asText());
        ObjectNode packs = out.putObject("packs");
        ArrayNode vocab = packs.putArray("vocab"), docs = packs.putArray("docs");
        c.path("vocab").forEach(v -> vocab.add(v.get("gloss").asText()));
        c.path("docs").fieldNames().forEachRemaining(docs::add);
        packs.set("risk", c.at("/risk/types"));
        for (String k : List.of("intents", "providers", "features", "policy")) out.set(k, c.path(k));
        ObjectNode options = out.putObject("options");
        options.set("providers", JSON.valueToTree(PROVIDERS));
        options.set("features", JSON.valueToTree(FEATURES));
        options.set("confirmModes", JSON.valueToTree(List.of("standard", "strict", "minimal")));
        return out;
    }

    /** 바꿀 것만 받아 새 버전(draft)을 만든다: {features?, providers?, policy?: {confirm?: {mode, timeoutMs, maxQueue}, handoff?: {afterFailedConfirms}}}. */
    public ObjectNode compose(String skillId, JsonNode req) {
        ObjectNode c = latest(skillId).deepCopy(), before = c.deepCopy();
        String base = c.get("version").asText();
        for (String k : (Iterable<String>) req::fieldNames) {
            switch (k) {
                case "features" -> c.set("features", features(req.get(k)));
                case "providers" -> req.get(k).fields().forEachRemaining(e -> {
                    if (!PROVIDERS.getOrDefault(e.getKey(), List.of()).contains(e.getValue().asText())) throw bad("고를 수 없는 엔진이에요: " + e.getKey() + " = " + e.getValue().asText());
                    c.withObject("/providers").set(e.getKey(), e.getValue());
                });
                case "policy" -> policy(c.withObject("/policy"), req.get(k));
                default -> throw bad("여기서 바꿀 수 없는 항목이에요: " + k);
            }
        }
        if (c.equals(before)) throw bad("바뀐 것이 없어요.");
        String version = skills.nextVersion(skillId, base);
        skills.addVersion(skillId, version, base, c, "admin");
        return JSON.createObjectNode().put("skillId", skillId).put("version", version).put("baseVersion", base).put("deployState", "draft");
    }

    private static ArrayNode features(JsonNode req) {
        Set<String> on = new LinkedHashSet<>();
        for (JsonNode f : req) {
            if (!FEATURES.contains(f.asText())) throw bad("없는 기능이에요: " + f.asText());
            on.add(f.asText());
        }
        if (!req.isArray() || !on.contains("confirm")) throw bad("되묻기(confirm)는 끌 수 없어요.");
        return JSON.valueToTree(on);
    }

    private static void policy(ObjectNode policy, JsonNode req) {
        req.fields().forEachRemaining(g -> g.getValue().fields().forEachRemaining(e -> {
            String key = g.getKey() + "." + e.getKey();
            JsonNode v = e.getValue();
            boolean ok = switch (key) {
                case "confirm.mode" -> MODES.contains(v.asText());
                case "confirm.timeoutMs" -> v.isInt() && v.asInt() >= 5_000 && v.asInt() <= 60_000;
                case "confirm.maxQueue" -> v.isInt() && v.asInt() >= 1 && v.asInt() <= 10;
                case "handoff.afterFailedConfirms" -> v.isInt() && v.asInt() >= 1 && v.asInt() <= 5;
                default -> false;
            };
            if (!ok) throw bad("바꿀 수 없는 판단 기준이에요: " + key + " = " + v.asText());
            policy.withObject("/" + g.getKey()).set(e.getKey(), v);
        }));
    }

    /**
     * 대화 한 번. 서버는 대화를 저장하지 않는다: 화면이 messages 전체와 지난 draft 를 매번 보낸다.
     * {messages: [{role: user|assistant, text}], draft?} → {reply, options, draft, needs}
     */
    public ObjectNode chat(JsonNode req) {
        JsonNode messages = req.path("messages");
        if (!messages.isArray() || messages.isEmpty() || messages.size() > 40) throw bad("messages 는 1~40개예요.");
        ObjectNode user = JSON.createObjectNode().put("task", "draft_skill");
        ArrayNode said = user.putArray("messages");
        for (JsonNode m : messages) {
            String role = m.path("role").asText(), text = m.path("text").asText();
            if (!Set.of("user", "assistant").contains(role) || text.isBlank() || text.length() > 1000) throw bad("message 는 role(user, assistant)과 1~1000자 text 가 필요해요.");
            said.addObject().put("role", role).put("text", Masking.mask(text));
        }
        user.set("draft", req.path("draft").isObject() ? req.get("draft") : JSON.createObjectNode());
        user.set("vocabulary", JSON.valueToTree(catalog().keySet()));
        JsonNode answer;
        try {
            answer = llm.json(RULES, user, SCHEMA, 2000);
        } catch (IOException e) {
            log.warn("Skill 초안 LLM 실패: {}", e.toString());
            throw new AgentException("UPSTREAM_TIMEOUT", "AI 가 답하지 않아요. 잠시 후 다시 시도해 주세요.", true);
        }
        Built b = build(answer.path("draft"));
        ObjectNode out = JSON.createObjectNode().put("reply", answer.path("reply").asText());
        out.set("options", answer.path("options"));
        out.set("draft", b.draft);
        out.set("needs", b.needs);
        out.set("evalCases", b.content.get("evalCases"));
        return out;
    }

    /** 초안을 저장한다 (0.1.0 draft). 초안은 화면을 거쳐 오므로 처음부터 다시 검사한다. {skillId, version, deployState, needs}. */
    @Transactional
    public ObjectNode create(JsonNode draft) {
        Built b = build(draft);
        String id = b.draft.get("skillId").asText();
        if (!id.matches("[a-z][a-z0-9-]{2,30}")) throw bad("skillId 는 영문 소문자, 숫자, - 로 3~31자예요.");
        if (b.draft.get("name").asText().isBlank()) throw bad("Skill 이름이 필요해요.");
        if (b.content.get("intents").isEmpty()) throw bad("영상이 있는 수어 단어로 시작하는 상담 의도가 하나는 필요해요.");
        try {
            skills.create(id, b.content);
        } catch (DuplicateKeyException e) {
            throw bad("이미 있는 Skill 이에요: " + id);
        }
        ObjectNode out = JSON.createObjectNode().put("skillId", id).put("version", "0.1.0").put("deployState", "draft");
        out.set("needs", b.needs);
        return out;
    }

    private record Built(ObjectNode draft, ObjectNode content, ArrayNode needs) {}

    /** 초안(믿지 않는 값)을 검사해 실제 Skill content 로 만든다. 영상이 없는 단어는 빠지고 needs 에 남는다. */
    private Built build(JsonNode d) {
        Map<String, JsonNode> catalog = catalog();
        ObjectNode c = JSON.createObjectNode().put("skillId", d.path("skillId").asText()).put("name", cut(d.path("name"), 40)).put("version", "0.1.0")
                .put("description", cut(d.path("description"), 200)).put("confirmTimeoutMs", 15000);
        try {
            c.setAll((ObjectNode) JSON.readTree("""
                    {"thresholds":{"tauMin":0.35,"tauLow":0.70},"intents":[],"vocab":[],"docs":{},"evalCases":[],
                     "risk":{"types":{"amount":{"from":"number_unit","units":["원","만원"]},"date":{"from":"number_unit","units":["년","월","일"]}}},
                     "tools":{"allow":[{"tool":"docs.search","maxCallsPerSession":10}]},
                     "policy":{"confirm":{"mode":"standard","timeoutMs":15000,"maxQueue":3},"fallback":{"generator":["vllm-sonmal-ko","gloss-join"],"recognizer":["onnx-word-v3","replay"]},"handoff":{"afterFailedConfirms":2}}}"""));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        c.put("instructions", "너는 " + c.get("name").asText() + " 창구의 상담 보조 에이전트다.\n- 서류 이름은 docs.search 결과에 있는 글자만 쓴다.\n- 상담일지는 2~3문장으로, 대화에 없는 내용을 넣지 않는다.");
        ObjectNode providers = c.putObject("providers");
        PROVIDERS.forEach((slot, ids) -> providers.put(slot, ids.get(0)));
        String mode = d.path("confirmMode").asText();
        if (MODES.contains(mode)) ((ObjectNode) c.at("/policy/confirm")).put("mode", mode);
        Set<String> features = new LinkedHashSet<>(List.of("confirm"));
        d.path("features").forEach(f -> { if (FEATURES.contains(f.asText())) features.add(f.asText()); });
        c.set("features", JSON.valueToTree(features));

        Set<String> glosses = new LinkedHashSet<>();
        List<JsonNode> wishes = new ArrayList<>(); // 원하는 주제 전부 (지난번에 못 넣은 것 포함)
        for (JsonNode from : List.of(d, d.path("wanted"))) {
            from.path("glosses").forEach(g -> glosses.add(g.asText()));
            from.path("intents").forEach(wishes::add);
        }
        wishes.forEach(i -> i.path("triggerGlosses").forEach(g -> glosses.add(g.asText())));
        d.path("highRisk").forEach(h -> glosses.add(h.path("gloss").asText()));
        for (String g : glosses) if (catalog.containsKey(g)) c.withArray("vocab").add(catalog.get(g).deepCopy());

        // 의도·고위험 단어 검사와 시험 문항은 패치와 같은 규칙을 쓴다
        var p = new SkillPatcher(c, "auto-" + c.get("skillId").asText());
        for (String g : glosses) if (!catalog.containsKey(g)) p.apply(JSON.createObjectNode().put("op", "vocab.add").put("gloss", g));
        for (JsonNode v : c.get("vocab")) if (v.has("highRiskType")) p.highRiskCase(v.get("gloss").asText());
        for (JsonNode h : d.path("highRisk")) p.apply(JSON.createObjectNode().put("op", "risk.add").put("type", h.path("type").asText()).put("gloss", h.path("gloss").asText()));
        for (JsonNode i : wishes) {
            ObjectNode op = JSON.createObjectNode().put("op", "intent.add");
            op.putObject("intent").put("code", i.path("code").asText()).put("label", i.path("label").asText()).set("triggerGlosses", i.path("triggerGlosses"));
            p.apply(op);
        }

        // 화면에는 실제로 들어간 것만 돌려준다
        ObjectNode draft = JSON.createObjectNode();
        for (String k : List.of("skillId", "name", "description")) draft.set(k, p.content.get(k));
        ArrayNode used = draft.putArray("glosses");
        p.content.get("vocab").forEach(v -> used.add(v.get("gloss").asText()));
        ArrayNode intents = draft.putArray("intents");
        for (JsonNode i : p.content.get("intents")) {
            ObjectNode o = intents.addObject().put("code", i.get("code").asText()).put("label", i.get("label").asText());
            o.set("triggerGlosses", i.get("triggerGlosses"));
        }
        ArrayNode risk = draft.putArray("highRisk");
        for (String type : List.of("benefit", "account"))
            p.content.at("/risk/types/" + type + "/glosses").forEach(g -> risk.addObject().put("type", type).put("gloss", g.asText()));
        for (JsonNode v : p.content.get("vocab")) // 빌려 온 단어가 원래 고위험이면 그대로 고위험
            if (v.has("highRiskType")) risk.addObject().put("type", v.get("highRiskType").asText()).put("gloss", v.get("gloss").asText());
        // 영상이 없어 못 넣은 것. 화면이 초안을 그대로 돌려보내므로 다음 대화와 저장 때도 잊지 않는다
        ObjectNode wanted = draft.putObject("wanted");
        ArrayNode noClip = wanted.putArray("glosses"), noIntent = wanted.putArray("intents");
        for (String g : glosses) if (!catalog.containsKey(g) && !g.isBlank()) noClip.add(g);
        Set<String> done = new LinkedHashSet<>(p.content.get("intents").findValuesAsText("code"));
        for (JsonNode i : wishes)
            if (done.add(i.path("code").asText()))
                noIntent.addObject().put("code", i.path("code").asText()).put("label", i.path("label").asText())
                        .set("triggerGlosses", JSON.valueToTree(i.path("triggerGlosses").isArray() ? i.get("triggerGlosses") : List.of()));
        draft.set("features", p.content.get("features"));
        draft.put("confirmMode", p.content.at("/policy/confirm/mode").asText());
        return new Built(draft, p.content, p.needs);
    }

    /** 배포된 Skill 들의 단어를 모은 것. 영상 주소가 원래 Skill 폴더를 가리키게 mediaSkill 을 붙인다. */
    private Map<String, JsonNode> catalog() {
        Map<String, JsonNode> out = new LinkedHashMap<>();
        for (String id : db.sql("SELECT skill_id FROM skill WHERE deployed_version IS NOT NULL ORDER BY skill_id").query(String.class).list())
            for (JsonNode v : skills.deployed(id).orElseThrow().path("vocab")) {
                ObjectNode w = v.deepCopy();
                if (!w.has("mediaSkill")) w.put("mediaSkill", id);
                w.putArray("confusable"); // 새 Skill 에 없는 단어를 가리킬 수 있다
                out.putIfAbsent(w.get("gloss").asText(), w);
            }
        return out;
    }

    private ObjectNode latest(String skillId) {
        return skills.latestVersion(skillId).flatMap(v -> skills.content(skillId, v)).orElseThrow(() -> bad("없는 Skill 이에요: " + skillId));
    }

    private static String cut(JsonNode v, int max) {
        String s = v.asText().strip();
        return s.length() > max ? s.substring(0, max) : s;
    }

    private static AgentException bad(String message) {
        return new AgentException("BAD_REQUEST", message, false);
    }
}
