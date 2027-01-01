# Production deployment preparation

This runbook describes the proposed deployment of official-document search and
financial guidance. Deployment and external AI activation require separate approval.

## Topology

```text
Vercel Next.js
  -> Render Web Service (Spring Boot, Singapore)
       -> Render Postgres (Singapore, private connection)
       -> Render Private Service (KURE-v2, Singapore)
       -> OpenAI API
       -> Korean Law Open API
```

The KURE service is separate from the JVM. The measured local KURE peak was
about 755 MiB, so `1c-2g` is the initial Render candidate. This is a plan
candidate, not a purchase decision.

## Render preparation

`render.yaml` is a preparation-only Blueprint. Review every plan and every
`sync: false` value in the Render dashboard before syncing it. The Blueprint
uses Singapore for all Render services/datastores and attaches a 1 GB disk to
the KURE service at `/var/lib/kure`.

Keep the model cache and the document indexes on the mounted KURE disk.
Publish eligible documents through the managed-document workflow. On an existing
installation, the active index on disk must match the restored database.
Use these private runtime endpoints to diagnose the index identified by
`document_search_pointer.active_id`:

```text
GET /v1/runtime
GET /v1/generations/{generationUuid}/readiness
```

Backend readiness checks the active UUID, corpus hash, full manifest, member
count and runtime configuration, then rechecks the active UUID. With KURE
enabled, an empty pointer yields HTTP 503 with `dependencies.kure` set to
`NO_ACTIVE_GENERATION`. Publish the first eligible index before expecting
search readiness. For an artifact mismatch, check the disk and database pair.

The Backend image binds Spring Boot to Render's `PORT` (default 10000) and
exposes `/health` for liveness and `/health/readiness` for the web-service
HTTP health check. Flyway runs through the normal application startup path;
`ddl-auto` remains disabled in the production profile.

`DB_URL` must be entered as a JDBC URL even when it is derived from Render's
internal Postgres connection details, for example
`jdbc:postgresql://<internal-host>:5432/<database>`.

## Vercel preparation

Next.js deploys without a custom adapter. Create a Vercel project from the
frontend repository and set only this public variable:

```text
NEXT_PUBLIC_API_BASE_URL=https://<api-domain>/api/v1
```

Use Preview and Production values separately. No OpenAI, LAW_OC, OAuth
secret, database, or KURE variable belongs in `NEXT_PUBLIC_*`.

## OAuth and browser security

After the final API and app domains are chosen, register these exact callback
forms with Kakao and Naver:

```text
https://<api-domain>/api/v1/auth/kakao/callback
https://<api-domain>/api/v1/auth/naver/callback
```

Set the corresponding frontend success URIs to
`https://<app-domain>/account`. Keep `Secure`, `HttpOnly`, CSRF, and the
single explicit `FRONTEND_ORIGIN` allowlist enabled. The recommended
`app.<domain>` and `api.<domain>` arrangement keeps the cookies same-site;
using unrelated provider domains requires a deliberate SameSite/CORS review.

## Deployment smoke checks

Do not call the system production-ready until the deployed smoke covers:

1. backend `/health` and `/health/readiness`;
2. KURE runtime metadata and generation readiness;
3. Postgres/Flyway connectivity;
4. session bootstrap and CSRF first mutation;
5. Kakao and Naver callback/session/logout;
6. guest official-document search, source links and excerpt permissions;
7. authenticated guidance, optional follow-up and retrieval of a saved guide
   by its owner. Run model-backed checks only within a separately approved evaluation.

This file records preparation only. It does not claim a cloud deployment.
