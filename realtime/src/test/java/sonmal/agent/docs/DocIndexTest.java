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
        store.load();
        store.load();
        assertEquals(6L, db.sql("SELECT count(*) FROM doc_chunk WHERE skill_id = 'welfare-center'").query(Long.class).single(), "문서 2개 × 제목 3개");
        var hit = docs.search("welfare-center", "1.1.0", "구비서류 신분증", 1).get(0);
        assertEquals("구비서류", hit.heading());
        assertTrue(hit.text().contains("통장 사본"));
        assertEquals(0, docs.search("hospital", "0.4.0", "구비서류", 5).stream().filter(h -> h.path().contains("disability")).count(), "다른 Skill 문서는 안 나옴");
    }

    @Test
    void sameHeadingIsToldApartByDocumentTitle() {
        store.load();
        for (String[] q : new String[][] {{"장애수당 구비서류", "docs/disability-allowance.md"}, {"장애인연금 구비서류", "docs/disability-pension.md"}}) {
            // 가짜 임베딩은 단어 수만 세므로 어느 문서인지만 본다
            assertEquals(q[1], docs.search("welfare-center", "1.1.0", q[0], 1).get(0).path(), q[0]);
        }
    }

    @Test
    void missingChunksAreRebuiltForEveryVersion() {
        store.load();
        store.addVersion("welfare-center", "1.1.1", "1.1.0", store.content("welfare-center", "1.1.0").orElseThrow().deepCopy(), "admin");
        db.sql("DELETE FROM doc_chunk").update(); // V6 과 같은 상황
        store.load();
        for (String v : new String[] {"1.1.0", "1.1.1"})
            assertEquals(6L, db.sql("SELECT count(*) FROM doc_chunk WHERE version = ?").param(v).query(Long.class).single(), v);
    }
}
