-- Apply with old writers stopped. Never replace an in-flight attempt during cutover.
LOCK TABLE document_guidance_session IN ACCESS EXCLUSIVE MODE NOWAIT;
DO $$
BEGIN
    IF EXISTS (SELECT FROM document_guidance_session WHERE processing_until > clock_timestamp()) THEN
        RAISE EXCEPTION 'Wait for admitted guidance turns before cutover';
    END IF;
END $$;

-- A consumed follow-up can finish with the verified initial result if the final result failed.
ALTER TABLE document_guidance_session DROP CONSTRAINT document_guidance_session_check2,
    ADD CONSTRAINT guidance_final_requires_submission
        CHECK (final_verified IS NULL OR (state='READY' AND submitted IS NOT NULL));

UPDATE document_guidance_session
SET state=CASE WHEN state='FOLLOWUP' THEN 'READY' ELSE 'FAILED' END,
    attempt=NULL, processing_until=NULL
WHERE attempt IS NOT NULL;
UPDATE document_guidance_session SET retain_until=least(retain_until,expires_at);

-- Keep only the most recent charged intent. Saving or ending it never uncovers an older one.
WITH ranked AS (
    SELECT id, row_number() OVER (PARTITION BY account_id ORDER BY charge_day DESC NULLS LAST,
        daily_slot DESC NULLS LAST,id) AS position FROM document_guidance_session
)
UPDATE document_guidance_session s
SET state='EXPIRED',question=NULL,verified=NULL,final_verified=NULL,submitted=NULL
FROM ranked r WHERE r.id=s.id AND (r.position>1 OR s.charge_day IS NULL
    OR s.retain_until<=clock_timestamp() OR EXISTS (SELECT FROM saved_guidance_report WHERE id=s.id));

CREATE UNIQUE INDEX guidance_one_current_per_account ON document_guidance_session(account_id)
    WHERE state IN ('INITIAL','CHOOSING','FOLLOWUP','READY');
