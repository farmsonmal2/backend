package sonmal.agent.skill;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import sonmal.agent.docs.DocIndex;

/**
 * Skill 버전 저장소. 버전은 고치지 않고 새로 만들고, 배포는 skill.deployed_version 포인터만 옮긴다.
 * 시작할 때 skills/ 폴더와 skills/counters.csv 를 DB에 반영한다. 웹 서버가 접속을 받기 전에 끝난다 (빈 생성 중).
 */
@Component
public class SkillStore implements InitializingBean {
    private static final Logger log = LoggerFactory.getLogger(SkillStore.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final JdbcClient db;
    private final DocIndex docs;
    private final Path dir;
    private final Map<String, ObjectNode> versions = new ConcurrentHashMap<>(); // "skillId@version" → content (버전은 불변이라 캐시해도 됨)

    public SkillStore(JdbcClient db, DocIndex docs, @Value("${sonmal.skills-dir:../skills}") String dir) {
        this.db = db;
        this.docs = docs;
        this.dir = Path.of(dir);
    }

    @Override
    public void afterPropertiesSet() {
        load();
    }

    @Transactional
    public void load() {
        loadFolders();
        loadCounters();
        indexDocs();
    }

    /** 검색 조각이 없는 버전은 모두 만든다 (새 폴더 버전, 임베딩 방식을 바꿔 조각을 비운 뒤). */
    private void indexDocs() {
        db.sql("SELECT skill_id, version FROM skill_version v WHERE NOT EXISTS (SELECT 1 FROM doc_chunk d WHERE d.skill_id = v.skill_id AND d.version = v.version)")
                .query((rs, n) -> new String[] {rs.getString(1), rs.getString(2)}).list()
                .forEach(v -> docs.index(v[0], v[1], content(v[0], v[1]).orElseThrow().path("docs")));
    }

    /** 폴더마다 SKILL.md 의 version 을 등록. 형식이 틀린 Skill 만 건너뛴다. */
    void loadFolders() {
        try (Stream<Path> s = Files.list(dir)) {
            for (Path p : s.filter(p -> Files.isRegularFile(p.resolve("SKILL.md"))).sorted().toList()) {
                try {
                    register(SkillFolder.read(p));
                } catch (SkillFormatException e) {
                    log.error("{}", e.getMessage());
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("skills 폴더를 읽을 수 없어요: " + dir.toAbsolutePath(), e);
        }
    }

    private void register(ObjectNode c) {
        String id = c.get("skillId").asText(), version = c.get("version").asText();
        db.sql("INSERT INTO skill (skill_id, name) VALUES (?, ?) ON CONFLICT (skill_id) DO UPDATE SET name = EXCLUDED.name")
                .params(id, c.get("name").asText()).update();
        Optional<String> stored = db.sql("SELECT content::text FROM skill_version WHERE skill_id = ? AND version = ?")
                .params(id, version).query(String.class).optional();
        if (stored.isPresent()) {
            if (!read(stored.get()).equals(c)) log.warn("Skill {} {} 폴더 내용이 DB와 달라요. 반영하려면 SKILL.md 의 version 을 올리세요.", id, version);
            return;
        }
        db.sql("INSERT INTO skill_version (skill_id, version, status, content, origin) VALUES (?, ?, 'draft', ?::jsonb, 'folder')")
                .params(id, version, c.toString()).update();
        log.info("Skill {} {} 등록", id, version);
        // shortcut: 배포된 버전이 하나도 없는 Skill 은 폴더 버전을 Eval 없이 바로 배포한다 (첫 기동용). 이후 배포는 Eval 게이트를 거친다.
        if (deployedVersion(id).isEmpty()) {
            db.sql("UPDATE skill_version SET status = 'deployed' WHERE skill_id = ? AND version = ?").params(id, version).update();
            db.sql("UPDATE skill SET deployed_version = ? WHERE skill_id = ?").params(version, id).update();
            log.info("Skill {} {} 첫 배포", id, version);
        }
    }

    /** counters.csv: counterId,name,skillId. 없는 Skill 을 가리키면 그 줄만 건너뛴다. */
    void loadCounters() {
        Path f = dir.resolve("counters.csv");
        if (!Files.exists(f)) return;
        try {
            for (String line : Files.readAllLines(f).stream().skip(1).filter(l -> !l.isBlank()).toList()) {
                String[] p = line.split(",", -1);
                if (p.length != 3 || db.sql("SELECT 1 FROM skill WHERE skill_id = ?").param(p[2]).query(Integer.class).optional().isEmpty()) {
                    log.error("counters.csv 줄을 건너뜀: {}", line);
                    continue;
                }
                db.sql("INSERT INTO counter (counter_id, name, skill_id) VALUES (?, ?, ?) ON CONFLICT (counter_id) DO UPDATE SET name = EXCLUDED.name, skill_id = EXCLUDED.skill_id")
                        .params(p[0], p[1], p[2]).update();
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public Optional<String> deployedVersion(String skillId) {
        return db.sql("SELECT deployed_version FROM skill WHERE skill_id = ? AND deployed_version IS NOT NULL")
                .param(skillId).query(String.class).optional();
    }

    /**
     * 관리 화면에 보이고 시험할 버전: 지금 배포된 버전, 또는 그보다 새로 만든 아직 배포 전 버전.
     * 되돌려서 내려간 버전(배포된 적 있지만 지금은 아님)과 패치 시험용 임시 버전("1.0.0+PT-0001")은 뺀다.
     */
    public Optional<String> latestVersion(String skillId) {
        return db.sql("SELECT v.version FROM skill_version v JOIN skill s USING (skill_id) WHERE skill_id = ? AND " + VISIBLE + " ORDER BY v.created_at DESC LIMIT 1")
                .param(skillId).query(String.class).optional();
    }

    /** s = skill, v = skill_version */
    public static final String VISIBLE = "v.version NOT LIKE '%+%' AND (v.status <> 'deployed' OR v.version = s.deployed_version)";

    /** base 다음의 비어 있는 패치 번호: 1.0.0 → 1.0.1 (이미 있으면 1.0.2 …). */
    public String nextVersion(String skillId, String base) {
        int dot = base.lastIndexOf('.');
        for (int n = Integer.parseInt(base.substring(dot + 1)) + 1; ; n++) {
            String v = base.substring(0, dot + 1) + n;
            if (content(skillId, v).isEmpty()) return v;
        }
    }

    /** base 에서 문서는 그대로 두고 설정만 바꾼 새 버전(draft)을 저장한다. content 의 version 은 여기서 채운다. */
    @Transactional
    public void addVersion(String skillId, String version, String base, ObjectNode content, String origin) {
        content.put("version", version);
        db.sql("INSERT INTO skill_version (skill_id, version, status, content, base_version, origin) VALUES (?, ?, 'draft', ?::jsonb, ?, ?)")
                .params(skillId, version, content.toString(), base, origin).update();
        docs.copy(skillId, base, version);
    }

    /** 폴더 없이 만든 새 Skill 의 첫 버전(draft). 이미 있는 skillId 면 DuplicateKeyException. */
    @Transactional
    public void create(String skillId, ObjectNode content) {
        db.sql("INSERT INTO skill (skill_id, name) VALUES (?, ?)").params(skillId, content.get("name").asText()).update();
        db.sql("INSERT INTO skill_version (skill_id, version, status, content, origin) VALUES (?, ?, 'draft', ?::jsonb, 'builder')")
                .params(skillId, content.get("version").asText(), content.toString()).update();
    }

    /** 패치 시험용 임시 버전을 지운다. */
    public void drop(String skillId, String version) {
        if (!version.contains("+")) throw new IllegalArgumentException("정식 버전은 지우지 않는다: " + version);
        db.sql("DELETE FROM doc_chunk WHERE skill_id = ? AND version = ?").params(skillId, version).update();
        db.sql("DELETE FROM skill_version WHERE skill_id = ? AND version = ?").params(skillId, version).update();
        versions.remove(skillId + "@" + version);
    }

    /** 시험 결과를 배포 전 버전의 상태에 반영: 미달이면 blocked, 통과면 다시 draft(배포 대기). */
    public void evaluated(String skillId, String version, boolean passed) {
        db.sql("UPDATE skill_version SET status = ? WHERE skill_id = ? AND version = ? AND status <> 'deployed'")
                .params(passed ? "draft" : "blocked", skillId, version).update();
    }

    public boolean wasDeployed(String skillId, String version) {
        return db.sql("SELECT 1 FROM skill_version WHERE skill_id = ? AND version = ? AND status = 'deployed'").params(skillId, version).query(Integer.class).optional().isPresent();
    }

    /** 포인터를 옮긴다. 다음 상담부터 이 버전을 쓴다. 게이트 검사는 부르는 쪽(EvalRunner, 패치 승인)이 한다. */
    @Transactional
    public void deploy(String skillId, String version) {
        db.sql("UPDATE skill_version SET status = 'deployed' WHERE skill_id = ? AND version = ?").params(skillId, version).update();
        db.sql("UPDATE skill SET deployed_version = ? WHERE skill_id = ?").params(version, skillId).update();
    }

    public Optional<ObjectNode> content(String skillId, String version) {
        String key = skillId + "@" + version;
        ObjectNode cached = versions.get(key);
        if (cached != null) return Optional.of(cached);
        Optional<ObjectNode> c = db.sql("SELECT content::text FROM skill_version WHERE skill_id = ? AND version = ?")
                .params(skillId, version).query(String.class).optional().map(SkillStore::read);
        c.ifPresent(v -> versions.put(key, v));
        return c;
    }

    /** 배포된 버전의 content. 배포된 버전이 없으면 비어 있음. */
    public Optional<ObjectNode> deployed(String skillId) {
        return deployedVersion(skillId).flatMap(v -> content(skillId, v));
    }

    /** 단어 영상·그림 주소 (7.5). mediaSkill 은 다른 Skill 에서 빌려 온 단어의 원래 폴더 (대화로 만든 Skill). */
    public static String media(String kind, JsonNode skill, JsonNode word) {
        String folder = word.path("mediaSkill").asText(skill.get("skillId").asText());
        return "/media/" + kind + "/" + folder + "/" + word.get(kind.equals("clips") ? "clipFile" : "thumbFile").asText();
    }

    public Optional<JsonNode> counter(String counterId) {
        return db.sql("SELECT counter_id, name, skill_id, active FROM counter WHERE counter_id = ?").param(counterId)
                .query((rs, n) -> (JsonNode) JSON.createObjectNode().put("counterId", rs.getString(1)).put("name", rs.getString(2))
                        .put("skillId", rs.getString(3)).put("active", rs.getBoolean(4)))
                .optional();
    }

    private static ObjectNode read(String json) {
        try {
            return (ObjectNode) JSON.readTree(json);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
