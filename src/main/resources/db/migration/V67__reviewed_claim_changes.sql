-- Independent of extraction matches and Claim approval. Superseding a decision only appends a row.
CREATE TABLE reviewed_claim_change (
    id UUID PRIMARY KEY,
    previous_document_id UUID NOT NULL REFERENCES source_document(id),
    current_document_id UUID NOT NULL REFERENCES source_document(id),
    previous_version INTEGER NOT NULL,
    current_version INTEGER NOT NULL CHECK (current_version = previous_version + 1),
    previous_claim_id VARCHAR(64) NOT NULL REFERENCES source_document_claim(candidate_id),
    current_claim_id VARCHAR(64) NOT NULL REFERENCES source_document_claim(candidate_id),
    previous_raw_sha256 VARCHAR(64) NOT NULL,
    current_raw_sha256 VARCHAR(64) NOT NULL,
    previous_approval_id UUID REFERENCES source_review_decision_audit(id),
    current_approval_id UUID REFERENCES source_review_decision_audit(id),
    decision VARCHAR(16) NOT NULL CHECK (decision IN ('NOTIFY','NO_NOTICE','HOLD')),
    reviewer_id UUID NOT NULL REFERENCES account(id),
    decided_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    supersedes UUID UNIQUE,
    UNIQUE (id,previous_claim_id,current_claim_id),
    FOREIGN KEY (supersedes,previous_claim_id,current_claim_id)
        REFERENCES reviewed_claim_change(id,previous_claim_id,current_claim_id),
    CHECK (previous_document_id <> current_document_id AND previous_claim_id <> current_claim_id),
    CHECK (decision='HOLD' OR (previous_approval_id IS NOT NULL AND current_approval_id IS NOT NULL)),
    FOREIGN KEY (previous_document_id,previous_raw_sha256) REFERENCES source_document(id,raw_sha256),
    FOREIGN KEY (current_document_id,current_raw_sha256) REFERENCES source_document(id,raw_sha256)
);
CREATE UNIQUE INDEX reviewed_change_initial_pair ON reviewed_claim_change(previous_claim_id,current_claim_id) WHERE supersedes IS NULL;
CREATE INDEX reviewed_change_by_document ON reviewed_claim_change(current_document_id);
CREATE INDEX reviewed_change_from_snapshot ON reviewed_claim_change(previous_claim_id,previous_document_id,previous_version);

CREATE FUNCTION protect_reviewed_claim_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Reviewed claim change decisions are append-only';
END;
$$;
CREATE TRIGGER reviewed_claim_change_immutable BEFORE UPDATE OR DELETE ON reviewed_claim_change
    FOR EACH ROW EXECUTE FUNCTION protect_reviewed_claim_change();
