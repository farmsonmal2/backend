package sonmal.agent.docs;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Skill docs/*.md → "##" 제목 단위 조각 → pgvector (명세서 8.6 docs.search). */
@Component
public class DocIndex {
    public record Chunk(String path, String heading, String text, double score) {}

    private final JdbcClient db;
    private final Embedder embedder;

    DocIndex(JdbcClient db, Embedder embedder) {
        this.db = db;
        this.embedder = embedder;
    }

    /** 이 버전의 조각이 아직 없으면 만든다. docs = Skill content 의 {경로: 본문}. */
    public void index(String skillId, String version, JsonNode docs) {
        if (db.sql("SELECT 1 FROM doc_chunk WHERE skill_id = ? AND version = ? LIMIT 1").params(skillId, version).query(Integer.class).optional().isPresent()) return;
        docs.fields().forEachRemaining(d -> {
            // 제목이 없으면 "구비서류" 조각끼리 구별이 안 돼 장애수당을 찾을 때 장애인연금이 먼저 나온다
            String title = d.getValue().asText().lines().filter(l -> l.startsWith("# ")).findFirst().map(l -> l.substring(2).strip() + "\n").orElse("");
            for (String[] c : split(d.getValue().asText())) {
                db.sql("INSERT INTO doc_chunk (skill_id, version, path, heading, body, embedding) VALUES (?, ?, ?, ?, ?, ?::vector)")
                        .params(skillId, version, d.getKey(), c[0], c[1], vector(embedder.embed(title + c[0] + "\n" + c[1]))).update();
            }
        });
    }

    /** 문서가 그대로인 새 버전: 임베딩을 다시 계산하지 않고 복사한다. */
    public void copy(String skillId, String from, String to) {
        db.sql("INSERT INTO doc_chunk (skill_id, version, path, heading, body, embedding) SELECT skill_id, ?, path, heading, body, embedding FROM doc_chunk WHERE skill_id = ? AND version = ?")
                .params(to, skillId, from).update();
    }

    /** 가까운 조각부터. score = 코사인 유사도. */
    public List<Chunk> search(String skillId, String version, String query, int topK) {
        String q = vector(embedder.embed(query));
        return db.sql("SELECT path, heading, body, 1 - (embedding <=> ?::vector) FROM doc_chunk WHERE skill_id = ? AND version = ? ORDER BY embedding <=> ?::vector LIMIT ?")
                .params(q, skillId, version, q, topK)
                .query((rs, n) -> new Chunk(rs.getString(1), rs.getString(2), rs.getString(3), Math.round(rs.getDouble(4) * 1000) / 1000.0))
                .list();
    }

    /** "## 제목" 마다 [제목, 본문]. "# 문서 제목"과 HTML 주석 줄은 뺀다. */
    public static List<String[]> split(String md) {
        List<String[]> out = new ArrayList<>();
        String heading = null;
        StringBuilder body = new StringBuilder();
        for (String line : (md + "\n## ").lines().toList()) {
            if (line.startsWith("## ")) {
                if (heading != null && !body.toString().isBlank()) out.add(new String[] {heading, body.toString().strip()});
                heading = line.substring(3).strip();
                body.setLength(0);
            } else if (heading != null && !line.strip().startsWith("<!--")) {
                body.append(line).append('\n');
            }
        }
        return out;
    }

    static String vector(float[] v) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < v.length; i++) sb.append(i > 0 ? "," : "").append(v[i]);
        return sb.append(']').toString();
    }
}
