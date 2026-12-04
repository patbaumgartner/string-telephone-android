-- A failed Confbridge destroy must remain visibly pending until it succeeds.
ALTER TABLE group_calls ADD COLUMN end_requested_at BIGINT;

-- PostgreSQL enforces the one-active-call rule across concurrent first starts.
CREATE UNIQUE INDEX idx_group_calls_one_active ON group_calls(group_id) WHERE ended_at IS NULL;
