-- Review of an edition whose publisher-hosted illustrations are excluded from the text.
ALTER TABLE source_text_registration ADD COLUMN reviewed_body_sha256 varchar(64)
    CHECK (reviewed_body_sha256 IS NULL OR
           (syndicated_text_license IS NOT NULL AND syndicated_text_license = 'KOGL-1'
            AND reviewed_body_sha256 ~ '^[0-9a-f]{64}$'));
