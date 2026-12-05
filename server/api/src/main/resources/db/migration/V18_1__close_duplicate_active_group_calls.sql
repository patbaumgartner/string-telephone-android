-- Repair the pre-V19 concurrent-start race before V19 adds its unique index.
-- This version sorts before V19 for legacy installations. Installations that
-- already applied V19 skip this out-of-order repair and keep V19's checksum.
WITH ranked AS (
    SELECT bridge_id,
           ROW_NUMBER() OVER (PARTITION BY group_id ORDER BY started_at, bridge_id) AS position
    FROM group_calls
    WHERE ended_at IS NULL
), closed AS (
    UPDATE group_calls AS call
    SET ended_at = call.started_at
    FROM ranked
    WHERE call.bridge_id = ranked.bridge_id
      AND ranked.position > 1
    RETURNING call.bridge_id, call.ended_at
)
UPDATE group_call_participants AS participant
SET left_at = closed.ended_at
FROM closed
WHERE participant.bridge_id = closed.bridge_id
  AND participant.left_at IS NULL;
