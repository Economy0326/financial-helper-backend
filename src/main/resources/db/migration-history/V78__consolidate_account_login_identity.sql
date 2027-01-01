-- Stop V77 writers before cutover. Flyway runs the guards, backfill and column removal in one transaction.
SET LOCAL search_path TO "${flyway:defaultSchema}", pg_catalog;
LOCK TABLE account, account_identity IN ACCESS EXCLUSIVE MODE NOWAIT;

DO $guard$
BEGIN
    IF EXISTS (SELECT FROM account WHERE provider NOT IN ('KAKAO', 'NAVER') OR provider_subject !~ '[^[:space:]]')
        OR EXISTS (SELECT FROM account_identity WHERE provider NOT IN ('KAKAO', 'NAVER') OR provider_subject !~ '[^[:space:]]') THEN
        RAISE EXCEPTION 'Unsupported or empty login key' USING ERRCODE = 'P7701';
    END IF;
    IF EXISTS (SELECT FROM account a JOIN account_identity i USING (provider, provider_subject)
               WHERE i.account_id <> a.id) THEN
        RAISE EXCEPTION 'Login key belongs to another account' USING ERRCODE = 'P7702';
    END IF;
    IF EXISTS (
        SELECT FROM account a
        WHERE EXISTS (SELECT FROM account_identity i WHERE i.account_id = a.id)
          AND NOT EXISTS (SELECT FROM account_identity i WHERE i.account_id = a.id
                          AND (i.provider, i.provider_subject) = (a.provider, a.provider_subject))
    ) THEN
        RAISE EXCEPTION 'Cannot identify the existing primary login' USING ERRCODE = 'P7703';
    END IF;
END $guard$;

ALTER TABLE account_identity ADD COLUMN primary_login boolean NOT NULL DEFAULT false;

-- Only accounts that never received an identity need a new row. Preserve existing identity timestamps.
INSERT INTO account_identity (id, account_id, provider, provider_subject, created_at, last_seen_at)
SELECT gen_random_uuid(), a.id, a.provider, a.provider_subject, a.created_at, a.updated_at
FROM account a
WHERE NOT EXISTS (SELECT FROM account_identity i WHERE i.account_id = a.id);

UPDATE account_identity i SET primary_login = true
FROM account a
WHERE i.account_id = a.id AND (i.provider, i.provider_subject) = (a.provider, a.provider_subject);

CREATE UNIQUE INDEX uk_account_identity_primary ON account_identity (account_id) WHERE primary_login;

DO $guard$
BEGIN
    IF EXISTS (SELECT FROM account a WHERE NOT EXISTS (
        SELECT FROM account_identity i WHERE i.account_id = a.id AND i.primary_login
    )) THEN
        RAISE EXCEPTION 'Missing primary login' USING ERRCODE = 'P7704';
    END IF;
END $guard$;

ALTER TABLE account DROP COLUMN provider RESTRICT, DROP COLUMN provider_subject RESTRICT;
