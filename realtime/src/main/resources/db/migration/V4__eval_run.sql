CREATE SEQUENCE eval_run_no;
-- 같은 버전의 Eval 은 한 번에 하나만 (5.5 EVAL_RUNNING)
CREATE UNIQUE INDEX eval_run_running ON eval_run (skill_id, version) WHERE status = 'running';
