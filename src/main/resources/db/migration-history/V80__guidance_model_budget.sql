-- Stop old writers first. Existing verified results remain readable. Give admitted
-- turns and outstanding follow-up offers time to finish under their original policy.
LOCK TABLE document_guidance_session IN ACCESS EXCLUSIVE MODE NOWAIT;
DO $$
BEGIN
    IF EXISTS (SELECT FROM document_guidance_session WHERE processing_until > clock_timestamp()
        OR (state='CHOOSING' AND expires_at > clock_timestamp())) THEN
        RAISE EXCEPTION 'Drain admitted guidance and follow-up offers before budget cutover';
    END IF;
END $$;

-- Zero until the operator approves a policy. The same row serializes admissions across JVMs.
CREATE TABLE guidance_budget_policy (
    singleton boolean PRIMARY KEY CHECK (singleton),
    daily_nano_usd bigint NOT NULL CHECK (daily_nano_usd >= 0),
    monthly_nano_usd bigint NOT NULL CHECK (monthly_nano_usd >= 0),
    concurrent_turns integer NOT NULL CHECK (concurrent_turns >= 0)
);
INSERT INTO guidance_budget_policy VALUES (true, 0, 0, 0);

-- Keep expenditure even if the temporary session or its owner is subsequently deleted.
CREATE TABLE guidance_call_budget (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    session_id uuid REFERENCES document_guidance_session(id) ON DELETE SET NULL,
    slot smallint NOT NULL CHECK (slot BETWEEN 1 AND 4),
    reserved_nano_usd bigint NOT NULL CHECK (reserved_nano_usd > 0),
    sent_at timestamptz,
    finished_at timestamptz,
    input_tokens integer CHECK (input_tokens >= 0),
    cached_tokens integer CHECK (cached_tokens BETWEEN 0 AND input_tokens),
    output_tokens integer CHECK (output_tokens >= 0),
    cost_nano_usd bigint CHECK (cost_nano_usd >= 0),
    UNIQUE (session_id, slot),
    CHECK (finished_at IS NULL OR sent_at IS NOT NULL),
    CHECK ((cost_nano_usd IS NULL AND input_tokens IS NULL AND cached_tokens IS NULL AND output_tokens IS NULL)
        OR (finished_at IS NOT NULL AND cost_nano_usd IS NOT NULL AND input_tokens IS NOT NULL
            AND cached_tokens IS NOT NULL AND output_tokens IS NOT NULL))
);
CREATE INDEX guidance_call_sent ON guidance_call_budget(sent_at) WHERE sent_at IS NOT NULL;

-- Unsent slots cease to reserve money as soon as their session can no longer dispatch them.
CREATE VIEW guidance_reserved_call AS
SELECT b.* FROM guidance_call_budget b JOIN document_guidance_session s ON s.id=b.session_id
WHERE b.sent_at IS NULL AND (
    (s.state='INITIAL' AND s.processing_until>statement_timestamp() AND (b.slot<=2 OR s.expires_at>statement_timestamp()))
    OR (b.slot>2 AND ((s.state='CHOOSING' AND s.expires_at>statement_timestamp())
        OR (s.state='FOLLOWUP' AND s.processing_until>statement_timestamp())))
);
