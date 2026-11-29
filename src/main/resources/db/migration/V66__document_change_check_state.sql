ALTER TABLE document_change_observation
    DROP CONSTRAINT document_change_observation_last_result_check,
    ALTER COLUMN checked_at DROP NOT NULL,
    ADD COLUMN last_success_at TIMESTAMPTZ,
    ADD COLUMN reason_code VARCHAR(48),
    ADD COLUMN attempt_id UUID,
    ADD COLUMN lease_until TIMESTAMPTZ,
    ADD CHECK (last_result IN ('NOT_CHECKED','UNCHANGED','CHANGED','FAILED','INCOMPARABLE')),
    ADD CHECK ((checked_at IS NULL) = (last_result = 'NOT_CHECKED'));

UPDATE document_change_observation SET last_success_at=checked_at
WHERE last_result IN ('CHANGED','UNCHANGED');
