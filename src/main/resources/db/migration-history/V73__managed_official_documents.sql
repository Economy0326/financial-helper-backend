-- Operator state is separate from immutable versions, permission history and the active search index.
CREATE TABLE managed_official_document (
    registry_id uuid PRIMARY KEY REFERENCES source_registry(id),
    revision bigint NOT NULL DEFAULT 0,
    operation text CHECK (operation IN ('COLLECT','PUBLISH')),
    started_at timestamptz,
    error_code text,
    CHECK ((operation IS NULL) = (started_at IS NULL))
);
INSERT INTO managed_official_document(registry_id)
SELECT DISTINCT d.source_registry_id FROM source_document d
JOIN source_text_registration t ON t.source_document_id=d.id
WHERE d.status='ACTIVE' AND d.official_domain='fsc.go.kr' AND t.extraction_version='document-html-v1';
