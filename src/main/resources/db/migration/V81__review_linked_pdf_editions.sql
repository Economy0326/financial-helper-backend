-- The registry identifies the landing page. Each PDF review binds the exact linked bytes
-- to the immutable, text-only edition, independently of the landing HTML fingerprint.
ALTER TABLE source_text_registration
    ADD COLUMN attachment_url text,
    ADD COLUMN attachment_sha256 varchar(64),
    ADD CONSTRAINT reviewed_attachment_identity CHECK (
        (extraction_version = 'document-pdf-v1' AND attachment_url IS NOT NULL
         AND attachment_sha256 IS NOT NULL AND attachment_sha256 ~ '^[0-9a-f]{64}$')
        OR (extraction_version <> 'document-pdf-v1' AND attachment_url IS NULL AND attachment_sha256 IS NULL)
    );

CREATE INDEX source_text_registration_attachment_hash ON source_text_registration(attachment_sha256)
    WHERE attachment_sha256 IS NOT NULL;

CREATE OR REPLACE VIEW reviewed_document_search_chunk AS
SELECT c.id,c.sequence,c.body,c.body_sha256,c.parent_section,c.source_start_offset,c.source_end_offset,
       c.representation_metadata_json,c.chunk_config_version,d.id AS document_id,d.document_version,
       d.content_sha256,d.normalized_content,d.title,d.canonical_url,d.official_domain,u.id AS usage_id
FROM source_chunk c
JOIN source_document d ON d.id=c.source_document_id AND d.status='ACTIVE'
JOIN source_registry r ON r.id=d.source_registry_id AND r.enabled AND r.acquisition_type='HTML'
    AND r.official_domain=d.official_domain AND r.canonical_url=d.canonical_url
JOIN official_source_domain dom ON dom.domain=r.official_domain AND dom.enabled
JOIN source_text_registration t ON t.source_document_id=d.id AND t.document_version=d.document_version
    AND t.stored_text_sha256=d.content_sha256 AND t.extraction_version IN ('document-html-v1','document-pdf-v1')
JOIN source_document_usage_review u ON u.source_document_id=d.id AND u.document_version=d.document_version
    AND u.raw_sha256=d.raw_sha256 AND u.decision='ALLOWED' AND u.privacy_reviewed AND u.third_party_reviewed
WHERE c.chunk_config_version LIKE t.extraction_version || '-%'
    AND (t.extraction_version <> 'document-pdf-v1' OR t.attachment_sha256 IS NOT NULL)
    AND c.review_status NOT IN ('REVOKED','REJECTED')
    AND d.raw_sha256=d.content_sha256 AND d.original_content=convert_to(d.normalized_content,'UTF8')
    AND encode(sha256(d.original_content),'hex')=d.raw_sha256
    AND encode(sha256(convert_to(c.body,'UTF8')),'hex')=c.body_sha256
    AND string_to_array(u.allowed_scope,',') @> ARRAY['SEARCH','STORE','REVIEW','EXTRACT']
    AND NOT EXISTS (SELECT FROM source_document_usage_review n WHERE n.previous_review_id=u.id)
    AND NOT EXISTS (SELECT FROM source_document_usage_review other WHERE other.source_document_id=d.id
        AND other.document_version=d.document_version AND other.raw_sha256=d.raw_sha256 AND other.id<>u.id
        AND NOT EXISTS (SELECT FROM source_document_usage_review n WHERE n.previous_review_id=other.id))
    AND NOT d.search_change_hold;
