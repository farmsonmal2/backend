package sonmal.agent.api;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import sonmal.agent.builder.SkillBuilder;

/** 관리 웹의 Skill 조립과 대화로 Skill 만들기 (기능과 화면구성 7, 8). */
@RestController
@RequestMapping("/api/admin")
class BuilderController {
    private final SkillBuilder builder;

    BuilderController(SkillBuilder builder) {
        this.builder = builder;
    }

    @GetMapping("/skills/{skillId}/composition")
    JsonNode composition(@PathVariable String skillId) {
        return builder.composition(skillId);
    }

    @PostMapping("/skills/{skillId}/versions")
    @ResponseStatus(HttpStatus.CREATED)
    JsonNode compose(@PathVariable String skillId, @RequestBody JsonNode req) {
        return builder.compose(skillId, req);
    }

    @PostMapping("/skill-drafts/chat")
    JsonNode chat(@RequestBody JsonNode req) {
        return builder.chat(req);
    }

    @PostMapping("/skills")
    @ResponseStatus(HttpStatus.CREATED)
    JsonNode create(@RequestBody JsonNode draft) {
        return builder.create(draft);
    }
}
