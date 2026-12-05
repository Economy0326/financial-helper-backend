-- The report ID is its originating session ID. The snapshot outlives the transient payload.
CREATE TABLE saved_guidance_report (
    id uuid PRIMARY KEY,
    account_id uuid NOT NULL REFERENCES account(id) ON DELETE CASCADE,
    saved_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    question text NOT NULL,
    guide jsonb NOT NULL,
    basis jsonb NOT NULL CHECK (jsonb_typeof(basis) = 'array')
);
CREATE INDEX saved_guidance_report_owner ON saved_guidance_report(account_id, saved_at DESC, id);
