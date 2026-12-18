package sonmal.agent.feedback;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.HashSet;
import java.util.Set;
import sonmal.agent.verify.Verifier;

/**
 * 제안된 변경(LLM 답)을 검사해 Skill 에 적용하고, 문제를 재현하는 Eval 문항을 만든다 (명세서 12.6). DB·LLM 을 모른다.
 * LLM 답은 믿지 않는다: 허용한 op 만, 그 op 에 필요한 칸만 새로 만들어 옮긴다.
 */
public final class SkillPatcher {
    private static final ObjectMapper JSON = new ObjectMapper();

    public final ObjectNode content; // 적용한 결과
    public final ArrayNode changes = JSON.createArrayNode(), evalCases = JSON.createArrayNode(), needs = JSON.createArrayNode();
    private final String casePrefix;

    public SkillPatcher(JsonNode base, String casePrefix) {
        this.content = base.deepCopy();
        this.casePrefix = casePrefix;
    }

    public void apply(JsonNode change) {
        String op = change.path("op").asText();
        switch (op) {
            case "vocab.confusable.add" -> confusable(change.path("gloss").asText(), change.path("value").asText());
            case "risk.add" -> risk(change.path("type").asText(), change.path("gloss").asText());
            case "intent.add" -> intent(change.path("intent"));
            case "vocab.add" -> needClip(change.path("gloss").asText());
            // 도구 권한, 고위험 규칙 빼기, 정책, 기준값 등은 자동 패치가 절대 만들지 않는다
            default -> need("out_of_scope", op, "PATCH_SCOPE_DENIED: 자동으로 바꿀 수 없는 항목이라 관리자가 직접 고쳐야 해요");
        }
    }

    private void confusable(String a, String b) {
        JsonNode va = vocab(a), vb = vocab(b);
        if (va == null) needClip(a);
        if (vb == null) needClip(b);
        if (va == null || vb == null || a.equals(b)) return;
        boolean added = addTo((ArrayNode) va.get("confusable"), b);
        added |= addTo((ArrayNode) vb.get("confusable"), a); // 헷갈림은 서로 같다
        if (!added && hasCase(a, b)) return;
        changes.addObject().put("op", "vocab.confusable.add").put("gloss", a).put("value", b);
        ObjectNode expect = wordCase(a, 0.55, b, 0.40).put("decision", "confirm");
        if (new Verifier(content).riskKey(a) != null) expect.putArray("highRisk").add(a);
    }

    private void risk(String type, String gloss) {
        if (!Set.of("benefit", "account").contains(type)) { // 금액·날짜는 숫자+단위 규칙이라 단어로 더하지 않는다
            need("out_of_scope", "risk.add", "고위험 종류는 benefit, account 만 더할 수 있어요");
            return;
        }
        if (vocab(gloss) == null) {
            needClip(gloss);
            return;
        }
        if (new Verifier(content).riskKey(gloss) != null) return; // 이미 고위험
        content.withObject("/risk/types/" + type).withArray("glosses").add(gloss);
        changes.addObject().put("op", "risk.add").put("type", type).put("gloss", gloss);
        highRiskCase(gloss);
    }

    /** 확실하게 인식돼도 되묻는지 보는 문항 */
    public void highRiskCase(String gloss) {
        wordCase(gloss, 0.95, null, 0).put("decision", "confirm").putArray("highRisk").add(gloss);
    }

    private void intent(JsonNode in) {
        String code = in.path("code").asText(), label = in.path("label").asText();
        if (!code.matches("[a-z][a-z0-9_]{2,40}") || label.isBlank() || label.length() > 40) {
            need("out_of_scope", "intent.add", "상담 의도의 code 나 label 형식이 틀려요");
            return;
        }
        for (JsonNode it : content.path("intents")) if (it.path("code").asText().equals(code)) return;
        ObjectNode intent = JSON.createObjectNode().put("code", code).put("label", label);
        ArrayNode triggers = intent.putArray("triggerGlosses");
        for (JsonNode g : in.path("triggerGlosses")) {
            if (vocab(g.asText()) == null) needClip(g.asText());
            else if (usedAsTrigger(g.asText())) need("admin", g.asText(), "이미 다른 상담 의도를 부르는 단어라 사람이 정해야 해요");
            else addTo(triggers, g.asText());
        }
        if (triggers.isEmpty()) return;
        if (!in.path("welfareQuery").asText().isBlank()) intent.put("welfareQuery", in.get("welfareQuery").asText());
        String ref = in.path("docsRef").asText();
        if (content.path("docs").has(ref)) intent.put("docsRef", ref);
        else need("document", label, "구비서류를 안내할 참고 문서가 필요해요");
        content.withArray("intents").add(intent);
        changes.addObject().put("op", "intent.add").set("intent", intent);
        ObjectNode c = newCase();
        c.putObject("input").set("glosses", triggers.deepCopy());
        ObjectNode expect = c.putObject("expect").put("intent", code);
        expect.set("keyWords", triggers.deepCopy());
        content.withArray("evalCases").add(c);
    }

    private boolean usedAsTrigger(String gloss) {
        for (JsonNode it : content.path("intents")) for (JsonNode g : it.path("triggerGlosses")) if (g.asText().equals(gloss)) return true;
        return false;
    }

    /** 이미 같은 두 단어를 같이 시험하는 문항이 있는지 */
    private boolean hasCase(String a, String b) {
        for (JsonNode c : content.path("evalCases"))
            for (JsonNode w : c.at("/input/words")) {
                var glosses = w.path("top3").findValuesAsText("gloss");
                if (glosses.contains(a) && glosses.contains(b)) return true;
            }
        return false;
    }

    /** 단어 하나짜리 되묻기 문항. expect 를 돌려준다. */
    private ObjectNode wordCase(String first, double score, String second, double score2) {
        ObjectNode c = newCase();
        ObjectNode w = c.putObject("input").putArray("words").addObject().put("i", 0);
        ArrayNode top = w.putArray("top3");
        top.addObject().put("gloss", first).put("score", score);
        if (second != null) top.addObject().put("gloss", second).put("score", score2);
        w.put("startMs", 0).put("endMs", 900);
        content.withArray("evalCases").add(c);
        return c.putObject("expect");
    }

    private ObjectNode newCase() {
        return evalCases.addObject().put("id", casePrefix + "-" + evalCases.size());
    }

    private void needClip(String gloss) {
        if (gloss.isBlank()) need("admin", "", "어떤 단어인지 알아내지 못했어요. 제안 원문을 확인해 주세요"); // 조용히 버리지 않는다
        else need("clip_and_recording", gloss, "vocab에 없는 수어 단어라 클립과 학습 녹화가 필요");
    }

    void need(String type, String gloss, String reason) {
        ObjectNode n = JSON.createObjectNode().put("type", type).put("gloss", gloss).put("reason", reason);
        Set<JsonNode> seen = new HashSet<>();
        needs.forEach(seen::add);
        if (seen.add(n)) needs.add(n);
    }

    private JsonNode vocab(String gloss) {
        for (JsonNode v : content.path("vocab")) if (v.get("gloss").asText().equals(gloss)) return v;
        return null;
    }

    private static boolean addTo(ArrayNode arr, String v) {
        for (JsonNode x : arr) if (x.asText().equals(v)) return false;
        arr.add(v);
        return true;
    }
}
