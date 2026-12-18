-- 에이전트 (sonmal.agent) 스키마. 세션 안에서만 유일한 id 는 (session_id, X) 로 잡는다 (명세서 2.2).
CREATE EXTENSION IF NOT EXISTS vector;

-- Skill 관리: 버전은 고치지 않고 새로 만든다. 배포 = skill.deployed_version 포인터를 옮기는 것.
CREATE TABLE skill (
    skill_id         text PRIMARY KEY,
    name             text NOT NULL,
    deployed_version text
);

CREATE TABLE skill_version (
    skill_id     text NOT NULL REFERENCES skill,
    version      text NOT NULL,
    status       text NOT NULL CHECK (status IN ('draft', 'blocked', 'deployed')),
    content      jsonb NOT NULL,              -- SkillFolder.read 결과 전체
    base_version text,                        -- 패치·조립의 출발 버전
    origin       text NOT NULL CHECK (origin IN ('folder', 'patch', 'builder', 'admin')),
    created_at   timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (skill_id, version)
);

ALTER TABLE skill ADD FOREIGN KEY (skill_id, deployed_version) REFERENCES skill_version (skill_id, version);

CREATE TABLE counter (
    counter_id text PRIMARY KEY,              -- CC-003
    name       text NOT NULL,
    skill_id   text NOT NULL REFERENCES skill,
    active     boolean NOT NULL DEFAULT true
);

-- docs.search (RAG). 버전마다 조각을 둔다 (문서가 같으면 임베딩을 복사해 다시 만들지 않음).
CREATE TABLE doc_chunk (
    id        bigserial PRIMARY KEY,
    skill_id  text NOT NULL,
    version   text NOT NULL,
    path      text NOT NULL,                  -- docs/disability-pension.md
    heading   text NOT NULL,                  -- 구비서류
    body      text NOT NULL,
    embedding vector(1024) NOT NULL,          -- bge-m3
    FOREIGN KEY (skill_id, version) REFERENCES skill_version
);
CREATE INDEX doc_chunk_embedding ON doc_chunk USING hnsw (embedding vector_cosine_ops);

-- 상담
CREATE TABLE session (
    session_id    text PRIMARY KEY,           -- S-20261217-0007
    counter_id    text NOT NULL REFERENCES counter,
    skill_id      text NOT NULL,
    skill_version text NOT NULL,              -- 시작 때 버전을 끝까지 쓴다 (4.12)
    device_type   text NOT NULL,
    started_at    timestamptz NOT NULL,
    ended_at      timestamptz,
    end_reason    text,
    FOREIGN KEY (skill_id, skill_version) REFERENCES skill_version
);

CREATE TABLE turn (
    session_id text NOT NULL REFERENCES session,
    turn_id    text NOT NULL,
    speaker    text NOT NULL CHECK (speaker IN ('deaf', 'officer')),
    text       text NOT NULL,                 -- 가린 뒤 (7.6)
    glosses    jsonb,
    status     text,                          -- delivered | fallback
    at         timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (session_id, turn_id)
);

CREATE TABLE confirmation (
    session_id   text NOT NULL REFERENCES session,
    confirm_id   text NOT NULL,               -- CF-0007-001
    caption_id   text NOT NULL,
    items        jsonb NOT NULL,              -- 보여 준 후보
    outcome      text CHECK (outcome IN ('confirmed', 'none_matched', 'timeout')),
    picks        jsonb,
    responded_ms int,
    needs_review boolean NOT NULL DEFAULT false,
    created_at   timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (session_id, confirm_id)
);

CREATE TABLE journal (
    session_id text PRIMARY KEY REFERENCES session,
    journal_id text NOT NULL,
    summary    text NOT NULL,
    intent     jsonb,
    docs       jsonb NOT NULL,                -- 안내한 서류 카드
    created_at timestamptz NOT NULL DEFAULT now()
);

-- 복지 API 조회 결과 24시간 (8.6)
CREATE TABLE tool_cache (
    cache_key  text PRIMARY KEY,              -- welfare.detail:WLF00000033
    body       jsonb NOT NULL,
    fetched_at timestamptz NOT NULL
);

-- 하네스
CREATE TABLE audit_log (
    id         bigserial PRIMARY KEY,
    at         timestamptz NOT NULL DEFAULT now(),
    actor      text NOT NULL,                 -- agent | admin | officer:CC-003
    action     text NOT NULL,                 -- tool:welfare.search | journal.read | skill.tools.put | patch.approve
    session_id text,
    skill_id   text,
    allowed    boolean NOT NULL,
    detail     jsonb                          -- 가린 인자, durationMs, resultCount
);

CREATE TABLE eval_run (
    run_id      text PRIMARY KEY,             -- EV-0014
    skill_id    text NOT NULL,
    version     text NOT NULL,
    status      text NOT NULL CHECK (status IN ('running', 'passed', 'failed')),
    metrics     jsonb,
    failures    jsonb,
    started_at  timestamptz NOT NULL DEFAULT now(),
    finished_at timestamptz,
    FOREIGN KEY (skill_id, version) REFERENCES skill_version
);

CREATE TABLE feedback (
    feedback_id text PRIMARY KEY,             -- FB-0112
    session_id  text REFERENCES session,
    counter_id  text NOT NULL REFERENCES counter,
    source      text NOT NULL CHECK (source IN ('monitor_web', 'glass')),
    text        text NOT NULL,
    context     jsonb,                        -- 가린 맥락
    created_at  timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE patch (
    patch_id      text PRIMARY KEY,           -- PT-0031
    feedback_id   text REFERENCES feedback,   -- 대화로 만들기면 null
    skill_id      text NOT NULL REFERENCES skill,
    base_version  text NOT NULL,
    status        text NOT NULL CHECK (status IN ('analyzing', 'eval_running', 'ready', 'eval_failed', 'needs_input', 'applied', 'rejected')),
    changes       jsonb NOT NULL,
    eval_cases    jsonb NOT NULL,
    needs         jsonb NOT NULL,
    review        jsonb NOT NULL,             -- ["admin", "interpreter"]
    eval_run_id   text REFERENCES eval_run,
    new_version   text,
    decided_at    timestamptz,
    decision_note text
);
