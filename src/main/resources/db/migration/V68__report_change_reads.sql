-- A report belongs to exactly one account. Deleting the report also removes its receipts.
CREATE TABLE report_change_read (
    report_id UUID NOT NULL REFERENCES document_claim_report(id) ON DELETE CASCADE,
    decision_id UUID NOT NULL REFERENCES reviewed_claim_change(id),
    read_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (report_id, decision_id)
);
