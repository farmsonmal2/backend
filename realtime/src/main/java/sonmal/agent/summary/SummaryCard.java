package sonmal.agent.summary;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import sonmal.agent.docs.DocIndex;
import sonmal.agent.skill.SkillStore;

/**
 * summary-card 모듈 (명세서 12.4): 상담 끝에 태블릿에 보여 줄 오늘의 요약.
 * 농인이 보는 화면이라 LLM 을 쓰지 않고 상담 중 실제로 보낸 서류 카드와 Skill 문서의 글자만 쓴다.
 */
public final class SummaryCard {
    private static final ObjectMapper JSON = new ObjectMapper();

    private SummaryCard() {}

    /** @param guides 보낸 doc.cards payload 들. @return {text, clips, topics, docs, next}. 안내한 것이 없으면 비어 있음. */
    public static Optional<ObjectNode> build(JsonNode skill, List<? extends JsonNode> guides) {
        if (guides.isEmpty()) return Optional.empty();
        Set<String> topics = new LinkedHashSet<>(), docs = new LinkedHashSet<>(), next = new LinkedHashSet<>(), glosses = new LinkedHashSet<>();
        for (JsonNode g : guides) {
            topics.add(g.at("/intent/label").asText());
            JsonNode intent = intent(skill, g.at("/intent/code").asText());
            for (String k : List.of("triggerGlosses", "askGlosses")) if (intent.path(k).has(0)) glosses.add(intent.path(k).get(0).asText());
            for (JsonNode c : g.path("cards")) {
                String name = c.path("name").asText(), shown = c.has("note") ? name + " (" + c.get("note").asText() + ")" : name;
                // 문서의 "구비서류" 가 아닌 카드(예: 진료과)는 서류가 아니라 다음에 할 일이다
                if (c.path("source").asText().equals("welfare_api") || c.path("sourceRef").asText().endsWith("#구비서류")) docs.add(shown);
                else next.add(shown);
            }
            for (String[] s : DocIndex.split(skill.path("docs").path(intent.path("docsRef").asText()).asText()))
                if (s[0].endsWith("방법")) next.add(s[1]); // "신청 방법", "접수 방법"
        }
        ObjectNode out = JSON.createObjectNode();
        StringBuilder text = new StringBuilder("오늘 상담: ").append(String.join(", ", topics)).append(".");
        if (!docs.isEmpty()) text.append(" 필요한 서류: ").append(String.join(", ", docs)).append(".");
        if (!next.isEmpty()) text.append(" 다음에 할 일: ").append(String.join(" ", next));
        out.put("text", text.toString());
        for (String d : docs) for (String w : d.split("[ ()]+")) glosses.add(w);
        if (!docs.isEmpty()) glosses.add("가져오다");
        ArrayNode clips = out.putArray("clips");
        for (String g : glosses) // 클립이 있는 단어만
            for (JsonNode v : skill.path("vocab"))
                if (v.get("gloss").asText().equals(g))
                    clips.addObject().put("gloss", g).put("kind", "word").put("label", v.get("label").asText())
                            .put("clipUrl", SkillStore.media("clips", skill, v)).put("durationMs", v.get("durationMs").asInt());
        out.set("topics", JSON.valueToTree(topics));
        out.set("docs", JSON.valueToTree(docs));
        out.set("next", JSON.valueToTree(new ArrayList<>(next)));
        return Optional.of(out);
    }

    private static JsonNode intent(JsonNode skill, String code) {
        for (JsonNode i : skill.path("intents")) if (i.path("code").asText().equals(code)) return i;
        return JSON.createObjectNode();
    }
}
