package sonmal.agent.skill;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.yaml.snakeyaml.Yaml;

/**
 * Skill 폴더(명세서 8.1, 12.2) → 버전 하나의 content JSON.
 * 결과: SKILL.md 앞부분 설정 전부 + instructions(본문) + vocab[] + risk + tools + policy + evalCases[] + docs{경로: 본문}.
 * 형식이 틀리면 {@link SkillFormatException} 에 틀린 곳을 모두 담아 던진다.
 */
public final class SkillFolder {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> HIGH_RISK = Set.of("benefit", "amount", "date", "account");
    private static final List<String> VOCAB_COLS =
            List.of("gloss", "label", "highRiskType", "modelIndex", "clipFile", "thumbFile", "durationMs", "confusable", "clipSource");

    private SkillFolder() {}

    public static ObjectNode read(Path dir) {
        List<String> errors = new ArrayList<>();
        ObjectNode c = frontMatter(dir.resolve("SKILL.md"), errors);
        for (String k : List.of("skillId", "name", "version"))
            if (!c.path(k).isTextual()) errors.add("SKILL.md: " + k + " 가 없어요");
        if (!c.path("thresholds").path("tauMin").isNumber() || !c.path("thresholds").path("tauLow").isNumber())
            errors.add("SKILL.md: thresholds.tauMin, tauLow 가 필요해요");
        if (c.path("skillId").isTextual() && !c.get("skillId").asText().equals(dir.getFileName().toString()))
            errors.add("SKILL.md: skillId 가 폴더 이름과 달라요");

        ArrayNode vocab = vocab(dir.resolve(c.path("packs").path("vocab").asText("vocab.csv")), errors);
        c.set("vocab", vocab);
        c.set("risk", yaml(dir.resolve(c.path("packs").path("risk").asText("risk.yaml")), errors));
        c.set("tools", yaml(dir.resolve("tools.yaml"), errors));
        c.set("policy", yaml(dir.resolve(c.path("policy").asText("policy.yaml")), errors));
        c.set("evalCases", yaml(dir.resolve("eval/cases.yaml"), errors).path("cases"));
        c.set("docs", docs(dir.resolve("docs"), dir));

        Set<String> glosses = new HashSet<>();
        vocab.forEach(v -> glosses.add(v.get("gloss").asText()));
        c.path("intents").forEach(it -> {
            for (String field : List.of("triggerGlosses", "askGlosses"))
                it.path(field).forEach(g -> {
                    if (!glosses.contains(g.asText())) errors.add("intents." + it.path("code").asText() + ": " + field + " '" + g.asText() + "' 가 vocab 에 없어요");
                });
            String ref = it.path("docsRef").asText(null);
            if (ref != null && !c.get("docs").has(ref)) errors.add("intents." + it.path("code").asText() + ": docsRef '" + ref + "' 파일이 없어요");
        });
        if (!errors.isEmpty()) throw new SkillFormatException(dir.getFileName().toString(), errors);
        return c;
    }

    private static ObjectNode frontMatter(Path skillMd, List<String> errors) {
        String text = readString(skillMd, errors);
        if (text == null) return JSON.createObjectNode();
        // 앞부분은 첫 줄 "---" 부터 다음 "---" 줄까지
        String[] parts = text.split("(?m)^---\\s*$", 3);
        if (parts.length < 3 || !parts[0].isBlank()) {
            errors.add("SKILL.md: 앞부분 YAML(---)이 없어요");
            return JSON.createObjectNode();
        }
        ObjectNode c = toObject(new Yaml().load(parts[1]), "SKILL.md", errors);
        c.put("instructions", parts[2].strip());
        return c;
    }

    // shortcut: 따옴표로 감싼 칸(값 안의 쉼표)은 지원하지 않는다. 그런 값이 생기면 CSV 라이브러리로 바꾼다.
    private static ArrayNode vocab(Path csv, List<String> errors) {
        ArrayNode out = JSON.createArrayNode();
        String text = readString(csv, errors);
        if (text == null) return out;
        List<String> lines = text.lines().filter(l -> !l.isBlank()).toList();
        if (lines.isEmpty() || !List.of(lines.get(0).split(",", -1)).equals(VOCAB_COLS)) {
            errors.add("vocab.csv: 첫 줄은 " + String.join(",", VOCAB_COLS) + " 이어야 해요");
            return out;
        }
        Set<String> seen = new HashSet<>();
        Set<Integer> indexes = new HashSet<>();
        for (int n = 1; n < lines.size(); n++) {
            String at = "vocab.csv " + (n + 1) + "줄: ";
            String[] f = lines.get(n).split(",", -1);
            if (f.length != VOCAB_COLS.size()) { errors.add(at + "칸 수가 " + VOCAB_COLS.size() + "개가 아니에요"); continue; }
            ObjectNode v = out.addObject();
            v.put("gloss", f[0]).put("label", f[1]);
            if (f[0].isEmpty() || f[1].isEmpty()) errors.add(at + "gloss, label 은 비울 수 없어요");
            if (!seen.add(f[0])) errors.add(at + "gloss '" + f[0] + "' 가 두 번 나와요");
            if (!f[2].isEmpty()) {
                if (!HIGH_RISK.contains(f[2])) errors.add(at + "highRiskType '" + f[2] + "' 는 benefit, amount, date, account 중 하나여야 해요");
                v.put("highRiskType", f[2]);
            }
            if (!f[3].isEmpty()) {
                try {
                    int i = Integer.parseInt(f[3]);
                    if (i < 0 || !indexes.add(i)) errors.add(at + "modelIndex " + i + " 가 음수이거나 겹쳐요");
                    v.put("modelIndex", i);
                } catch (NumberFormatException e) { errors.add(at + "modelIndex 가 숫자가 아니에요"); }
            }
            v.put("clipFile", f[4]).put("thumbFile", f[5]);
            if (f[4].isEmpty() || f[5].isEmpty()) errors.add(at + "clipFile, thumbFile 은 비울 수 없어요");
            try { v.put("durationMs", Integer.parseInt(f[6])); } catch (NumberFormatException e) { errors.add(at + "durationMs 가 숫자가 아니에요"); }
            ArrayNode conf = v.putArray("confusable");
            if (!f[7].isEmpty()) for (String g : f[7].split("\\|")) conf.add(g);
            if (!Set.of("nikl", "self").contains(f[8])) errors.add(at + "clipSource 는 nikl 또는 self 여야 해요");
            v.put("clipSource", f[8]);
        }
        // 헷갈리는 단어는 되묻기 후보로 쓰이므로 vocab 안에 있어야 한다 (명세서 4.5)
        out.forEach(v -> v.get("confusable").forEach(g -> {
            if (!seen.contains(g.asText())) errors.add("vocab.csv: '" + v.get("gloss").asText() + "' 의 confusable '" + g.asText() + "' 가 vocab 에 없어요");
        }));
        return out;
    }

    private static ObjectNode yaml(Path file, List<String> errors) {
        String text = readString(file, errors);
        return text == null ? JSON.createObjectNode() : toObject(new Yaml().load(text), file.getFileName().toString(), errors);
    }

    private static ObjectNode docs(Path docsDir, Path root) {
        ObjectNode out = JSON.createObjectNode();
        if (!Files.isDirectory(docsDir)) return out;
        try (Stream<Path> s = Files.walk(docsDir)) {
            for (Path p : s.filter(p -> p.toString().endsWith(".md")).sorted().toList())
                out.put(root.relativize(p).toString().replace('\\', '/'), Files.readString(p));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out;
    }

    private static ObjectNode toObject(Object loaded, String where, List<String> errors) {
        if (loaded instanceof Map<?, ?> m) return JSON.valueToTree(m);
        errors.add(where + ": YAML 이 객체 형태가 아니에요");
        return JSON.createObjectNode();
    }

    private static String readString(Path p, List<String> errors) {
        try {
            return Files.readString(p);
        } catch (IOException e) {
            errors.add(p.getFileName() + ": 파일을 읽을 수 없어요");
            return null;
        }
    }
}
