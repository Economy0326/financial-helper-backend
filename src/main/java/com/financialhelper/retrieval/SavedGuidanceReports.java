package com.financialhelper.retrieval;

import com.financialhelper.account.AccountAuthenticationException;
import com.financialhelper.account.AccountSessionService;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

@Service
class SavedGuidanceReports {
    record Summary(UUID id, String question, OffsetDateTime savedAt) {}
    record Report(Summary summary, FinancialGuidance.Guide guide) {}
    private final JdbcTemplate db;
    private final AccountSessionService accounts;
    private final JsonMapper json;
    private final PublicDocumentCatalog catalog;

    SavedGuidanceReports(JdbcTemplate db, AccountSessionService accounts, JsonMapper json, PublicDocumentCatalog catalog) {
        this.db = db;
        this.accounts = accounts;
        this.json = json;
        this.catalog = catalog;
    }

    @Transactional
    public UUID save(UUID id) {
        UUID owner = owner();
        var rows = db.query("""
                select question, state, retain_until > clock_timestamp() as available,
                       coalesce(final_verified, verified)::text as payload
                from document_guidance_session where id=? and account_id=? for update
                """, (rs,n) -> new ObjectSnapshot(rs.getString("question"), rs.getString("state"),
                rs.getBoolean("available"), rs.getString("payload")), id, owner);
        // Replays remain idempotent after the transient result has expired.
        if (Boolean.TRUE.equals(db.queryForObject(
                "select exists(select from saved_guidance_report where id=? and account_id=?)", Boolean.class, id, owner))) return id;
        var row = rows.stream().findFirst().orElseThrow(SavedGuidanceReports::missing);
        if (!row.available() || "EXPIRED".equals(row.state()))
            throw new GuidanceApiException(HttpStatus.GONE,"GUIDANCE_EXPIRED","종료됐거나 만료된 상담입니다.");
        if (!"READY".equals(row.state()) || row.payload()==null) throw unavailable();
        var verified = json.readValue(row.payload(), GuidanceTurn.Verified.class);
        if (!catalog.current(verified.basis())) throw unavailable();
        db.update("""
                insert into saved_guidance_report(id,account_id,question,guide,basis) values(?,?,?,?::jsonb,?::jsonb)
                """, id, owner, row.question(), json.writeValueAsString(verified.draft().guide()), json.writeValueAsString(verified.basis()));
        int closed=db.update(GuidanceRetention.CLOSE+" where id=? and account_id=? and state='READY' and retain_until>clock_timestamp()",id,owner);
        if (closed!=1) throw new GuidanceApiException(HttpStatus.GONE,"GUIDANCE_EXPIRED","임시 상담이 만료되었습니다.");
        return id;
    }

    private record ObjectSnapshot(String question, String state, boolean available, String payload) {}

    public List<Summary> list(int page) {
        if (page<0) throw GuidanceApiException.invalid();
        return db.query("""
                select id,question,saved_at from saved_guidance_report where account_id=?
                order by saved_at desc,id limit 11 offset ?
                """, (rs,n) -> new Summary(rs.getObject(1,UUID.class), rs.getString(2), rs.getObject(3,OffsetDateTime.class)), owner(), page*10L);
    }

    // Use the historical version's publication and permissions. Active search generation and
    // document supersession only control new consultations. A missing or superseded grant fails closed.
    @Transactional(readOnly=true, isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public Report read(UUID id) {
        var rows = db.query("""
                select r.question, r.saved_at, case when not exists (
                    select from jsonb_to_recordset(r.basis) as b(chunk uuid,permission uuid)
                    where not exists (
                        select from source_chunk c
                        join source_document d on d.id=c.source_document_id
                        join source_registry s on s.id=d.source_registry_id and s.enabled and s.canonical_url=d.canonical_url
                        join official_source_domain dom on dom.domain=s.official_domain and dom.enabled and dom.domain=d.official_domain
                        join public_document_version p on p.document_id=d.id
                        join source_document_usage_review u on u.source_document_id=d.id and u.document_version=d.document_version
                             and u.raw_sha256=d.raw_sha256
                        where c.id=b.chunk and u.id=b.permission and u.decision='ALLOWED'
                          and u.privacy_reviewed and u.third_party_reviewed and c.review_status not in ('REVOKED','REJECTED')
                          and string_to_array(u.allowed_scope,',') @> array['STORE','EXCERPT']
                          and not exists (select from source_document_usage_review n where n.previous_review_id=u.id)
                          and not exists (select from source_document_usage_review other where other.source_document_id=d.id
                              and other.document_version=d.document_version and other.raw_sha256=d.raw_sha256 and other.id<>u.id
                              and not exists (select from source_document_usage_review n where n.previous_review_id=other.id))
                    )
                ) then r.guide::text end as guide from saved_guidance_report r where r.id=? and r.account_id=?
                """, (rs,n) -> {
            String guide = rs.getString("guide");
            if (guide==null) throw unavailable();
            return new Report(new Summary(id, rs.getString("question"), rs.getObject("saved_at",OffsetDateTime.class)),
                    json.readValue(guide, FinancialGuidance.Guide.class));
        }, id, owner());
        var report = rows.stream().findFirst().orElseThrow(SavedGuidanceReports::missing);
        return new Report(report.summary(), catalog.withPublicationDetails(report.guide()));
    }

    public void delete(UUID id) {
        if (db.update("delete from saved_guidance_report where id=? and account_id=?", id, owner())==0) throw missing();
    }

    private UUID owner() { return accounts.currentAccountId().orElseThrow(AccountAuthenticationException::required); }
    private static GuidanceApiException missing() {
        return new GuidanceApiException(HttpStatus.NOT_FOUND,"REPORT_NOT_FOUND","안내문을 찾을 수 없습니다.");
    }
    private static GuidanceApiException unavailable() {
        return new GuidanceApiException(HttpStatus.CONFLICT,"REPORT_UNAVAILABLE","공개 가능한 검증 결과를 확인할 수 없습니다.");
    }
}
