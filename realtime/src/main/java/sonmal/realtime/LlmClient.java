package sonmal.realtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import sonmal.agent.llm.Llm;

/** 농인 문장 만들기 (명세서 7.2)와 공무원 말 → 쉬운 한국어·gloss (7.4). 문장·발화마다 LLM 한 번. 실패·검사 탈락이면 대체 동작. */
@Component
class LlmClient {
    private static final Logger log = LoggerFactory.getLogger(LlmClient.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    // 명세서 7.4 는 2,000ms (로컬 vLLM 기준). 외부 Claude API 는 왕복만 0.5초라 4초로 늘렸다
    private static final Duration LIMIT = Duration.ofMillis(4000);
    private static final Pattern NUMBER = Pattern.compile("\\d+");
    static final String SYSTEM = """
            수어 단어(glosses)를 공무원에게 전달할 한국어 문장으로 바꾼다. 답은 {"text": "..."} JSON 하나.
            1. 존댓말 한 문장으로 쓴다.
            2. glosses에 없는 금액·날짜·이름·기관명을 넣지 않는다.
            3. keepAsIs의 단어(급여명·기관명·고위험 단어)는 글자를 바꾸지 않고 그대로 쓴다.
            4. previous는 말투를 맞추는 데만 쓰고 내용을 가져오지 않는다.
            5. glosses에 없는 행동·요청(신청, 문의 등)이나 내용을 덧붙이지 않는다. 조사·어미만 채운다.""";

    /** fallback 이면 text 는 glosses 를 빈칸으로 이은 대체 자막. */
    record Draft(String text, boolean fallback) {}

    private static final String SCHEMA = "{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\"}},\"required\":[\"text\"],\"additionalProperties\":false}";
    private final Llm llm; // 상담일지와 같은 LLM·설정. 설정이 비어 있으면 늘 대체 자막

    LlmClient(Llm llm) { this.llm = llm; }

    Draft glossToKorean(List<String> glosses, List<String> keepAsIs, String previous) {
        var user = JSON.createObjectNode().put("task", "gloss_to_korean");
        glosses.forEach(user.putArray("glosses")::add);
        keepAsIs.forEach(user.putArray("keepAsIs")::add);
        if (previous != null) user.put("previous", previous);
        if (!llm.configured()) return fallback(glosses);
        String text;
        try {
            text = llm.json(SYSTEM, user, SCHEMA, 128, LIMIT).path("text").asText("");
        } catch (Exception e) { // 시간 초과, 연결 실패, JSON 아님: 모두 대체 자막 (7.2)
            log.warn("llm failed, fallback caption: {}", e.toString());
            return fallback(glosses);
        }
        String bad = check(text, glosses, keepAsIs);
        if (bad != null) {
            log.warn("llm answer rejected ({}), fallback caption", bad);
            return fallback(glosses);
        }
        return new Draft(text, false);
    }

    /** 7.2 의 답 검사. 통과면 null, 아니면 이유. */
    static String check(String text, List<String> glosses, List<String> keepAsIs) {
        if (text == null || text.isBlank()) return "empty";
        for (String k : keepAsIs) if (!text.contains(k)) return "keepAsIs missing";
        Set<String> allowed = numbers(glosses);
        var m = NUMBER.matcher(text);
        while (m.find()) if (!allowed.contains(m.group())) return "number not in glosses";
        return null;
    }

    /** glosses 의 숫자 토큰 (부분 문자열이 아니라 숫자 단위). 이어진 숫자 gloss(#)는 붙인 값도 넣는다 (7.6 v1.1 과 같은 방식). */
    static Set<String> numbers(List<String> glosses) {
        Set<String> out = new HashSet<>();
        StringBuilder run = new StringBuilder();
        for (String g : glosses) {
            var m = NUMBER.matcher(g);
            while (m.find()) out.add(m.group());
            if (g.startsWith("#") && g.substring(1).chars().allMatch(Character::isDigit)) run.append(g.substring(1));
            else { if (!run.isEmpty()) out.add(run.toString()); run.setLength(0); }
        }
        if (!run.isEmpty()) out.add(run.toString());
        return out;
    }

    static final String SPEECH_SYSTEM = """
            공무원의 말을 농인에게 보여 줄 쉬운 한국어 한 문장(easyText)과 수어 단어 순서(sequence)로 바꾼다.
            답은 {"easyText": "...", "sequence": [{"gloss": "..."} 또는 {"spell": "..."}]} JSON 하나.
            1. easyText 는 짧고 쉬운 존댓말. 원문의 숫자·금액·날짜·급여명·기관명은 글자 그대로 남기고, 원문에 없는 숫자를 넣지 않는다.
            2. gloss 는 allowedGlosses 안에서만 고른다. 수어 어순대로, 조사와 어미는 뺀다.
            3. allowedGlosses 에 없는 이름·고유명사는 {"spell": "그 단어"} 로 쓴다. 나머지 없는 단어는 뺀다.""";

    private static final String SPEECH_SCHEMA = """
            {"type":"object","properties":{"easyText":{"type":"string"},"sequence":{"type":"array","items":{"type":"object",
            "properties":{"gloss":{"type":"string"},"spell":{"type":"string"}},"additionalProperties":false}}},
            "required":["easyText","sequence"],"additionalProperties":false}""";

    /** sequence 는 {gloss} 또는 {spell}. fallback 이면 LLM 답이 없어 easyText = 원문, sequence 는 빈 배열 (7.4). */
    record Speech(String easyText, ArrayNode sequence, boolean fallback) {}

    /** 7.4 공무원 말 → 쉬운 한국어 + gloss. keepAsIs 는 원문에 나온 고위험 단어 (easyText 에 글자 그대로 있어야 한다). */
    Speech koreanToGloss(String text, Set<String> allowedGlosses, List<String> keepAsIs) {
        if (!llm.configured()) return new Speech(text, JSON.createArrayNode(), true);
        var user = JSON.createObjectNode().put("task", "korean_to_gloss").put("text", text);
        allowedGlosses.forEach(user.putArray("allowedGlosses")::add);
        JsonNode answer;
        try {
            answer = llm.json(SPEECH_SYSTEM, user, SPEECH_SCHEMA, 256, LIMIT);
        } catch (Exception e) {
            log.warn("llm failed, speech as subtitle only: {}", e.toString());
            return new Speech(text, JSON.createArrayNode(), true);
        }
        var sequence = JSON.createArrayNode();
        for (JsonNode item : answer.path("sequence")) {
            String g = item.path("gloss").asText(""), spell = item.path("spell").asText("");
            if (!g.isEmpty()) sequence.addObject().put(allowedGlosses.contains(g) ? "gloss" : "spell", g); // 허용 어휘 밖 gloss 는 spell (7.4)
            else if (!spell.isEmpty()) sequence.addObject().put("spell", spell);
        }
        String easy = answer.path("easyText").asText("");
        String bad = checkEasy(easy, text, keepAsIs);
        if (bad != null) {
            log.warn("easyText rejected ({}), original as subtitle", bad);
            easy = text;
        }
        return new Speech(easy, sequence, false);
    }

    /** 7.4 easyText 검사. 통과면 null. */
    static String checkEasy(String easy, String text, List<String> keepAsIs) {
        if (easy == null || easy.isBlank()) return "empty";
        for (String k : keepAsIs) if (!easy.contains(k)) return "keepAsIs missing";
        Set<String> inText = numbers(List.of(text)), inEasy = numbers(List.of(easy));
        if (!inEasy.containsAll(inText)) return "number dropped";
        if (!inText.containsAll(inEasy)) return "number not in original";
        return null;
    }

    static Draft fallback(List<String> glosses) { return new Draft(String.join(" ", glosses), true); }
}
