package sonmal.agent.docs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.jdbc.JdbcTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ContextConfiguration;
import sonmal.agent.TestDb;
import sonmal.agent.skill.SkillStore;
import sonmal.realtime.RealtimeApplication;

@JdbcTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({TestDb.class, DocIndex.class, SkillStore.class})
@ContextConfiguration(classes = RealtimeApplication.class)
class DocIndexTest {
    @Autowired SkillStore store;
    @Autowired DocIndex docs;
    @Autowired JdbcClient db;

    @Test
    void splitsByHeadingAndDropsComments() {
        List<String[]> c = DocIndex.split("# 제목\n\n<!-- 메모 -->\n\n## 구비서류\n- 신분증\n\n## 빈 칸\n\n## 신청 방법\n주민센터 방문\n");
        assertEquals(2, c.size());
        assertEquals("구비서류", c.get(0)[0]);
        assertEquals("- 신분증", c.get(0)[1]);
        assertEquals("신청 방법", c.get(1)[0]);
    }

    @Test
    void foldersAreIndexedOnceAndSearchable() {
        store.run(null);
        store.run(null);
        assertEquals(6L, db.sql("SELECT count(*) FROM doc_chunk WHERE skill_id = 'welfare-center'").query(Long.class).single(), "문서 2개 × 제목 3개");
        var hit = docs.search("welfare-center", "1.0.0", "구비서류 신분증", 1).get(0);
        assertEquals("구비서류", hit.heading());
        assertTrue(hit.text().contains("통장 사본"));
        assertEquals(0, docs.search("hospital", "0.3.0", "구비서류", 5).stream().filter(h -> h.path().contains("disability")).count(), "다른 Skill 문서는 안 나옴");
    }
}
