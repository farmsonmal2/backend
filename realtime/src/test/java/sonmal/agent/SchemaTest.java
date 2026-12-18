package sonmal.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.jdbc.JdbcTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ContextConfiguration;
import sonmal.realtime.RealtimeApplication;

@JdbcTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import(TestDb.class)
@ContextConfiguration(classes = RealtimeApplication.class)
class SchemaTest {
    @Autowired JdbcClient db;

    @Test
    void migrationCreatesTablesAndVector() {
        long tables = db.sql("SELECT count(*) FROM information_schema.tables WHERE table_schema = 'public' AND table_name <> 'flyway_schema_history'")
                .query(Long.class).single();
        assertEquals(13, tables);
        assertEquals("vector", db.sql("SELECT extname FROM pg_extension WHERE extname = 'vector'").query(String.class).single());
        assertEquals(1L, db.sql("SELECT count(*) FROM information_schema.columns WHERE table_name = 'patch' AND column_name = 'created_at'").query(Long.class).single());
    }

    @Test
    void skillVersionAndCosineSearch() {
        db.sql("INSERT INTO skill (skill_id, name) VALUES ('t', 'test')").update();
        db.sql("INSERT INTO skill_version (skill_id, version, status, content, origin) VALUES ('t', '1.0.0', 'draft', '{}', 'folder')").update();
        db.sql("UPDATE skill SET deployed_version = '1.0.0' WHERE skill_id = 't'").update();
        String a = "[" + "1,".repeat(1023) + "1]", b = "[" + "-1,".repeat(1023) + "-1]";
        db.sql("INSERT INTO doc_chunk (skill_id, version, path, heading, body, embedding) VALUES ('t', '1.0.0', 'docs/a.md', 'A', 'a', ?::vector), ('t', '1.0.0', 'docs/b.md', 'B', 'b', ?::vector)")
                .params(a, b).update();
        assertEquals("A", db.sql("SELECT heading FROM doc_chunk ORDER BY embedding <=> ?::vector LIMIT 1").param(a).query(String.class).single());
    }

    @Test
    void deployPointerMustExist() {
        db.sql("INSERT INTO skill (skill_id, name) VALUES ('u', 'test')").update();
        assertThrows(DataIntegrityViolationException.class,
                () -> db.sql("UPDATE skill SET deployed_version = '9.9.9' WHERE skill_id = 'u'").update());
    }
}
