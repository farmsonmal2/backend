package sonmal.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Service;
import sonmal.agent.skill.SkillStore;

/** AgentPort 구현 (명세서 4장). 메서드는 커밋마다 하나씩 채운다. */
@Service
public class AgentService {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final SkillStore skills;

    AgentService(SkillStore skills) {
        this.skills = skills;
    }

    /** 4.2 */
    public JsonNode counter(String counterId) {
        return skills.counter(counterId).orElseThrow(() -> new AgentException("COUNTER_NOT_FOUND", "없는 창구예요.", false));
    }

    /** 4.3 배포된 버전의 어휘. vocab.csv 의 파일 이름을 /media 주소로 바꾼다 (7.5). */
    public JsonNode vocab(String skillId) {
        ObjectNode c = skills.deployed(skillId).orElseThrow(() -> new AgentException("BAD_REQUEST", "배포된 Skill 이 없어요: " + skillId, false));
        ObjectNode out = JSON.createObjectNode().put("skillId", skillId).put("version", c.get("version").asText());
        out.set("thresholds", c.get("thresholds"));
        var vocab = out.putArray("vocab");
        for (JsonNode v : c.get("vocab")) {
            ObjectNode o = vocab.addObject().put("gloss", v.get("gloss").asText()).put("label", v.get("label").asText());
            if (v.has("highRiskType")) o.put("highRiskType", v.get("highRiskType").asText());
            if (v.has("modelIndex")) o.put("modelIndex", v.get("modelIndex").asInt());
            o.put("clipUrl", "/media/clips/" + skillId + "/" + v.get("clipFile").asText())
                    .put("thumbUrl", "/media/thumbs/" + skillId + "/" + v.get("thumbFile").asText())
                    .put("durationMs", v.get("durationMs").asInt());
            o.set("confusable", v.get("confusable"));
        }
        out.putObject("fingerspell"); // 시나리오 단어만 쓰므로 지문자 클립은 아직 없다
        return out;
    }
}
