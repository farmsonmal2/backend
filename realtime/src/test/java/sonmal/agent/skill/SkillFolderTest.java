package sonmal.agent.skill;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

public class SkillFolderTest {
    static final Path SKILLS = Path.of("../skills");

    @Test
    void readsRealWelfareCenter() {
        JsonNode c = SkillFolder.read(SKILLS.resolve("welfare-center"));
        assertEquals("welfare-center", c.get("skillId").asText());
        assertEquals("1.0.0", c.get("version").asText());
        assertEquals(0.35, c.at("/thresholds/tauMin").asDouble());
        JsonNode pension = c.get("vocab").get(0);
        assertEquals("장애인연금", pension.get("gloss").asText());
        assertEquals("benefit", pension.get("highRiskType").asText());
        assertEquals(0, pension.get("modelIndex").asInt());
        assertEquals("장애수당", pension.get("confusable").get(0).asText());
        assertFalse(byGloss(c, "신분증").has("modelIndex"), "신분증은 말하기 전용");
        assertTrue(c.get("docs").has("docs/disability-pension.md"));
        assertEquals("welfare.search", c.at("/tools/allow/0/tool").asText());
        assertEquals("standard", c.at("/policy/confirm/mode").asText());
        assertTrue(c.get("instructions").asText().startsWith("너는 주민센터"));
        assertTrue(c.get("evalCases").size() >= 3);
    }

    @Test
    void readsRealHospital() {
        JsonNode c = SkillFolder.read(SKILLS.resolve("hospital"));
        assertEquals(1, c.at("/tools/allow").size());
        assertEquals("docs.search", c.at("/tools/allow/0/tool").asText());
        assertEquals("strict", c.at("/policy/confirm/mode").asText());
    }

    @Test
    void collectsAllErrors(@TempDir Path tmp) throws IOException {
        Path dir = tmp.resolve("broken");
        copy(SKILLS.resolve("welfare-center"), dir);
        Files.writeString(dir.resolve("vocab.csv"), """
                gloss,label,highRiskType,modelIndex,clipFile,thumbFile,durationMs,confusable,clipSource
                장애인연금,장애인연금,money,0,a.mp4,a.jpg,1500,없는단어,self
                장애인연금,장애인연금,,0,a.mp4,a.jpg,x,,youtube
                """);
        var e = assertThrows(SkillFormatException.class, () -> SkillFolder.read(dir));
        String all = String.join("\n", e.errors());
        assertTrue(all.contains("skillId 가 폴더 이름과 달라요"), all);
        assertTrue(all.contains("highRiskType 'money'"), all);
        assertTrue(all.contains("두 번 나와요"), all);
        assertTrue(all.contains("modelIndex 0 가 음수이거나 겹쳐요"), all);
        assertTrue(all.contains("durationMs 가 숫자가 아니에요"), all);
        assertTrue(all.contains("clipSource"), all);
        assertTrue(all.contains("confusable '없는단어'"), all);
        assertTrue(all.contains("triggerGlosses '장애수당'"), all);
    }

    public static JsonNode byGloss(JsonNode content, String gloss) {
        for (JsonNode v : content.get("vocab")) if (v.get("gloss").asText().equals(gloss)) return v;
        throw new AssertionError("vocab 에 없음: " + gloss);
    }

    public static void copy(Path from, Path to) throws IOException {
        try (var s = Files.walk(from)) {
            for (Path p : s.toList()) {
                Path t = to.resolve(from.relativize(p).toString());
                if (Files.isDirectory(p)) Files.createDirectories(t);
                else Files.copy(p, t);
            }
        }
    }
}
