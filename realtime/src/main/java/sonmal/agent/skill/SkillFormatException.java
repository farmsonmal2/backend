package sonmal.agent.skill;

import java.util.List;

/** Skill 폴더 형식 오류. 틀린 곳을 모두 담는다. */
public class SkillFormatException extends RuntimeException {
    private final List<String> errors;

    public SkillFormatException(String skill, List<String> errors) {
        super("Skill " + skill + " 형식 오류: " + String.join("; ", errors));
        this.errors = List.copyOf(errors);
    }

    public List<String> errors() { return errors; }
}
