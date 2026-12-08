-- Apply as one Flyway transaction after V76 has carried forward document search holds.
SET LOCAL search_path TO "${flyway:defaultSchema}", pg_catalog;

DROP TABLE
    account_ai_usage,
    account_consultation_start,
    active_retrieval_generation,
    case_understanding,
    consultation_report,
    consultation_summary,
    document_ai_explanation_attempt,
    document_change_observation,
    document_claim_faq_evidence,
    document_claim_snapshot_item,
    emergency_history,
    emergency_scenario,
    emergency_selection,
    follow_up_question,
    information_report,
    local_demo_consultation_cleanup_audit,
    local_demo_consultation_quota_audit,
    local_demo_consultation_quota_override,
    mixed_generation_build_attempt,
    report_change_read,
    retrieval_generation_claim_review,
    retrieval_search_context,
    source_applicability_chunk,
    source_chunk_indexing,
    source_claim_version_comparison,
    source_document_claim_relation
    RESTRICT;

DROP TABLE
    analysis_evidence_snapshot,
    document_claim_faq,
    document_claim_report,
    reviewed_claim_change
    RESTRICT;

DROP TABLE
    analysis_job,
    document_claim_snapshot,
    financial_action_plan,
    source_document_claim
    RESTRICT;

DROP TABLE
    confirmed_case_snapshot,
    procedure_version,
    retrieval_generation
    RESTRICT;

DROP TABLE
    consultation
    RESTRICT;

-- These two review tables have reciprocal foreign keys.
DROP TABLE
    source_applicability_review,
    source_review_decision_audit
    RESTRICT;

DROP FUNCTION increment_active_generation_revision() RESTRICT;
DROP FUNCTION protect_reviewed_claim_change() RESTRICT;
