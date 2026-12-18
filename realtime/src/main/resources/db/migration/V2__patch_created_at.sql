-- 관리 웹 승인 화면에 패치를 만든 시각을 보여 준다 (rest/api.yaml Patch.createdAt)
ALTER TABLE patch ADD COLUMN created_at timestamptz NOT NULL DEFAULT now();
