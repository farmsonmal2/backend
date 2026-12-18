package sonmal.agent.summary;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import sonmal.agent.skill.SkillFolder;

class SummaryCardTest {
    static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void welfareDocsAndNextStep() throws Exception {
        JsonNode guide = JSON.readTree("""
                {"intent":{"code":"apply_disability_allowance","label":"장애수당 신청"},"cards":[
                 {"name":"신분증","source":"skill_doc","sourceRef":"docs/disability-allowance.md#구비서류"},
                 {"name":"통장 사본","note":"본인 명의","source":"skill_doc","sourceRef":"docs/disability-allowance.md#구비서류"}]}""");
        JsonNode s = SummaryCard.build(SkillFolder.read(Path.of("../skills/welfare-center")), List.of(guide, guide)).orElseThrow();
        assertEquals("[\"장애수당 신청\"]", s.get("topics").toString());
        assertEquals("[\"신분증\",\"통장 사본 (본인 명의)\"]", s.get("docs").toString());
        assertEquals("[\"가까운 읍·면·동 주민센터에 방문하거나 복지로 누리집에서 신청한다. 주소지가 아닌 주민센터에서도 된다.\"]", s.get("next").toString());
        assertEquals(List.of("장애수당", "신청", "신분증", "통장", "사본", "가져오다"), s.get("clips").findValuesAsText("gloss"));
        assertEquals("/media/clips/welfare-center/disability-allowance.mp4", s.at("/clips/0/clipUrl").asText());
    }

    @Test
    void departmentIsNotADocument() throws Exception {
        JsonNode guide = JSON.readTree("""
                {"intent":{"code":"guide_department","label":"진료과 안내"},"cards":[{"name":"이비인후과","note":"본관 2층","source":"skill_doc","sourceRef":"docs/departments.md#코감기"}]}""");
        JsonNode s = SummaryCard.build(SkillFolder.read(Path.of("../skills/hospital")), List.of(guide)).orElseThrow();
        assertTrue(s.get("docs").isEmpty());
        assertEquals("이비인후과 (본관 2층)", s.at("/next/0").asText());
    }

    @Test
    void nothingGuidedSendsNothing() {
        assertTrue(SummaryCard.build(JSON.createObjectNode(), List.of()).isEmpty());
    }
}
