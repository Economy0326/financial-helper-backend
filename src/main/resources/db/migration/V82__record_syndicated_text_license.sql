-- Evidence observed on this edition. Effective permissions still come from the versioned review.
ALTER TABLE source_text_registration ADD COLUMN syndicated_text_license varchar(16)
    CHECK (syndicated_text_license IS NULL OR
        (syndicated_text_license = 'KOGL-1' AND extraction_version = 'document-html-v1' AND attachment_url IS NULL));
