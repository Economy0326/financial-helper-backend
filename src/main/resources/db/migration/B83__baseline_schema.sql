-- Clean V83 install. V1..V83 remain authoritative for existing installations.
SET LOCAL search_path TO "${flyway:defaultSchema}", pg_catalog;

CREATE FUNCTION "${flyway:defaultSchema}".prohibit_source_text_registration_mutation() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    RAISE EXCEPTION 'text registration provenance is immutable';
END;
$$;

CREATE FUNCTION "${flyway:defaultSchema}".prohibit_source_usage_review_mutation() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    RAISE EXCEPTION 'source document usage review history is immutable';
END;
$$;

CREATE TABLE "${flyway:defaultSchema}".account (
    id uuid NOT NULL,
    display_name character varying(200),
    status character varying(32) NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL
);

CREATE TABLE "${flyway:defaultSchema}".account_identity (
    id uuid NOT NULL,
    account_id uuid NOT NULL,
    provider character varying(32) NOT NULL,
    provider_subject character varying(255) NOT NULL,
    created_at timestamp with time zone NOT NULL,
    last_seen_at timestamp with time zone NOT NULL,
    primary_login boolean DEFAULT false NOT NULL
);

CREATE TABLE "${flyway:defaultSchema}".account_session (
    id uuid NOT NULL,
    account_id uuid NOT NULL,
    token_hash character varying(64) NOT NULL,
    created_at timestamp with time zone NOT NULL,
    expires_at timestamp with time zone NOT NULL
);

CREATE TABLE "${flyway:defaultSchema}".managed_official_document (
    registry_id uuid NOT NULL,
    revision bigint DEFAULT 0 NOT NULL,
    operation text,
    started_at timestamp with time zone,
    error_code text,
    standing_review uuid,
    blocked_version uuid,
    reactivating boolean DEFAULT false NOT NULL,
    requires_review boolean DEFAULT false NOT NULL,
    wants_publication boolean DEFAULT false NOT NULL,
    last_attempt_day date,
    refresh_failures integer DEFAULT 0 NOT NULL,
    CONSTRAINT managed_official_document_check CHECK (((operation IS NULL) = (started_at IS NULL))),
    CONSTRAINT managed_official_document_operation_check CHECK ((operation = ANY (ARRAY['COLLECT'::text, 'PUBLISH'::text]))),
    CONSTRAINT managed_official_document_refresh_failures_check CHECK ((refresh_failures >= 0))
);

CREATE TABLE "${flyway:defaultSchema}".official_source_domain (
    domain character varying(255) NOT NULL,
    organization_name character varying(150) NOT NULL,
    enabled boolean DEFAULT true NOT NULL,
    created_at timestamp with time zone DEFAULT CURRENT_TIMESTAMP NOT NULL
);

CREATE TABLE "${flyway:defaultSchema}".source_chunk (
    id uuid NOT NULL,
    source_document_id uuid NOT NULL,
    chunk_config_version character varying(100) NOT NULL,
    sequence integer NOT NULL,
    body text NOT NULL,
    body_sha256 character varying(64) NOT NULL,
    parent_section text,
    article_reference character varying(255),
    page_reference character varying(100),
    locator text,
    source_start_offset integer NOT NULL,
    source_end_offset integer NOT NULL,
    representation_metadata_json text DEFAULT '{}'::text NOT NULL,
    review_status character varying(32) DEFAULT 'PENDING'::character varying NOT NULL,
    reviewed_at timestamp with time zone,
    created_at timestamp with time zone DEFAULT CURRENT_TIMESTAMP NOT NULL,
    updated_at timestamp with time zone DEFAULT CURRENT_TIMESTAMP NOT NULL,
    lock_version bigint DEFAULT 0 NOT NULL,
    keyword_search_vector tsvector GENERATED ALWAYS AS ((((((setweight(to_tsvector('simple'::regconfig, COALESCE(body, ''::text)), 'A'::"char") || setweight(to_tsvector('simple'::regconfig, COALESCE(parent_section, ''::text)), 'B'::"char")) || setweight(to_tsvector('simple'::regconfig, (COALESCE(article_reference, ''::character varying))::text), 'B'::"char")) || setweight(to_tsvector('simple'::regconfig, (COALESCE(page_reference, ''::character varying))::text), 'C'::"char")) || setweight(to_tsvector('simple'::regconfig, COALESCE(locator, ''::text)), 'C'::"char")) || setweight(to_tsvector('simple'::regconfig, COALESCE(representation_metadata_json, ''::text)), 'D'::"char"))) STORED,
    CONSTRAINT ck_source_chunk_body CHECK ((length(btrim(body)) > 0)),
    CONSTRAINT ck_source_chunk_body_sha256 CHECK (((body_sha256)::text ~ '^[0-9a-f]{64}$'::text)),
    CONSTRAINT ck_source_chunk_offsets CHECK (((source_start_offset >= 0) AND (source_end_offset > source_start_offset))),
    CONSTRAINT ck_source_chunk_representation_metadata_json CHECK ((jsonb_typeof((representation_metadata_json)::jsonb) = 'object'::text)),
    CONSTRAINT ck_source_chunk_review_status CHECK (((review_status)::text = ANY ((ARRAY['PENDING'::character varying, 'APPROVED'::character varying, 'REJECTED'::character varying])::text[]))),
    CONSTRAINT ck_source_chunk_reviewed_at CHECK (((((review_status)::text = 'PENDING'::text) AND (reviewed_at IS NULL)) OR (((review_status)::text = ANY ((ARRAY['APPROVED'::character varying, 'REJECTED'::character varying])::text[])) AND (reviewed_at IS NOT NULL)))),
    CONSTRAINT ck_source_chunk_sequence CHECK ((sequence >= 0))
);

CREATE TABLE "${flyway:defaultSchema}".source_document (
    id uuid NOT NULL,
    source_registry_id uuid NOT NULL,
    document_version integer NOT NULL,
    status character varying(32) NOT NULL,
    organization_name character varying(150) NOT NULL,
    official_domain character varying(255) NOT NULL,
    canonical_url text NOT NULL,
    resolved_url text NOT NULL,
    title text NOT NULL,
    published_at date,
    retrieved_at timestamp with time zone NOT NULL,
    last_checked_at timestamp with time zone NOT NULL,
    content_type character varying(255),
    http_etag text,
    http_last_modified text,
    raw_sha256 character varying(64) NOT NULL,
    content_sha256 character varying(64) NOT NULL,
    original_content bytea NOT NULL,
    normalized_content text NOT NULL,
    superseded_at timestamp with time zone,
    created_at timestamp with time zone NOT NULL,
    applicability_start_date date,
    applicability_end_date date,
    metadata_source_url text,
    search_change_hold boolean DEFAULT false NOT NULL,
    CONSTRAINT ck_source_document_applicability_window CHECK (((applicability_start_date IS NULL) OR (applicability_end_date IS NULL) OR (applicability_end_date >= applicability_start_date))),
    CONSTRAINT ck_source_document_content_sha256 CHECK (((content_sha256)::text ~ '^[0-9a-f]{64}$'::text)),
    CONSTRAINT ck_source_document_normalized_content CHECK ((length(btrim(normalized_content)) > 0)),
    CONSTRAINT ck_source_document_raw_sha256 CHECK (((raw_sha256)::text ~ '^[0-9a-f]{64}$'::text)),
    CONSTRAINT ck_source_document_status CHECK (((status)::text = ANY ((ARRAY['ACTIVE'::character varying, 'SUPERSEDED'::character varying])::text[]))),
    CONSTRAINT ck_source_document_superseded_at CHECK (((((status)::text = 'ACTIVE'::text) AND (superseded_at IS NULL)) OR (((status)::text = 'SUPERSEDED'::text) AND (superseded_at IS NOT NULL)))),
    CONSTRAINT ck_source_document_version CHECK ((document_version > 0))
);

CREATE TABLE "${flyway:defaultSchema}".source_document_usage_review (
    id uuid NOT NULL,
    source_document_id uuid NOT NULL,
    document_version integer NOT NULL,
    raw_sha256 character varying(64) NOT NULL,
    basis_url text NOT NULL,
    allowed_scope text NOT NULL,
    privacy_reviewed boolean NOT NULL,
    third_party_reviewed boolean NOT NULL,
    decision character varying(16) NOT NULL,
    reviewer_account_id uuid NOT NULL,
    decided_at timestamp with time zone DEFAULT CURRENT_TIMESTAMP NOT NULL,
    reason text NOT NULL,
    previous_review_id uuid,
    CONSTRAINT source_document_usage_review_check CHECK ((((decision)::text <> 'ALLOWED'::text) OR (privacy_reviewed AND third_party_reviewed AND (length(btrim(allowed_scope)) > 0)))),
    CONSTRAINT source_document_usage_review_decision_check CHECK (((decision)::text = ANY ((ARRAY['ALLOWED'::character varying, 'HOLD'::character varying, 'REJECTED'::character varying])::text[]))),
    CONSTRAINT source_document_usage_review_reason_check CHECK ((length(btrim(reason)) > 0))
);

CREATE TABLE "${flyway:defaultSchema}".source_registry (
    id uuid NOT NULL,
    source_key character varying(64) NOT NULL,
    organization_name character varying(150) NOT NULL,
    official_domain character varying(255) NOT NULL,
    canonical_url text NOT NULL,
    acquisition_type character varying(32) NOT NULL,
    enabled boolean DEFAULT true NOT NULL,
    created_at timestamp with time zone DEFAULT CURRENT_TIMESTAMP NOT NULL,
    updated_at timestamp with time zone DEFAULT CURRENT_TIMESTAMP NOT NULL,
    content_selector character varying(500),
    CONSTRAINT ck_source_registry_acquisition_type CHECK (((acquisition_type)::text = ANY ((ARRAY['HTML'::character varying, 'PDF'::character varying, 'HWP'::character varying])::text[])))
);

CREATE TABLE "${flyway:defaultSchema}".source_text_registration (
    source_document_id uuid NOT NULL,
    submitted_html_sha256 character varying(64) NOT NULL,
    extraction_selector character varying(500) NOT NULL,
    extraction_version character varying(64) NOT NULL,
    usage_review_id uuid NOT NULL,
    document_version integer NOT NULL,
    stored_text_sha256 character varying(64) NOT NULL,
    registered_by uuid NOT NULL,
    registered_at timestamp with time zone DEFAULT CURRENT_TIMESTAMP NOT NULL,
    attachment_url text,
    attachment_sha256 character varying(64),
    syndicated_text_license character varying(16),
    reviewed_body_sha256 character varying(64),
    CONSTRAINT reviewed_attachment_identity CHECK (((((extraction_version)::text = 'document-pdf-v1'::text) AND (attachment_url IS NOT NULL) AND (attachment_sha256 IS NOT NULL) AND ((attachment_sha256)::text ~ '^[0-9a-f]{64}$'::text)) OR (((extraction_version)::text <> 'document-pdf-v1'::text) AND (attachment_url IS NULL) AND (attachment_sha256 IS NULL)))),
    CONSTRAINT source_text_registration_check CHECK (((syndicated_text_license IS NULL) OR (((syndicated_text_license)::text = 'KOGL-1'::text) AND ((extraction_version)::text = 'document-html-v1'::text) AND (attachment_url IS NULL)))),
    CONSTRAINT source_text_registration_check1 CHECK (((reviewed_body_sha256 IS NULL) OR ((syndicated_text_license IS NOT NULL) AND ((syndicated_text_license)::text = 'KOGL-1'::text) AND ((reviewed_body_sha256)::text ~ '^[0-9a-f]{64}$'::text)))),
    CONSTRAINT source_text_registration_stored_text_sha256_check CHECK (((stored_text_sha256)::text ~ '^[0-9a-f]{64}$'::text)),
    CONSTRAINT source_text_registration_submitted_html_sha256_check CHECK (((submitted_html_sha256)::text ~ '^[0-9a-f]{64}$'::text))
);

CREATE VIEW "${flyway:defaultSchema}".reviewed_document_search_chunk AS
 SELECT c.id,
    c.sequence,
    c.body,
    c.body_sha256,
    c.parent_section,
    c.source_start_offset,
    c.source_end_offset,
    c.representation_metadata_json,
    c.chunk_config_version,
    d.id AS document_id,
    d.document_version,
    d.content_sha256,
    d.normalized_content,
    d.title,
    d.canonical_url,
    d.official_domain,
    u.id AS usage_id
   FROM ((((("${flyway:defaultSchema}".source_chunk c
     JOIN "${flyway:defaultSchema}".source_document d ON (((d.id = c.source_document_id) AND ((d.status)::text = 'ACTIVE'::text))))
     JOIN "${flyway:defaultSchema}".source_registry r ON (((r.id = d.source_registry_id) AND r.enabled AND ((r.acquisition_type)::text = 'HTML'::text) AND ((r.official_domain)::text = (d.official_domain)::text) AND (r.canonical_url = d.canonical_url))))
     JOIN "${flyway:defaultSchema}".official_source_domain dom ON ((((dom.domain)::text = (r.official_domain)::text) AND dom.enabled)))
     JOIN "${flyway:defaultSchema}".source_text_registration t ON (((t.source_document_id = d.id) AND (t.document_version = d.document_version) AND ((t.stored_text_sha256)::text = (d.content_sha256)::text) AND ((t.extraction_version)::text = ANY ((ARRAY['document-html-v1'::character varying, 'document-pdf-v1'::character varying])::text[])))))
     JOIN "${flyway:defaultSchema}".source_document_usage_review u ON (((u.source_document_id = d.id) AND (u.document_version = d.document_version) AND ((u.raw_sha256)::text = (d.raw_sha256)::text) AND ((u.decision)::text = 'ALLOWED'::text) AND u.privacy_reviewed AND u.third_party_reviewed)))
  WHERE (((c.chunk_config_version)::text ~~ ((t.extraction_version)::text || '-%'::text)) AND (((t.extraction_version)::text <> 'document-pdf-v1'::text) OR (t.attachment_sha256 IS NOT NULL)) AND ((c.review_status)::text <> ALL ((ARRAY['REVOKED'::character varying, 'REJECTED'::character varying])::text[])) AND ((d.raw_sha256)::text = (d.content_sha256)::text) AND (d.original_content = convert_to(d.normalized_content, 'UTF8'::name)) AND (encode(sha256(d.original_content), 'hex'::text) = (d.raw_sha256)::text) AND (encode(sha256(convert_to(c.body, 'UTF8'::name)), 'hex'::text) = (c.body_sha256)::text) AND (string_to_array(u.allowed_scope, ','::text) @> ARRAY['SEARCH'::text, 'STORE'::text, 'REVIEW'::text, 'EXTRACT'::text]) AND (NOT (EXISTS ( SELECT
           FROM "${flyway:defaultSchema}".source_document_usage_review n
          WHERE (n.previous_review_id = u.id)))) AND (NOT (EXISTS ( SELECT
           FROM "${flyway:defaultSchema}".source_document_usage_review other
          WHERE ((other.source_document_id = d.id) AND (other.document_version = d.document_version) AND ((other.raw_sha256)::text = (d.raw_sha256)::text) AND (other.id <> u.id) AND (NOT (EXISTS ( SELECT
                   FROM "${flyway:defaultSchema}".source_document_usage_review n
                  WHERE (n.previous_review_id = other.id)))))))) AND (NOT d.search_change_hold));

CREATE VIEW "${flyway:defaultSchema}".buildable_document_search_chunk AS
 SELECT e.id,
    e.sequence,
    e.body,
    e.body_sha256,
    e.parent_section,
    e.source_start_offset,
    e.source_end_offset,
    e.representation_metadata_json,
    e.chunk_config_version,
    e.document_id,
    e.document_version,
    e.content_sha256,
    e.normalized_content,
    e.title,
    e.canonical_url,
    e.official_domain,
    e.usage_id
   FROM ("${flyway:defaultSchema}".reviewed_document_search_chunk e
     JOIN "${flyway:defaultSchema}".source_document d ON ((d.id = e.document_id)))
  WHERE (NOT (EXISTS ( SELECT
           FROM "${flyway:defaultSchema}".managed_official_document m
          WHERE ((m.registry_id = d.source_registry_id) AND ((m.blocked_version = e.document_id) OR (d.last_checked_at IS NULL) OR (d.last_checked_at <= (CURRENT_TIMESTAMP - '72:00:00'::interval)))))));

CREATE TABLE "${flyway:defaultSchema}".document_guidance_session (
    id uuid NOT NULL,
    account_id uuid NOT NULL,
    start_key uuid NOT NULL,
    question text,
    state text NOT NULL,
    attempt uuid,
    submitted jsonb,
    verified jsonb,
    final_verified jsonb,
    expires_at timestamp with time zone NOT NULL,
    charge_day date,
    daily_slot smallint,
    request_hash character varying(64),
    processing_until timestamp with time zone,
    retain_until timestamp with time zone NOT NULL,
    CONSTRAINT document_guidance_session_check CHECK (((state = ANY (ARRAY['INITIAL'::text, 'FOLLOWUP'::text])) = (attempt IS NOT NULL))),
    CONSTRAINT document_guidance_session_check1 CHECK (((state = ANY (ARRAY['CHOOSING'::text, 'READY'::text, 'FOLLOWUP'::text])) = (verified IS NOT NULL))),
    CONSTRAINT document_guidance_session_state_check CHECK ((state = ANY (ARRAY['INITIAL'::text, 'CHOOSING'::text, 'FOLLOWUP'::text, 'READY'::text, 'FAILED'::text, 'EXPIRED'::text]))),
    CONSTRAINT guidance_attempt_deadline CHECK (((attempt IS NULL) = (processing_until IS NULL))),
    CONSTRAINT guidance_charge_pair CHECK (((charge_day IS NULL) = (daily_slot IS NULL))),
    CONSTRAINT guidance_daily_slot CHECK (((daily_slot >= 1) AND (daily_slot <= 3))),
    CONSTRAINT guidance_final_requires_submission CHECK (((final_verified IS NULL) OR ((state = 'READY'::text) AND (submitted IS NOT NULL))))
);

CREATE TABLE "${flyway:defaultSchema}".document_search_build (
    id uuid NOT NULL,
    corpus_sha256 character varying(64) NOT NULL,
    CONSTRAINT document_search_build_corpus_sha256_check CHECK (((corpus_sha256)::text ~ '^[0-9a-f]{64}$'::text))
);

CREATE TABLE "${flyway:defaultSchema}".document_search_member (
    index_id uuid NOT NULL,
    chunk_id uuid NOT NULL,
    fingerprint character varying(64) NOT NULL,
    keywords tsvector NOT NULL
);

CREATE TABLE "${flyway:defaultSchema}".document_search_pointer (
    singleton boolean NOT NULL,
    active_id uuid,
    corpus_sha256 character varying(64),
    manifest jsonb,
    CONSTRAINT document_search_pointer_check CHECK (((active_id IS NULL) = (corpus_sha256 IS NULL))),
    CONSTRAINT document_search_pointer_check1 CHECK (((active_id IS NULL) = (manifest IS NULL))),
    CONSTRAINT document_search_pointer_singleton_check CHECK (singleton)
);

CREATE TABLE "${flyway:defaultSchema}".public_document_version (
    document_id uuid NOT NULL
);

CREATE VIEW "${flyway:defaultSchema}".eligible_document_search_chunk AS
 SELECT e.id,
    e.sequence,
    e.body,
    e.body_sha256,
    e.parent_section,
    e.source_start_offset,
    e.source_end_offset,
    e.representation_metadata_json,
    e.chunk_config_version,
    e.document_id,
    e.document_version,
    e.content_sha256,
    e.normalized_content,
    e.title,
    e.canonical_url,
    e.official_domain,
    e.usage_id
   FROM ("${flyway:defaultSchema}".buildable_document_search_chunk e
     JOIN "${flyway:defaultSchema}".source_document d ON ((d.id = e.document_id)))
  WHERE (NOT (EXISTS ( SELECT
           FROM "${flyway:defaultSchema}".managed_official_document m
          WHERE ((m.registry_id = d.source_registry_id) AND (m.reactivating OR (NOT (EXISTS ( SELECT
                   FROM "${flyway:defaultSchema}".public_document_version p
                  WHERE (p.document_id = d.id)))))))));

CREATE TABLE "${flyway:defaultSchema}".guest_session (
    id uuid NOT NULL,
    token_hash text NOT NULL,
    created_at timestamp with time zone NOT NULL,
    expires_at timestamp with time zone NOT NULL,
    account_id uuid
);

CREATE TABLE "${flyway:defaultSchema}".guidance_budget_policy (
    singleton boolean NOT NULL,
    daily_nano_usd bigint NOT NULL,
    monthly_nano_usd bigint NOT NULL,
    concurrent_turns integer NOT NULL,
    CONSTRAINT guidance_budget_policy_concurrent_turns_check CHECK ((concurrent_turns >= 0)),
    CONSTRAINT guidance_budget_policy_daily_nano_usd_check CHECK ((daily_nano_usd >= 0)),
    CONSTRAINT guidance_budget_policy_monthly_nano_usd_check CHECK ((monthly_nano_usd >= 0)),
    CONSTRAINT guidance_budget_policy_singleton_check CHECK (singleton)
);

CREATE TABLE "${flyway:defaultSchema}".guidance_call_budget (
    id bigint NOT NULL,
    session_id uuid,
    slot smallint NOT NULL,
    reserved_nano_usd bigint NOT NULL,
    sent_at timestamp with time zone,
    finished_at timestamp with time zone,
    input_tokens integer,
    cached_tokens integer,
    output_tokens integer,
    cost_nano_usd bigint,
    CONSTRAINT guidance_call_budget_check CHECK (((cached_tokens >= 0) AND (cached_tokens <= input_tokens))),
    CONSTRAINT guidance_call_budget_check1 CHECK (((finished_at IS NULL) OR (sent_at IS NOT NULL))),
    CONSTRAINT guidance_call_budget_check2 CHECK ((((cost_nano_usd IS NULL) AND (input_tokens IS NULL) AND (cached_tokens IS NULL) AND (output_tokens IS NULL)) OR ((finished_at IS NOT NULL) AND (cost_nano_usd IS NOT NULL) AND (input_tokens IS NOT NULL) AND (cached_tokens IS NOT NULL) AND (output_tokens IS NOT NULL)))),
    CONSTRAINT guidance_call_budget_cost_nano_usd_check CHECK ((cost_nano_usd >= 0)),
    CONSTRAINT guidance_call_budget_input_tokens_check CHECK ((input_tokens >= 0)),
    CONSTRAINT guidance_call_budget_output_tokens_check CHECK ((output_tokens >= 0)),
    CONSTRAINT guidance_call_budget_reserved_nano_usd_check CHECK ((reserved_nano_usd > 0)),
    CONSTRAINT guidance_call_budget_slot_check CHECK (((slot >= 1) AND (slot <= 4)))
);

ALTER TABLE "${flyway:defaultSchema}".guidance_call_budget ALTER COLUMN id ADD GENERATED ALWAYS AS IDENTITY (
    SEQUENCE NAME "${flyway:defaultSchema}".guidance_call_budget_id_seq
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1
);

CREATE VIEW "${flyway:defaultSchema}".guidance_reserved_call AS
 SELECT b.id,
    b.session_id,
    b.slot,
    b.reserved_nano_usd,
    b.sent_at,
    b.finished_at,
    b.input_tokens,
    b.cached_tokens,
    b.output_tokens,
    b.cost_nano_usd
   FROM ("${flyway:defaultSchema}".guidance_call_budget b
     JOIN "${flyway:defaultSchema}".document_guidance_session s ON ((s.id = b.session_id)))
  WHERE ((b.sent_at IS NULL) AND (((s.state = 'INITIAL'::text) AND (s.processing_until > statement_timestamp()) AND ((b.slot <= 2) OR (s.expires_at > statement_timestamp()))) OR ((b.slot > 2) AND (((s.state = 'CHOOSING'::text) AND (s.expires_at > statement_timestamp())) OR ((s.state = 'FOLLOWUP'::text) AND (s.processing_until > statement_timestamp()))))));

CREATE TABLE "${flyway:defaultSchema}".oauth_login_state (
    id uuid NOT NULL,
    provider character varying(32) NOT NULL,
    state_hash character varying(64) NOT NULL,
    created_at timestamp with time zone NOT NULL,
    expires_at timestamp with time zone NOT NULL
);

CREATE TABLE "${flyway:defaultSchema}".retired_document_search_index (
    id uuid NOT NULL,
    corpus_sha256 character varying(64) NOT NULL
);

CREATE TABLE "${flyway:defaultSchema}".saved_guidance_report (
    id uuid NOT NULL,
    account_id uuid NOT NULL,
    saved_at timestamp with time zone DEFAULT clock_timestamp() NOT NULL,
    question text NOT NULL,
    guide jsonb NOT NULL,
    basis jsonb NOT NULL,
    CONSTRAINT saved_guidance_report_basis_check CHECK ((jsonb_typeof(basis) = 'array'::text))
);

CREATE TABLE "${flyway:defaultSchema}".source_chunk_configuration (
    config_version character varying(100) NOT NULL,
    config_json text NOT NULL,
    config_sha256 character varying(64) NOT NULL,
    created_at timestamp with time zone DEFAULT CURRENT_TIMESTAMP NOT NULL,
    CONSTRAINT ck_source_chunk_configuration_json CHECK ((jsonb_typeof((config_json)::jsonb) = 'object'::text)),
    CONSTRAINT ck_source_chunk_configuration_sha256 CHECK (((config_sha256)::text ~ '^[0-9a-f]{64}$'::text)),
    CONSTRAINT ck_source_chunk_configuration_version CHECK ((length(btrim((config_version)::text)) > 0))
);

CREATE TABLE "${flyway:defaultSchema}".source_reviewer_grant (
    account_id uuid NOT NULL,
    granted_by character varying(150) NOT NULL,
    granted_at timestamp with time zone DEFAULT CURRENT_TIMESTAMP NOT NULL,
    revoked_at timestamp with time zone,
    revoked_by character varying(150),
    revocation_reason text,
    CONSTRAINT ck_source_reviewer_grant_name CHECK ((length(btrim((granted_by)::text)) > 0)),
    CONSTRAINT ck_source_reviewer_grant_revocation CHECK ((((revoked_at IS NULL) AND (revoked_by IS NULL) AND (revocation_reason IS NULL)) OR ((revoked_at IS NOT NULL) AND (length(btrim((revoked_by)::text)) > 0) AND (length(btrim(revocation_reason)) > 0))))
);

ALTER TABLE ONLY "${flyway:defaultSchema}".account_identity
    ADD CONSTRAINT account_identity_pkey PRIMARY KEY (id);

ALTER TABLE ONLY "${flyway:defaultSchema}".account
    ADD CONSTRAINT account_pkey PRIMARY KEY (id);

ALTER TABLE ONLY "${flyway:defaultSchema}".account_session
    ADD CONSTRAINT account_session_pkey PRIMARY KEY (id);

ALTER TABLE ONLY "${flyway:defaultSchema}".document_guidance_session
    ADD CONSTRAINT document_guidance_session_account_id_start_key_key UNIQUE (account_id, start_key);

ALTER TABLE ONLY "${flyway:defaultSchema}".document_guidance_session
    ADD CONSTRAINT document_guidance_session_pkey PRIMARY KEY (id);

ALTER TABLE ONLY "${flyway:defaultSchema}".document_search_build
    ADD CONSTRAINT document_search_build_pkey PRIMARY KEY (id);

ALTER TABLE ONLY "${flyway:defaultSchema}".document_search_member
    ADD CONSTRAINT document_search_member_pkey PRIMARY KEY (index_id, chunk_id);

ALTER TABLE ONLY "${flyway:defaultSchema}".document_search_pointer
    ADD CONSTRAINT document_search_pointer_pkey PRIMARY KEY (singleton);

ALTER TABLE ONLY "${flyway:defaultSchema}".guest_session
    ADD CONSTRAINT guest_session_pkey PRIMARY KEY (id);

ALTER TABLE ONLY "${flyway:defaultSchema}".guidance_budget_policy
    ADD CONSTRAINT guidance_budget_policy_pkey PRIMARY KEY (singleton);

ALTER TABLE ONLY "${flyway:defaultSchema}".guidance_call_budget
    ADD CONSTRAINT guidance_call_budget_pkey PRIMARY KEY (id);

ALTER TABLE ONLY "${flyway:defaultSchema}".guidance_call_budget
    ADD CONSTRAINT guidance_call_budget_session_id_slot_key UNIQUE (session_id, slot);

ALTER TABLE ONLY "${flyway:defaultSchema}".document_guidance_session
    ADD CONSTRAINT guidance_daily_unique UNIQUE (account_id, charge_day, daily_slot);

ALTER TABLE ONLY "${flyway:defaultSchema}".managed_official_document
    ADD CONSTRAINT managed_official_document_pkey PRIMARY KEY (registry_id);

ALTER TABLE ONLY "${flyway:defaultSchema}".oauth_login_state
    ADD CONSTRAINT oauth_login_state_pkey PRIMARY KEY (id);

ALTER TABLE ONLY "${flyway:defaultSchema}".official_source_domain
    ADD CONSTRAINT official_source_domain_pkey PRIMARY KEY (domain);

ALTER TABLE ONLY "${flyway:defaultSchema}".public_document_version
    ADD CONSTRAINT public_document_version_pkey PRIMARY KEY (document_id);

ALTER TABLE ONLY "${flyway:defaultSchema}".retired_document_search_index
    ADD CONSTRAINT retired_document_search_index_pkey PRIMARY KEY (id);

ALTER TABLE ONLY "${flyway:defaultSchema}".saved_guidance_report
    ADD CONSTRAINT saved_guidance_report_pkey PRIMARY KEY (id);

ALTER TABLE ONLY "${flyway:defaultSchema}".source_chunk_configuration
    ADD CONSTRAINT source_chunk_configuration_pkey PRIMARY KEY (config_version);

ALTER TABLE ONLY "${flyway:defaultSchema}".source_chunk
    ADD CONSTRAINT source_chunk_pkey PRIMARY KEY (id);

ALTER TABLE ONLY "${flyway:defaultSchema}".source_document
    ADD CONSTRAINT source_document_pkey PRIMARY KEY (id);

ALTER TABLE ONLY "${flyway:defaultSchema}".source_document_usage_review
    ADD CONSTRAINT source_document_usage_review_pkey PRIMARY KEY (id);

ALTER TABLE ONLY "${flyway:defaultSchema}".source_registry
    ADD CONSTRAINT source_registry_pkey PRIMARY KEY (id);

ALTER TABLE ONLY "${flyway:defaultSchema}".source_reviewer_grant
    ADD CONSTRAINT source_reviewer_grant_pkey PRIMARY KEY (account_id);

ALTER TABLE ONLY "${flyway:defaultSchema}".source_text_registration
    ADD CONSTRAINT source_text_registration_pkey PRIMARY KEY (source_document_id);

ALTER TABLE ONLY "${flyway:defaultSchema}".account_identity
    ADD CONSTRAINT uk_account_identity_provider_subject UNIQUE (provider, provider_subject);

ALTER TABLE ONLY "${flyway:defaultSchema}".account_session
    ADD CONSTRAINT uk_account_session_token_hash UNIQUE (token_hash);

ALTER TABLE ONLY "${flyway:defaultSchema}".guest_session
    ADD CONSTRAINT uk_guest_session_token_hash UNIQUE (token_hash);

ALTER TABLE ONLY "${flyway:defaultSchema}".oauth_login_state
    ADD CONSTRAINT uk_oauth_login_state_hash UNIQUE (state_hash);

ALTER TABLE ONLY "${flyway:defaultSchema}".official_source_domain
    ADD CONSTRAINT uk_official_source_domain_organization UNIQUE (domain, organization_name);

ALTER TABLE ONLY "${flyway:defaultSchema}".source_chunk
    ADD CONSTRAINT uk_source_chunk_document_config_sequence UNIQUE (source_document_id, chunk_config_version, sequence);

ALTER TABLE ONLY "${flyway:defaultSchema}".source_chunk
    ADD CONSTRAINT uk_source_chunk_id_document UNIQUE (id, source_document_id);

ALTER TABLE ONLY "${flyway:defaultSchema}".source_document
    ADD CONSTRAINT uk_source_document_id_raw_hash UNIQUE (id, raw_sha256);

ALTER TABLE ONLY "${flyway:defaultSchema}".source_document
    ADD CONSTRAINT uk_source_document_version UNIQUE (source_registry_id, document_version);

ALTER TABLE ONLY "${flyway:defaultSchema}".source_registry
    ADD CONSTRAINT uk_source_registry_canonical_url UNIQUE (canonical_url);

ALTER TABLE ONLY "${flyway:defaultSchema}".source_registry
    ADD CONSTRAINT uk_source_registry_source_key UNIQUE (source_key);

ALTER TABLE ONLY "${flyway:defaultSchema}".source_document_usage_review
    ADD CONSTRAINT uk_usage_review_identity UNIQUE (id, source_document_id, document_version, raw_sha256);

CREATE INDEX document_guidance_expiry ON "${flyway:defaultSchema}".document_guidance_session USING btree (expires_at) WHERE (state <> 'EXPIRED'::text);

CREATE INDEX document_search_keywords ON "${flyway:defaultSchema}".document_search_member USING gin (keywords);

CREATE INDEX guidance_call_sent ON "${flyway:defaultSchema}".guidance_call_budget USING btree (sent_at) WHERE (sent_at IS NOT NULL);

CREATE UNIQUE INDEX guidance_one_current_per_account ON "${flyway:defaultSchema}".document_guidance_session USING btree (account_id) WHERE (state = ANY (ARRAY['INITIAL'::text, 'CHOOSING'::text, 'FOLLOWUP'::text, 'READY'::text]));

CREATE INDEX guidance_payload_expiry ON "${flyway:defaultSchema}".document_guidance_session USING btree (retain_until) WHERE (state <> 'EXPIRED'::text);

CREATE INDEX guidance_pending_deadline ON "${flyway:defaultSchema}".document_guidance_session USING btree (processing_until) WHERE (attempt IS NOT NULL);

CREATE INDEX idx_account_identity_account ON "${flyway:defaultSchema}".account_identity USING btree (account_id);

CREATE INDEX idx_account_session_account ON "${flyway:defaultSchema}".account_session USING btree (account_id);

CREATE INDEX idx_account_session_expiry ON "${flyway:defaultSchema}".account_session USING btree (expires_at);

CREATE INDEX idx_account_status ON "${flyway:defaultSchema}".account USING btree (status);

CREATE INDEX idx_document_usage_review ON "${flyway:defaultSchema}".source_document_usage_review USING btree (source_document_id, decided_at DESC);

CREATE INDEX idx_guest_session_account ON "${flyway:defaultSchema}".guest_session USING btree (account_id);

CREATE INDEX idx_source_chunk_document ON "${flyway:defaultSchema}".source_chunk USING btree (source_document_id, sequence);

CREATE INDEX idx_source_chunk_keyword_search_vector_approved ON "${flyway:defaultSchema}".source_chunk USING gin (keyword_search_vector) WHERE ((review_status)::text = 'APPROVED'::text);

CREATE INDEX idx_source_chunk_review ON "${flyway:defaultSchema}".source_chunk USING btree (review_status);

CREATE INDEX idx_source_document_content_sha256 ON "${flyway:defaultSchema}".source_document USING btree (content_sha256);

CREATE INDEX idx_source_document_status ON "${flyway:defaultSchema}".source_document USING btree (status);

CREATE INDEX saved_guidance_report_owner ON "${flyway:defaultSchema}".saved_guidance_report USING btree (account_id, saved_at DESC, id);

CREATE INDEX source_text_registration_attachment_hash ON "${flyway:defaultSchema}".source_text_registration USING btree (attachment_sha256) WHERE (attachment_sha256 IS NOT NULL);

CREATE UNIQUE INDEX uk_account_identity_primary ON "${flyway:defaultSchema}".account_identity USING btree (account_id) WHERE primary_login;

CREATE UNIQUE INDEX uk_source_document_one_active ON "${flyway:defaultSchema}".source_document USING btree (source_registry_id) WHERE ((status)::text = 'ACTIVE'::text);

CREATE UNIQUE INDEX uk_usage_review_successor ON "${flyway:defaultSchema}".source_document_usage_review USING btree (previous_review_id) WHERE (previous_review_id IS NOT NULL);

CREATE TRIGGER source_text_registration_immutable BEFORE DELETE OR UPDATE ON "${flyway:defaultSchema}".source_text_registration FOR EACH ROW EXECUTE FUNCTION "${flyway:defaultSchema}".prohibit_source_text_registration_mutation();

CREATE TRIGGER source_usage_review_immutable BEFORE DELETE OR UPDATE ON "${flyway:defaultSchema}".source_document_usage_review FOR EACH ROW EXECUTE FUNCTION "${flyway:defaultSchema}".prohibit_source_usage_review_mutation();

ALTER TABLE ONLY "${flyway:defaultSchema}".document_guidance_session
    ADD CONSTRAINT document_guidance_session_account_id_fkey FOREIGN KEY (account_id) REFERENCES "${flyway:defaultSchema}".account(id) ON DELETE CASCADE;

ALTER TABLE ONLY "${flyway:defaultSchema}".document_search_member
    ADD CONSTRAINT document_search_member_chunk_id_fkey FOREIGN KEY (chunk_id) REFERENCES "${flyway:defaultSchema}".source_chunk(id);

ALTER TABLE ONLY "${flyway:defaultSchema}".account_identity
    ADD CONSTRAINT fk_account_identity_account FOREIGN KEY (account_id) REFERENCES "${flyway:defaultSchema}".account(id) ON DELETE CASCADE;

ALTER TABLE ONLY "${flyway:defaultSchema}".account_session
    ADD CONSTRAINT fk_account_session_account FOREIGN KEY (account_id) REFERENCES "${flyway:defaultSchema}".account(id);

ALTER TABLE ONLY "${flyway:defaultSchema}".guest_session
    ADD CONSTRAINT fk_guest_session_account FOREIGN KEY (account_id) REFERENCES "${flyway:defaultSchema}".account(id);

ALTER TABLE ONLY "${flyway:defaultSchema}".source_chunk
    ADD CONSTRAINT fk_source_chunk_configuration FOREIGN KEY (chunk_config_version) REFERENCES "${flyway:defaultSchema}".source_chunk_configuration(config_version) ON DELETE RESTRICT;

ALTER TABLE ONLY "${flyway:defaultSchema}".source_chunk
    ADD CONSTRAINT fk_source_chunk_document FOREIGN KEY (source_document_id) REFERENCES "${flyway:defaultSchema}".source_document(id) ON DELETE RESTRICT;

ALTER TABLE ONLY "${flyway:defaultSchema}".source_document
    ADD CONSTRAINT fk_source_document_registry FOREIGN KEY (source_registry_id) REFERENCES "${flyway:defaultSchema}".source_registry(id) ON DELETE RESTRICT;

ALTER TABLE ONLY "${flyway:defaultSchema}".source_registry
    ADD CONSTRAINT fk_source_registry_official_domain FOREIGN KEY (official_domain, organization_name) REFERENCES "${flyway:defaultSchema}".official_source_domain(domain, organization_name);

ALTER TABLE ONLY "${flyway:defaultSchema}".source_document_usage_review
    ADD CONSTRAINT fk_usage_review_predecessor FOREIGN KEY (previous_review_id, source_document_id, document_version, raw_sha256) REFERENCES "${flyway:defaultSchema}".source_document_usage_review(id, source_document_id, document_version, raw_sha256) ON DELETE RESTRICT;

ALTER TABLE ONLY "${flyway:defaultSchema}".guidance_call_budget
    ADD CONSTRAINT guidance_call_budget_session_id_fkey FOREIGN KEY (session_id) REFERENCES "${flyway:defaultSchema}".document_guidance_session(id) ON DELETE SET NULL;

ALTER TABLE ONLY "${flyway:defaultSchema}".managed_official_document
    ADD CONSTRAINT managed_official_document_blocked_version_fkey FOREIGN KEY (blocked_version) REFERENCES "${flyway:defaultSchema}".source_document(id);

ALTER TABLE ONLY "${flyway:defaultSchema}".managed_official_document
    ADD CONSTRAINT managed_official_document_registry_id_fkey FOREIGN KEY (registry_id) REFERENCES "${flyway:defaultSchema}".source_registry(id);

ALTER TABLE ONLY "${flyway:defaultSchema}".managed_official_document
    ADD CONSTRAINT managed_official_document_standing_review_fkey FOREIGN KEY (standing_review) REFERENCES "${flyway:defaultSchema}".source_document_usage_review(id);

ALTER TABLE ONLY "${flyway:defaultSchema}".public_document_version
    ADD CONSTRAINT public_document_version_document_id_fkey FOREIGN KEY (document_id) REFERENCES "${flyway:defaultSchema}".source_document(id);

ALTER TABLE ONLY "${flyway:defaultSchema}".saved_guidance_report
    ADD CONSTRAINT saved_guidance_report_account_id_fkey FOREIGN KEY (account_id) REFERENCES "${flyway:defaultSchema}".account(id) ON DELETE CASCADE;

ALTER TABLE ONLY "${flyway:defaultSchema}".source_document_usage_review
    ADD CONSTRAINT source_document_usage_review_reviewer_account_id_fkey FOREIGN KEY (reviewer_account_id) REFERENCES "${flyway:defaultSchema}".account(id) ON DELETE RESTRICT;

ALTER TABLE ONLY "${flyway:defaultSchema}".source_document_usage_review
    ADD CONSTRAINT source_document_usage_review_source_document_id_raw_sha256_fkey FOREIGN KEY (source_document_id, raw_sha256) REFERENCES "${flyway:defaultSchema}".source_document(id, raw_sha256) ON DELETE RESTRICT;

ALTER TABLE ONLY "${flyway:defaultSchema}".source_reviewer_grant
    ADD CONSTRAINT source_reviewer_grant_account_id_fkey FOREIGN KEY (account_id) REFERENCES "${flyway:defaultSchema}".account(id) ON DELETE RESTRICT;

ALTER TABLE ONLY "${flyway:defaultSchema}".source_text_registration
    ADD CONSTRAINT source_text_registration_registered_by_fkey FOREIGN KEY (registered_by) REFERENCES "${flyway:defaultSchema}".account(id) ON DELETE RESTRICT;

ALTER TABLE ONLY "${flyway:defaultSchema}".source_text_registration
    ADD CONSTRAINT source_text_registration_source_document_id_fkey FOREIGN KEY (source_document_id) REFERENCES "${flyway:defaultSchema}".source_document(id) ON DELETE RESTRICT;

ALTER TABLE ONLY "${flyway:defaultSchema}".source_text_registration
    ADD CONSTRAINT source_text_registration_usage_review_id_source_document_i_fkey FOREIGN KEY (usage_review_id, source_document_id, document_version, stored_text_sha256) REFERENCES "${flyway:defaultSchema}".source_document_usage_review(id, source_document_id, document_version, raw_sha256) ON DELETE RESTRICT;

INSERT INTO "official_source_domain" ("domain", "organization_name", "enabled") VALUES
('card.kbcard.com','㈜KB국민카드','true'),
('counterscam112.go.kr','경찰청 전기통신금융사기 통합대응단','true'),
('fsc.go.kr','금융위원회','true'),
('img2.kbcard.com','㈜KB국민카드','true'),
('kisa.kr','한국인터넷진흥원','true'),
('korea.kr','대한민국 정책브리핑','true'),
('law.go.kr','국가법령정보센터','true'),
('m.crefia.or.kr','여신금융협회','true'),
('mapps.kbcard.com','㈜KB국민카드','true');

INSERT INTO "source_registry" ("id", "source_key", "organization_name", "official_domain", "canonical_url", "acquisition_type", "enabled", "content_selector") VALUES
('20000000-0000-0000-0000-000000000001','fsc-2026-alert','금융위원회','fsc.go.kr','https://www.fsc.go.kr/no010101/86271','HTML','true',NULL),
('20000000-0000-0000-0000-000000000002','police-response','경찰청 전기통신금융사기 통합대응단','counterscam112.go.kr','https://www.counterscam112.go.kr/board/CONTENT_000000000015.do','HTML','true',NULL),
('20000000-0000-0000-0000-000000000003','police-campaign','경찰청 전기통신금융사기 통합대응단','counterscam112.go.kr','https://www.counterscam112.go.kr/campaign/index.html','HTML','true',NULL),
('20000000-0000-0000-0000-000000000004','police-reporting','경찰청 전기통신금융사기 통합대응단','counterscam112.go.kr','https://www.counterscam112.go.kr/board/CONTENT_000000000010.do','HTML','true',NULL),
('20000000-0000-0000-0000-000000000005','fsc-card','금융위원회','fsc.go.kr','https://www.fsc.go.kr/edu/cardnews?cnId=2361','HTML','true','.photo-list-body'),
('20000000-0000-0000-0000-000000000006','kisa-118','한국인터넷진흥원','kisa.kr','https://www.kisa.kr/118','HTML','true',NULL),
('20000000-0000-0000-0000-000000000007','fsc-personal-info','금융위원회','fsc.go.kr','https://www.fsc.go.kr/edu/cardnews?cnId=1527','HTML','true','.photo-list-body'),
('20000000-0000-0000-0000-000000000101','kb-personal-card-terms-260402','㈜KB국민카드','img2.kbcard.com','https://img2.kbcard.com/obj/contents/download/standardagreement_260402.pdf','PDF','true',NULL),
('20000000-0000-0000-0000-000000000102','kb-unauthorized-compensation-form-260209','㈜KB국민카드','img2.kbcard.com','https://img2.kbcard.com/obj/contents/download/20260209_unauthorize.pdf','PDF','true',NULL),
('20000000-0000-0000-0000-000000000103','crefia-card-loss-compensation-guideline-221021','여신금융협회','m.crefia.or.kr','https://m.crefia.or.kr/common/downloadFile.do?fileName=%EC%B9%B4%EB%93%9C_%EB%B6%84%EC%8B%A4%EF%BF%BD%EB%8F%84%EB%82%9C%EC%82%AC%EA%B3%A0_%EB%B3%B4%EC%83%81%EC%97%90_%EA%B4%80%ED%95%9C_%EB%AA%A8%EB%B2%94%EA%B7%9C%EC%A4%80_%28%EA%B0%9C%EC%A0%95_22.10.21.%29_%5B20221213093939007%5D.hwp&fileType=selfRegulation&keyNum=&date=&pFileEnc=','HWP','true',NULL),
('20000000-0000-0000-0000-000000000104','kb-card-compensation-process','㈜KB국민카드','mapps.kbcard.com','https://mapps.kbcard.com/SVC/DVIEW/HSGMCXCRSCSC0004','HTML','true',NULL),
('20000000-0000-0000-0000-000000000105','kb-card-loss-report-ars','㈜KB국민카드','mapps.kbcard.com','https://mapps.kbcard.com/SVC/DVIEW/HSGMCXCRSCSC0030','HTML','true',NULL),
('20000000-0000-0000-0000-000000000106','kb-card-terms-amendment-260402','㈜KB국민카드','card.kbcard.com','https://card.kbcard.com/CMN/DVIEW/HSEMCXCRSCTC0001?ARTICLE_SERIAL=12107&ROUTE_TYPE=VIEW','HTML','true','.viewCont'),
('47000000-0000-0000-0000-000000000001','fsc-card-use-qa','금융위원회','fsc.go.kr','https://www.fsc.go.kr/po020201/27315','HTML','true',NULL),
('47000000-0000-0000-0000-000000000002','fsc-early-repayment-qa','금융위원회','fsc.go.kr','https://www.fsc.go.kr/po020201/83840','HTML','true',NULL),
('47000000-0000-0000-0000-000000000003','fsc-silsong24-guide','금융위원회','fsc.go.kr','https://www.fsc.go.kr/po010103/87818','HTML','true',NULL),
('47000000-0000-0000-0000-000000000004','law-financial-consumer-protection-19','국가법령정보센터','law.go.kr','https://www.law.go.kr/LSW/lsLinkCommonInfo.do?chrClsCd=010202&lsJoLnkSeq=1031274847','HTML','true',NULL),
('47000000-0000-0000-0000-000000000005','fsc-consumer-complaints','금융위원회','fsc.go.kr','https://www.fsc.go.kr/pa010000','HTML','true',NULL);

INSERT INTO "document_search_pointer" ("singleton", "active_id", "corpus_sha256", "manifest") VALUES
('true',NULL,NULL,NULL);

INSERT INTO "guidance_budget_policy" ("singleton", "daily_nano_usd", "monthly_nano_usd", "concurrent_turns") VALUES
('true','0','0','0');
