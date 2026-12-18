package sonmal.agent.guide;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import sonmal.agent.skill.SkillFolder;

class IntentMatcherTest {
    static final JsonNode WELFARE = SkillFolder.read(Path.of("../skills/welfare-center")).get("intents");
    static final JsonNode HOSPITAL = SkillFolder.read(Path.of("../skills/hospital")).get("intents");

    static String code(JsonNode intents, List<List<String>> history) {
        return IntentMatcher.match(intents, history).map(i -> i.get("code").asText()).orElse(null);
    }

    @Test
    void scenarioWelfare() {
        var s1 = List.of("안녕하세요", "장애인연금", "상담", "오다");
        var s2 = List.of("장애수당", "받다", "원하다");
        var s3 = List.of("신청", "어떻게");
        var s4 = List.of("장애인연금", "얼마", "받다");
        assertEquals(null, code(WELFARE, List.of(s1)), "1번: 급여명만으로는 카드 안 띄움");
        assertEquals(null, code(WELFARE, List.of(s1, s2)), "2번도");
        assertEquals("apply_disability_allowance", code(WELFARE, List.of(s1, s2, s3)), "3번: 가장 최근 급여 = 장애수당");
        assertEquals(null, code(WELFARE, List.of(s1, s2, s3, s4)), "4번: 신청 없음");
    }

    @Test
    void sameSentenceTriggerWins() {
        assertEquals("apply_disability_pension",
                code(WELFARE, List.of(List.of("장애수당", "받다"), List.of("장애인연금", "신청", "원하다"))));
    }

    @Test
    void askWithoutAnyBenefitDoesNothing() {
        assertTrue(IntentMatcher.match(WELFARE, List.of(List.of("신청", "어떻게"))).isEmpty());
    }

    @Test
    void hospitalTriggersInSentence() {
        assertEquals("register_visit", code(HOSPITAL, List.of(List.of("안녕하세요", "접수", "원하다"))));
        assertEquals(null, code(HOSPITAL, List.of(List.of("안녕하세요"))));
        assertEquals("guide_department", code(HOSPITAL, List.of(List.of("접수", "원하다"), List.of("비염", "심하다", "오다"))), "10번");
    }
}
