package sonmal.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.jdbc.JdbcTest;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ContextConfiguration;
import sonmal.agent.docs.DocIndex;
import sonmal.agent.guide.DocGuide;
import sonmal.agent.skill.SkillStore;
import sonmal.agent.tools.ToolGateway;
import sonmal.agent.tools.WelfareTools;
import sonmal.realtime.RealtimeApplication;

@JdbcTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({TestDb.class, DocIndex.class, SkillStore.class, AgentService.class, DocGuide.class, ToolGateway.class, WelfareTools.class})
@ComponentScan({"sonmal.agent.journal", "sonmal.agent.llm"})
@ContextConfiguration(classes = RealtimeApplication.class)
class SkillStoreTest {
    @Autowired JdbcClient db;
    @Autowired SkillStore store;
    @Autowired AgentService agent;
    @Autowired DocIndex docs;

    @Test
    void foldersAreRegisteredAndFirstVersionDeployed() {
        store.load();
        store.load(); // 두 번 돌려도 같다
        assertEquals("1.1.0", store.deployedVersion("welfare-center").orElseThrow());
        assertEquals("0.3.0", store.deployedVersion("hospital").orElseThrow());
        assertEquals(1L, db.sql("SELECT count(*) FROM skill_version WHERE skill_id = 'welfare-center'").query(Long.class).single());
        assertEquals("deployed", db.sql("SELECT status FROM skill_version WHERE skill_id = 'hospital'").query(String.class).single());
    }

    @Test
    void counterLookup() {
        store.load();
        JsonNode c = agent.counter("CC-003");
        assertEquals("welfare-center", c.get("skillId").asText());
        assertEquals("○○동 주민센터 3번 창구", c.get("name").asText());
        assertTrue(c.get("active").asBoolean());
        var e = assertThrows(AgentException.class, () -> agent.counter("CC-404"));
        assertEquals("COUNTER_NOT_FOUND", e.code());
    }

    @Test
    void vocabMatchesSpecShape() {
        store.load();
        JsonNode v = agent.vocab("welfare-center");
        assertEquals("1.1.0", v.get("version").asText());
        assertEquals(0.70, v.at("/thresholds/tauLow").asDouble());
        JsonNode pension = v.at("/vocab/0");
        assertEquals("장애인연금", pension.get("gloss").asText());
        assertEquals("benefit", pension.get("highRiskType").asText());
        assertEquals(0, pension.get("modelIndex").asInt());
        assertEquals("/media/clips/welfare-center/disability-pension.mp4", pension.get("clipUrl").asText());
        assertEquals("장애수당", pension.at("/confusable/0").asText());
        JsonNode idCard = sonmal.agent.skill.SkillFolderTest.byGloss(v, "신분증");
        assertFalse(idCard.has("modelIndex"), "말하기 전용 단어는 키를 생략 (명세서 0장)");
        assertFalse(idCard.has("highRiskType"));
        assertTrue(v.get("fingerspell").isObject());
        assertEquals("BAD_REQUEST", assertThrows(AgentException.class, () -> agent.vocab("bank")).code());
    }

    @Test
    void sameVersionWithChangedFolderIsNotOverwritten(@TempDir Path tmp) throws Exception {
        store.load();
        Path dir = tmp.resolve("welfare-center");
        sonmal.agent.skill.SkillFolderTest.copy(Path.of("../skills/welfare-center"), dir);
        Files.writeString(dir.resolve("SKILL.md"), Files.readString(dir.resolve("SKILL.md")).replace("tauLow: 0.70", "tauLow: 0.50"));
        new SkillStore(db, docs, tmp.toString()).load();
        assertEquals(0.70, store.deployed("welfare-center").orElseThrow().at("/thresholds/tauLow").asDouble());
    }
}
