-- One charge is the consultation itself. Pre-public sessions have no charge slot.
ALTER TABLE document_guidance_session
    ADD COLUMN charge_day date,
    ADD COLUMN daily_slot smallint,
    ADD COLUMN request_hash varchar(64),
    ADD COLUMN processing_until timestamptz,
    ADD COLUMN retain_until timestamptz,
    ADD CONSTRAINT guidance_charge_pair CHECK ((charge_day IS NULL) = (daily_slot IS NULL)),
    ADD CONSTRAINT guidance_daily_slot CHECK (daily_slot BETWEEN 1 AND 3),
    ADD CONSTRAINT guidance_daily_unique UNIQUE(account_id, charge_day, daily_slot);
UPDATE document_guidance_session SET retain_until=expires_at,
    processing_until=CASE WHEN attempt IS NOT NULL THEN LEAST(expires_at,now()) END;
ALTER TABLE document_guidance_session ALTER COLUMN retain_until SET NOT NULL,
    ADD CONSTRAINT guidance_attempt_deadline CHECK ((attempt IS NULL) = (processing_until IS NULL));
CREATE INDEX guidance_pending_deadline ON document_guidance_session(processing_until) WHERE attempt IS NOT NULL;
CREATE INDEX guidance_payload_expiry ON document_guidance_session(retain_until) WHERE state <> 'EXPIRED';

-- Metadata publication is explicitly approved per immutable version.
CREATE TABLE public_document_version (
    document_id uuid PRIMARY KEY REFERENCES source_document(id)
);
