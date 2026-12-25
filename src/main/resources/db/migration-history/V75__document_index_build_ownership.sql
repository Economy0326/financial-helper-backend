-- Committed before the runtime receives a build. Publication consumes this row atomically.
CREATE TABLE document_search_build (
    id uuid PRIMARY KEY,
    corpus_sha256 varchar(64) NOT NULL CHECK (corpus_sha256 ~ '^[0-9a-f]{64}$')
);
