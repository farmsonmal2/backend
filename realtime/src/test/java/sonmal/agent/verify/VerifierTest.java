package sonmal.agent.verify;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Path;
import java.util.Set;
import org.junit.jupiter.api.Test;
import sonmal.agent.skill.SkillFolder;

class VerifierTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final ObjectNode SKILL = SkillFolder.read(Path.of("../skills/welfare-center"));
    final Verifier v = new Verifier(SKILL, 2027);

    /** "gloss:score,gloss:score,gloss:score" 단어 하나. */
    static String w(int i, String top3) {
        var sb = new StringBuilder("{\"i\":" + i + ",\"startMs\":0,\"endMs\":900,\"top3\":[");
        String[] gs = top3.split(",");
        for (int k = 0; k < gs.length; k++) {
            String[] p = gs[k].split(":");
            sb.append(k > 0 ? "," : "").append("{\"gloss\":\"").append(p[0]).append("\",\"score\":").append(p[1]).append("}");
        }
        return sb.append("]}").toString();
    }

    static JsonNode words(String... ws) throws Exception {
        return JSON.readTree("[" + String.join(",", ws) + "]");
    }

    @Test
    void specExampleConfirmsBenefit() throws Exception {
        // 명세서 4.5 예시 그대로
        JsonNode r = v.verify(words(w(0, "장애인연금:0.612,장애수당:0.301,연금:0.044"), w(1, "신청:0.931,서류:0.040,받다:0.011"),
                w(2, "오다:0.887,가다:0.070,있다:0.021")), Set.of());
        assertEquals("confirm", r.get("decision").asText());
        assertEquals(2, r.get("rule").asInt());
        assertEquals(1, r.get("items").size());
        JsonNode item = r.get("items").get(0);
        assertEquals("w0", item.get("itemId").asText());
        assertEquals("high_risk", item.get("reason").asText());
        assertEquals("benefit", item.get("highRiskType").asText());
        assertEquals(2, item.get("candidates").size(), "연금은 vocab 에 없고 0.05 미만");
        JsonNode c1 = item.get("candidates").get(0);
        assertEquals("c1", c1.get("candId").asText());
        assertEquals("장애인연금", c1.get("gloss").asText());
        assertEquals("/media/clips/welfare-center/disability-pension.mp4", c1.get("clipUrl").asText());
        assertEquals("/media/thumbs/welfare-center/disability-pension.jpg", c1.get("thumbUrl").asText());
        assertEquals(0.612, c1.get("score").asDouble());
        assertEquals("장애수당", item.get("candidates").get(1).get("gloss").asText());
    }

    @Test
    void passWhenNothingRisky() throws Exception {
        JsonNode r = v.verify(words(w(0, "신청:0.931,서류:0.040,받다:0.011"), w(1, "오다:0.887,가다:0.070,있다:0.021")), Set.of());
        assertEquals("pass", r.get("decision").asText());
        assertEquals(4, r.get("rule").asInt());
        assertFalse(r.has("items"));
    }

    @Test
    void retryWhenAllBelowTauMin() throws Exception {
        JsonNode r = v.verify(words(w(0, "장애인연금:0.30,장애수당:0.20,신청:0.10"), w(1, "오다:0.34,신청:0.2,가다:0.1")), Set.of());
        assertEquals("retry", r.get("decision").asText());
        assertEquals(1, r.get("rule").asInt());
        assertEquals(Verifier.RETRY_MESSAGE, r.get("retryMessage").asText());
    }

    @Test
    void confirmedBenefitIsNotAskedAgain() throws Exception {
        JsonNode r = v.verify(words(w(0, "장애인연금:0.90,장애수당:0.05,신청:0.01")), Set.of("benefit:장애인연금"));
        assertEquals("pass", r.get("decision").asText());
    }

    @Test
    void exception1_otherBenefitAbove010() throws Exception {
        JsonNode r = v.verify(words(w(0, "장애인연금:0.60,장애수당:0.30,신청:0.01")), Set.of("benefit:장애인연금"));
        assertEquals("confirm", r.get("decision").asText());
        assertEquals(2, r.get("rule").asInt());
    }

    @Test
    void exception2_unconfirmedTop1WhileConfirmedIsSecond() throws Exception {
        JsonNode r = v.verify(words(w(0, "장애수당:0.60,장애인연금:0.30,신청:0.01")), Set.of("benefit:장애인연금"));
        assertEquals("confirm", r.get("decision").asText());
        assertEquals("benefit", r.at("/items/0/highRiskType").asText());
    }

    @Test
    void exception3_amountWithDifferentValue() throws Exception {
        Set<String> confirmed = Set.of("amount:300000");
        assertEquals("pass", v.verify(words(w(0, "#30 만원:0.95,신청:0.01,오다:0.01")), confirmed).get("decision").asText());
        JsonNode r = v.verify(words(w(0, "#40 만원:0.95,신청:0.01,오다:0.01")), confirmed);
        assertEquals("confirm", r.get("decision").asText());
        assertEquals("amount", r.at("/items/0/highRiskType").asText());
        assertEquals("40만원", r.at("/items/0/candidates/0/label").asText());
    }

    @Test
    void valueCandidatePlaysNumberAndUnitClips() throws Exception {
        JsonNode c = v.verify(words(w(0, "#30 만원:0.80,#20 만원:0.15,신청:0.01")), Set.of()).at("/items/0/candidates/0");
        assertEquals("30만원", c.get("label").asText());
        assertEquals("/media/clips/welfare-center/num-30.mp4", c.get("clipUrl").asText());
        assertEquals("/media/thumbs/welfare-center/num-30.jpg", c.get("thumbUrl").asText());
        assertEquals(2, c.get("clips").size());
        assertEquals("number", c.at("/clips/0/kind").asText());
        assertEquals("만원", c.at("/clips/1/gloss").asText());
        assertEquals("word", c.at("/clips/1/kind").asText());

        JsonNode date = v.verify(words(w(0, "#1 월 #10 일:0.80,#1 월 #20 일:0.15,신청:0.01")), Set.of()).at("/items/0/candidates/0");
        assertEquals(4, date.get("clips").size());
        assertEquals("date", v.verify(words(w(0, "#1 월 #10 일:0.80,신청:0.01,오다:0.01")), Set.of()).at("/items/0/highRiskType").asText());
    }

    @Test
    void valueCandidateWithoutClipShowsTextOnly() throws Exception {
        // #15 는 vocab 에 없다 (명세서 2.7: 넣은 숫자만 인식)
        JsonNode c = v.verify(words(w(0, "#15 만원:0.80,신청:0.01,오다:0.01")), Set.of()).at("/items/0/candidates/0");
        assertEquals("", c.get("clipUrl").asText());
        assertFalse(c.has("clips"));
    }

    @Test
    void normalizesValueWords() {
        assertEquals("amount:300000", v.riskKey("#30 만원"));
        assertEquals("amount:5000", v.riskKey("#5000 원"));
        assertEquals("date:2027-01-15", v.riskKey("#1 월 #15 일"));
        assertEquals("date:2026-03-02", v.riskKey("#2026 년 #3 월 #2 일"));
        assertEquals("benefit:장애수당", v.riskKey("장애수당"));
        assertEquals(null, v.riskKey("신청"));
        assertEquals(null, v.riskKey("#30"));
    }

    @Test
    void rule3LowConfidenceOrdinaryWord() throws Exception {
        JsonNode r = v.verify(words(w(0, "신청:0.60,오다:0.20,신분증:0.01")), Set.of());
        assertEquals("confirm", r.get("decision").asText());
        assertEquals(3, r.get("rule").asInt());
        assertEquals("low_confidence", r.at("/items/0/reason").asText());
        assertFalse(r.at("/items/0").has("highRiskType"));
        assertEquals(2, r.at("/items/0/candidates").size());
    }

    @Test
    void rule3NotWhenSecondBelow010() throws Exception {
        assertEquals("pass", v.verify(words(w(0, "신청:0.60,오다:0.09,신분증:0.01")), Set.of()).get("decision").asText());
    }

    @Test
    void bothRulesGoInOneItemsList() throws Exception {
        JsonNode r = v.verify(words(w(0, "장애인연금:0.612,장애수당:0.301,신청:0.01"), w(1, "신청:0.60,오다:0.20,신분증:0.01")), Set.of());
        assertEquals(2, r.get("rule").asInt());
        assertEquals(2, r.get("items").size());
        assertEquals("w1", r.at("/items/1/itemId").asText());
        assertEquals("low_confidence", r.at("/items/1/reason").asText());
    }

    @Test
    void candidatesFilledFromConfusable() throws Exception {
        JsonNode r = v.verify(words(w(0, "장애인연금:0.90,연금:0.06,신청:0.01")), Set.of());
        JsonNode cands = r.at("/items/0/candidates");
        assertEquals(2, cands.size());
        assertEquals("장애수당", cands.get(1).get("gloss").asText());
        assertEquals(0.0, cands.get(1).get("score").asDouble());
    }

    @Test
    void strictAsksEvenWhenConfirmed() throws Exception {
        ObjectNode strict = SKILL.deepCopy();
        ((ObjectNode) strict.at("/policy/confirm")).put("mode", "strict");
        JsonNode r = new Verifier(strict, 2027).verify(words(w(0, "장애인연금:0.95,장애수당:0.02,신청:0.01")), Set.of("benefit:장애인연금"));
        assertEquals("confirm", r.get("decision").asText());
    }
}
