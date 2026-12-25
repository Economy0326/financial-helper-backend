-- Separate from the claim READY pointer. A build never edits the live index.
CREATE TABLE document_search_pointer (
    singleton boolean PRIMARY KEY CHECK (singleton),
    active_id uuid,
    corpus_sha256 varchar(64),
    manifest jsonb,
    CHECK ((active_id IS NULL) = (corpus_sha256 IS NULL)),
    CHECK ((active_id IS NULL) = (manifest IS NULL))
);
INSERT INTO document_search_pointer(singleton) VALUES (true);

CREATE TABLE document_search_member (
    index_id uuid NOT NULL,
    chunk_id uuid NOT NULL REFERENCES source_chunk(id),
    fingerprint varchar(64) NOT NULL,
    keywords tsvector NOT NULL,
    PRIMARY KEY(index_id,chunk_id)
);
CREATE INDEX document_search_keywords ON document_search_member USING gin(keywords);

-- Immutable IDs are never republished. Receipts authorize offline artifact collection.
CREATE TABLE retired_document_search_index (
    id uuid PRIMARY KEY,
    corpus_sha256 varchar(64) NOT NULL
);

CREATE VIEW eligible_document_search_chunk AS
SELECT c.id,c.sequence,c.body,c.body_sha256,c.parent_section,c.source_start_offset,c.source_end_offset,
       c.representation_metadata_json,c.chunk_config_version,d.id AS document_id,d.document_version,
       d.content_sha256,d.normalized_content,d.title,d.canonical_url,d.official_domain,u.id AS usage_id
FROM source_chunk c
JOIN source_document d ON d.id=c.source_document_id AND d.status='ACTIVE'
JOIN source_registry r ON r.id=d.source_registry_id AND r.enabled AND r.acquisition_type='HTML'
    AND r.official_domain=d.official_domain AND r.canonical_url=d.canonical_url
JOIN official_source_domain dom ON dom.domain=r.official_domain AND dom.enabled
JOIN source_text_registration t ON t.source_document_id=d.id AND t.document_version=d.document_version
    AND t.stored_text_sha256=d.content_sha256 AND t.extraction_version='document-html-v1'
JOIN source_document_usage_review u ON u.source_document_id=d.id AND u.document_version=d.document_version
    AND u.raw_sha256=d.raw_sha256 AND u.decision='ALLOWED' AND u.privacy_reviewed AND u.third_party_reviewed
WHERE c.chunk_config_version LIKE 'document-html-v1-%'
    AND c.review_status NOT IN ('REVOKED','REJECTED')
    AND d.raw_sha256=d.content_sha256 AND d.original_content=convert_to(d.normalized_content,'UTF8')
    AND encode(sha256(d.original_content),'hex')=d.raw_sha256
    AND encode(sha256(convert_to(c.body,'UTF8')),'hex')=c.body_sha256
    AND string_to_array(u.allowed_scope,',') @> ARRAY['SEARCH','STORE','REVIEW','EXTRACT']
    AND NOT EXISTS (SELECT FROM source_document_usage_review n WHERE n.previous_review_id=u.id)
    AND NOT EXISTS (SELECT FROM source_document_usage_review other WHERE other.source_document_id=d.id
        AND other.document_version=d.document_version AND other.raw_sha256=d.raw_sha256 AND other.id<>u.id
        AND NOT EXISTS (SELECT FROM source_document_usage_review n WHERE n.previous_review_id=other.id))
    AND NOT EXISTS (SELECT FROM document_change_observation o WHERE o.source_document_id=d.id
        AND (o.change_detected OR o.last_result='INCOMPARABLE'));
