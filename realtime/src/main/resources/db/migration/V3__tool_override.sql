-- 관리 웹에서 바꾼 도구 권한 (명세서 5.8). 없으면 Skill 의 tools.yaml 을 따른다. 진행 중인 상담에도 바로 적용된다.
CREATE TABLE tool_override (
    skill_id text NOT NULL REFERENCES skill,
    tool     text NOT NULL,
    allowed  boolean NOT NULL,
    PRIMARY KEY (skill_id, tool)
);
