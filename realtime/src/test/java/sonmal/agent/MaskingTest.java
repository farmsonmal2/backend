package sonmal.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import org.junit.jupiter.api.Test;

class MaskingTest {
    @Test
    void masksThreePatterns() {
        assertEquals("주민번호 [주민번호] 이에요", Masking.mask("주민번호 900101-1234567 이에요"));
        assertEquals("[주민번호]", Masking.mask("9001011234567"));
        assertEquals("전화 [전화번호] 로", Masking.mask("전화 010-1234-5678 로"));
        assertEquals("[전화번호]", Masking.mask("01012345678"));
        assertEquals("계좌 [계좌번호]", Masking.mask("계좌 123-456-789012"));
        assertEquals("장애인연금을 신청하려고 왔어요.", Masking.mask("장애인연금을 신청하려고 왔어요."));
    }

    @Test
    void joinsNumberGlossesBeforeMasking() {
        assertEquals(List.of("전화", "[전화번호]", "알다"), Masking.maskGlosses(List.of("전화", "#010", "#1234", "#5678", "알다")));
        assertEquals(List.of("#30", "만원"), Masking.maskGlosses(List.of("#30", "만원")));
    }
}
