-- A standing grant is explicit, applies to this registry only and follows the exact review chain.
ALTER TABLE managed_official_document
    ADD COLUMN standing_review uuid REFERENCES source_document_usage_review(id),
    ADD COLUMN blocked_version uuid REFERENCES source_document(id),
    ADD COLUMN reactivating boolean NOT NULL DEFAULT false,
    ADD COLUMN requires_review boolean NOT NULL DEFAULT false,
    ADD COLUMN wants_publication boolean NOT NULL DEFAULT false,
    ADD COLUMN last_attempt_day date,
    ADD COLUMN refresh_failures integer NOT NULL DEFAULT 0 CHECK (refresh_failures >= 0);
UPDATE managed_official_document m SET wants_publication=true WHERE EXISTS (
    SELECT FROM source_document d JOIN public_document_version p ON p.document_id=d.id
    WHERE d.source_registry_id=m.registry_id AND d.status='ACTIVE');

-- Keep all existing rights, integrity and source filters. A staged index may contain
-- a verified replacement which stays invisible until the pointer transaction commits.
ALTER VIEW eligible_document_search_chunk RENAME TO reviewed_document_search_chunk;
CREATE VIEW buildable_document_search_chunk AS
SELECT e.* FROM reviewed_document_search_chunk e JOIN source_document d ON d.id=e.document_id
WHERE NOT EXISTS (SELECT FROM managed_official_document m WHERE m.registry_id=d.source_registry_id
    AND (m.blocked_version=e.document_id OR d.last_checked_at IS NULL
        OR d.last_checked_at <= CURRENT_TIMESTAMP - INTERVAL '72 hours'));
CREATE VIEW eligible_document_search_chunk AS
SELECT e.* FROM buildable_document_search_chunk e JOIN source_document d ON d.id=e.document_id
WHERE NOT EXISTS (SELECT FROM managed_official_document m WHERE m.registry_id=d.source_registry_id
    AND (m.reactivating OR NOT EXISTS (SELECT FROM public_document_version p WHERE p.document_id=d.id)));
