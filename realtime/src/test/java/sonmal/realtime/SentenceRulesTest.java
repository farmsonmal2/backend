package sonmal.realtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.List;
import org.junit.jupiter.api.Test;
import sonmal.agent.Masking;

/** LLM 답 검사 (7.2) 와 대체 자막 가림 (7.6). */
class SentenceRulesTest {
    @Test
    void fallbackCaptionSentToAgentIsMasked() {
        // 대체 자막을 4.7 로 보낼 때 쓰는 모양: 가린 gloss 를 이어 붙임 (가림 자체는 sonmal.agent.MaskingTest)
        assertEquals("전화 [전화번호]", LlmClient.fallback(Masking.maskGlosses(List.of("전화", "#010", "#1234", "#5678"))).text());
    }

    @Test
    void llmAnswerChecks() {
        var g = List.of("장애인연금", "신청", "오다");
        assertNull(LlmClient.check("장애인연금을 신청하려고 왔어요.", g, List.of("장애인연금")));
        assertNotNull(LlmClient.check("장애연금을 신청하려고 왔어요.", g, List.of("장애인연금"))); // keepAsIs 글자가 바뀜
        assertNotNull(LlmClient.check("장애인연금 30만원을 신청하려고 왔어요.", g, List.of("장애인연금"))); // glosses 에 없는 숫자
        assertNull(LlmClient.check("30만원을 신청해요.", List.of("#30", "만원", "신청"), List.of()));
        assertNotNull(LlmClient.check("300원이에요.", List.of("#3000", "원"), List.of())); // 부분 문자열로 통과하면 안 됨
        assertNull(LlmClient.check("1234번이에요.", List.of("#12", "#34", "번"), List.of())); // 이어진 숫자 gloss
        assertNotNull(LlmClient.check(" ", g, List.of()));
        assertEquals(new LlmClient.Draft("서류 무엇 필요", true), LlmClient.fallback(List.of("서류", "무엇", "필요")));
    }
}
