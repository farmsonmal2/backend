package sonmal.agent.verify;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Year;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import sonmal.agent.skill.SkillStore;

/**
 * 되묻기 판단 (명세서 4.5, 2.7, 12.5). DB·네트워크 없이 메모리만 쓴다 (150ms 제한).
 * confirmId 와 timeoutMs 는 부르는 쪽이 붙인다.
 *
 * "이미 확인함" 키: benefit/account 는 "type:gloss", amount/date 는 "type:정규화 값" (예: amount:300000).
 */
public final class Verifier {
    private static final ObjectMapper JSON = new ObjectMapper();
    static final double OTHER_RISK_MIN = 0.10; // 4.5 규칙 3의 2순위 기준, v1.1 예외 1의 다른 고위험 기준
    static final double CANDIDATE_MIN = 0.05;
    static final String RETRY_MESSAGE = "수어를 알아보지 못했어요. 다시 한 번 해 주세요.";
    private static final Pattern NUMBER = Pattern.compile("#(\\d+)");

    private final Map<String, JsonNode> vocab = new HashMap<>();
    private final Map<String, String> riskByGloss = new HashMap<>();
    private final Map<String, Long> amountUnits = new HashMap<>();
    private final Set<String> dateUnits = Set.of("년", "월", "일");
    private final double tauMin, tauLow;
    private final String mode;
    private final JsonNode skill;
    private final int year;

    /** @param skill Skill 버전 content ({@code SkillFolder.read} 결과) */
    public Verifier(JsonNode skill, int sessionYear) {
        skill.get("vocab").forEach(v -> {
            vocab.put(v.get("gloss").asText(), v);
            if (v.has("highRiskType")) riskByGloss.put(v.get("gloss").asText(), v.get("highRiskType").asText());
        });
        skill.at("/risk/types").fields().forEachRemaining(t ->
                t.getValue().path("glosses").forEach(g -> riskByGloss.put(g.asText(), t.getKey())));
        skill.at("/risk/types/amount/units").forEach(u -> amountUnits.put(u.asText(), u.asText().equals("만원") ? 10_000L : 1L));
        tauMin = skill.at("/thresholds/tauMin").asDouble();
        tauLow = skill.at("/thresholds/tauLow").asDouble();
        mode = skill.at("/policy/confirm/mode").asText("standard");
        this.skill = skill;
        year = sessionYear;
    }

    public Verifier(JsonNode skill) { this(skill, Year.now().getValue()); }

    /** 값 단어면 그 키, 고위험 gloss 면 "type:gloss", 일반 단어면 null. */
    public String riskKey(String gloss) {
        String t = riskByGloss.get(gloss);
        if (t != null) return t + ":" + gloss;
        if (!gloss.startsWith("#")) return null;
        // 2.7: 실시간 서버가 "#30 만원", "#1 월 #15 일" 처럼 숫자와 단위를 한 단어로 묶어 보낸다
        String[] parts = gloss.split(" ");
        String unit = parts[parts.length - 1];
        if (parts.length == 2 && amountUnits.containsKey(unit) && parts[0].matches("#\\d+"))
            return "amount:" + Long.parseLong(parts[0].substring(1)) * amountUnits.get(unit);
        if (dateUnits.contains(unit)) {
            Map<String, Integer> d = new HashMap<>();
            for (int i = 0; i + 1 < parts.length; i += 2) {
                Matcher m = NUMBER.matcher(parts[i]);
                if (!m.matches() || !dateUnits.contains(parts[i + 1])) return null;
                d.put(parts[i + 1], Integer.parseInt(m.group(1)));
            }
            if (parts.length % 2 != 0) return null;
            return "date:%04d-%02d-%02d".formatted(d.getOrDefault("년", year), d.getOrDefault("월", 0), d.getOrDefault("일", 0));
        }
        return null;
    }

    public ObjectNode verify(JsonNode words, Set<String> confirmed) {
        if (words.isEmpty() || allBelow(words, tauMin))
            return JSON.createObjectNode().put("decision", "retry").put("rule", 1).put("retryMessage", RETRY_MESSAGE);

        ArrayNode items = JSON.createArrayNode();
        int rule = 4;
        for (JsonNode w : words) {
            ObjectNode item = highRiskItem(w, confirmed);
            if (item != null) rule = 2;
            else if (lowConfidence(w)) {
                item = JSON.createObjectNode().put("reason", "low_confidence");
                rule = Math.min(rule, 3);
            }
            if (item == null) continue;
            int i = w.get("i").asInt();
            ObjectNode full = items.addObject().put("itemId", "w" + i).put("i", i);
            full.setAll(item);
            full.set("candidates", candidates(w));
        }
        if (items.isEmpty()) return JSON.createObjectNode().put("decision", "pass").put("rule", 4);
        ObjectNode r = JSON.createObjectNode().put("decision", "confirm").put("rule", rule);
        r.set("items", items);
        return r;
    }

    private boolean allBelow(JsonNode words, double tau) {
        for (JsonNode w : words) if (top(w, 0).score >= tau) return false;
        return true;
    }

    /** 규칙 2 + v1.1 예외. 되물어야 하면 {reason, highRiskType}. */
    private ObjectNode highRiskItem(JsonNode w, Set<String> confirmed) {
        List<Guess> risky = new ArrayList<>();
        for (int k = 0; k < w.get("top3").size(); k++) {
            Guess g = top(w, k);
            // 후보로 보여 주지 않을 만큼 낮은 점수(0.05 미만)는 묻는 이유도 되지 않는다. 1순위는 점수와 상관없이 본다
            if (riskKey(g.gloss) != null && (k == 0 || g.score >= CANDIDATE_MIN)) risky.add(g);
        }
        if (risky.isEmpty()) return null;
        Guess first = top(w, 0);
        String firstKey = riskKey(first.gloss);
        boolean ask;
        if (mode.equals("strict")) {
            ask = true; // 12.5: strict 는 "이미 확인함"을 쓰지 않는다
        } else if (firstKey != null && confirmed.contains(firstKey)) {
            // 예외 1: 확인한 단어가 1순위여도 다른 고위험 단어가 0.10 이상이면 다시
            ask = risky.stream().anyMatch(g -> g != first && g.score >= OTHER_RISK_MIN && !riskKey(g.gloss).equals(firstKey));
        } else if (firstKey != null) {
            ask = true; // 1순위가 확인 안 한 고위험 단어 (예외 2 포함: 확인한 단어가 2·3순위에만 있음)
        } else {
            ask = risky.stream().anyMatch(g -> !confirmed.contains(riskKey(g.gloss)));
        }
        if (ask && mode.equals("minimal") && first.score >= tauLow) ask = false; // shortcut: minimal 의 뜻은 명세서에 없어 "1순위가 확실하면 생략"으로 둠
        if (!ask) return null;
        String type = riskKey((firstKey != null ? first : risky.get(0)).gloss).split(":")[0];
        return JSON.createObjectNode().put("reason", "high_risk").put("highRiskType", type);
    }

    /** 규칙 3: 일반 단어의 1순위가 tauLow 미만이고 2순위가 0.10 이상. */
    private boolean lowConfidence(JsonNode w) {
        return w.get("top3").size() > 1 && top(w, 0).score < tauLow && top(w, 1).score >= OTHER_RISK_MIN;
    }

    /** top3 중 vocab(또는 값 단어)이고 0.05 이상, 2~3개. 모자라면 1순위의 confusable, 그다음 남은 top3 로 채움. */
    private ArrayNode candidates(JsonNode w) {
        List<ObjectNode> out = new ArrayList<>();
        for (int k = 0; k < w.get("top3").size() && out.size() < 3; k++) {
            Guess g = top(w, k);
            if (g.score >= CANDIDATE_MIN && (vocab.containsKey(g.gloss) || riskKey(g.gloss) != null)) out.add(candidate(g.gloss, g.score));
        }
        JsonNode firstVocab = vocab.get(top(w, 0).gloss);
        if (firstVocab != null)
            for (JsonNode c : firstVocab.get("confusable")) {
                if (out.size() >= 2) break;
                if (out.stream().noneMatch(o -> o.get("gloss").asText().equals(c.asText()))) out.add(candidate(c.asText(), 0));
            }
        // 그래도 하나뿐이면(헷갈리는 단어가 없는 고위험 단어) 다음 순위 인식 결과로 채운다. 고위험 단어를 안 묻고 넘기지 않으면서 규약의 최소 2개를 지킨다
        for (int k = 1; k < w.get("top3").size() && out.size() < 2; k++) {
            Guess g = top(w, k);
            if (vocab.containsKey(g.gloss) && out.stream().noneMatch(o -> o.get("gloss").asText().equals(g.gloss))) out.add(candidate(g.gloss, g.score));
        }
        ArrayNode arr = JSON.createArrayNode();
        for (int n = 0; n < out.size(); n++) {
            ObjectNode o = arr.addObject().put("candId", "c" + (n + 1));
            o.setAll(out.get(n));
        }
        return arr;
    }

    private ObjectNode candidate(String gloss, double score) {
        JsonNode v = vocab.get(gloss);
        ObjectNode c = JSON.createObjectNode().put("gloss", gloss);
        if (v != null) {
            c.put("label", v.get("label").asText())
                    .put("clipUrl", SkillStore.media("clips", skill, v))
                    .put("thumbUrl", SkillStore.media("thumbs", skill, v));
        } else {
            // shortcut: 값 단어(#30 만원)는 숫자 클립이 아직 없어 글자만 보여 준다. 숫자 클립(7.4 kind number)이 생기면 채운다.
            c.put("label", gloss.replace("#", "").replace(" ", "")).put("clipUrl", "").put("thumbUrl", "");
        }
        return c.put("score", Math.round(score * 1000) / 1000.0);
    }

    private static Guess top(JsonNode w, int k) {
        JsonNode g = w.get("top3").get(k);
        return new Guess(g.get("gloss").asText(), g.get("score").asDouble());
    }

    private record Guess(String gloss, double score) {}
}
