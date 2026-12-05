-- Transient verified drafts, separate from user-saved reports and legacy consultations.
CREATE TABLE document_guidance_session (
    id uuid PRIMARY KEY,
    account_id uuid NOT NULL REFERENCES account(id) ON DELETE CASCADE,
    start_key uuid NOT NULL,
    question text,
    state text NOT NULL CHECK (state IN ('INITIAL','CHOOSING','FOLLOWUP','READY','FAILED','EXPIRED')),
    attempt uuid,
    submitted jsonb,
    verified jsonb,
    final_verified jsonb,
    expires_at timestamptz NOT NULL,
    UNIQUE (account_id, start_key),
    CHECK ((state IN ('INITIAL','FOLLOWUP')) = (attempt IS NOT NULL)),
    CHECK ((state IN ('CHOOSING','READY','FOLLOWUP')) = (verified IS NOT NULL)),
    CHECK ((state = 'READY' AND submitted IS NOT NULL) = (final_verified IS NOT NULL))
);
CREATE INDEX document_guidance_expiry ON document_guidance_session(expires_at) WHERE state <> 'EXPIRED';
