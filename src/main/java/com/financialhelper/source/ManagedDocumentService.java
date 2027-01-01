package com.financialhelper.source;

import com.financialhelper.common.error.ApiException;
import com.financialhelper.retrieval.DocumentHybridSearch;
import com.financialhelper.retrieval.KureRuntimeClient;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

@Service
@Transactional(propagation=Propagation.NEVER)
public class ManagedDocumentService {
    record Row(UUID id, long revision, boolean enabled, String url, String title, String organization, java.time.LocalDate published, UUID documentId, Integer version,
               OffsetDateTime checkedAt, OffsetDateTime changedAt, UUID reviewId, String decision, String scopes,
               String basisUrl, boolean standing, boolean reactivating, boolean held, boolean retryPaused, boolean wantsPublication, boolean requiresReview, boolean searchable, String operation, String error, String attachmentUrl) {}
    record Review(long revision, UUID documentId, UUID reviewId, String basisUrl, String reason,
                  List<String> scopes, boolean privacyReviewed, boolean thirdPartyReviewed, String decision, Boolean futureVersions) {}
    private final JdbcTemplate db;
    private final TextOnlySourceRegistrationService fetcher;
    private final DocumentChunkRegistrationService registration;
    private final DocumentUsageReviewService rights;
    private final DocumentHybridSearch search;
    private final TransactionTemplate tx;
    private final SourceChunkingProperties chunks;
    private final OfficialDocumentAttachments attachments;
    private final KureRuntimeClient runtime;
    private final String refreshCron;
    private volatile boolean refreshPending;

    // The Seoul service day changes at 03:00, including for a manual check before dawn.
    private static final String SERVICE_DAY =
            "((statement_timestamp() at time zone 'Asia/Seoul') - interval '3 hours')::date";

    ManagedDocumentService(JdbcTemplate db, TextOnlySourceRegistrationService fetcher,
            DocumentChunkRegistrationService registration, DocumentUsageReviewService rights,
            DocumentHybridSearch search, PlatformTransactionManager manager, SourceChunkingProperties chunks, OfficialDocumentAttachments attachments,
            KureRuntimeClient runtime,
            @org.springframework.beans.factory.annotation.Value("${app.managed-documents.check-cron:0 0 3 * * *}") String refreshCron) {
        this.runtime = runtime;
        this.refreshCron = refreshCron;
        this.attachments=attachments;
        this.db=db; this.fetcher=fetcher; this.registration=registration; this.rights=rights;
        this.search=search; this.tx=new TransactionTemplate(manager); this.chunks=chunks;
    }

    public void access() { SourceReviewerService.requireReviewer(db); }

    public List<Row> list(int page, boolean inactive) {
        access();
        if (page<0) throw problem("DOCUMENT_PAGE_INVALID");
        return rows(" where (not r.enabled or m.reactivating)=? order by r.created_at desc,r.id limit 21 offset ?",inactive,20L*page);
    }

    private List<Row> rows(String tail,Object... args) {
        var params=new java.util.ArrayList<Object>();
        params.add(DocumentHtmlText.VERSION+"-"+chunks.configVersion());
        params.add(OfficialDocumentAttachments.POLICY+"-"+chunks.configVersion());
        params.addAll(java.util.Arrays.asList(args));
        return db.query("""
            select r.id,m.revision,r.enabled,r.canonical_url,d.title,d.organization_name,d.published_at,d.id as doc,d.document_version,
                (select t.attachment_url from source_text_registration t where t.source_document_id=d.id) as attachment_url,
                d.last_checked_at,case when d.document_version>1 then d.retrieved_at end as changed,
                u.id as review,u.decision,u.allowed_scope,u.basis_url,m.standing_review=u.id as standing,
                m.reactivating,m.refresh_failures>=3 as retry_paused,m.wants_publication,m.requires_review,
                (d.search_change_hold or m.blocked_version=d.id or d.last_checked_at<=current_timestamp-interval '72 hours') as held,
                exists(select from eligible_document_search_chunk e
                    join document_search_member mem on mem.chunk_id=e.id
                    join document_search_pointer ptr on ptr.active_id=mem.index_id
                    join public_document_version pub on pub.document_id=e.document_id
                    where e.document_id=d.id and e.chunk_config_version in (?,?)) as searchable,
                case when m.started_at<=clock_timestamp()-interval '10 minutes' then null else m.operation end as operation,
                case when m.started_at<=clock_timestamp()-interval '10 minutes' then 'DOCUMENT_PROCESS_INTERRUPTED' else m.error_code end as error
            from managed_official_document m join source_registry r on r.id=m.registry_id
            left join source_document d on d.source_registry_id=r.id and d.status='ACTIVE'
            left join lateral (select u.*,count(*) over() as leaves from source_document_usage_review u
                where u.source_document_id=d.id and u.document_version=d.document_version and u.raw_sha256=d.raw_sha256
                and not exists(select from source_document_usage_review n where n.previous_review_id=u.id)
                ) u on u.leaves=1
            """+tail,(rs,n)->new Row(rs.getObject("id",UUID.class),rs.getLong("revision"),rs.getBoolean("enabled"),
                rs.getString("canonical_url"),rs.getString("title"),rs.getString("organization_name"),rs.getObject("published_at",java.time.LocalDate.class),rs.getObject("doc",UUID.class),rs.getObject("document_version",Integer.class),
                rs.getObject("last_checked_at",OffsetDateTime.class),rs.getObject("changed",OffsetDateTime.class),
                rs.getObject("review",UUID.class),rs.getString("decision"),rs.getString("allowed_scope"),rs.getString("basis_url"),
                rs.getBoolean("standing"),rs.getBoolean("reactivating"),rs.getBoolean("held"),rs.getBoolean("retry_paused"),
                rs.getBoolean("wants_publication"),rs.getBoolean("requires_review"),rs.getBoolean("searchable"),rs.getString("operation"),rs.getString("error"),rs.getString("attachment_url")),params.toArray());
    }

    private enum Collection { REGISTER, MANUAL, SCHEDULED }

    void checkRights(boolean rightsConfirmed,String basisUrl,String reason) {
        access();
        if (!rightsConfirmed) throw problem("DOCUMENT_SERVICE_RIGHTS_REQUIRED");
        rights.validateBasis(basisUrl);
        validateReason(reason);
    }

    void checkNewPolicyUrl(String canonicalUrl) {
        if (Boolean.TRUE.equals(db.queryForObject("""
                select exists(select from managed_official_document m join source_registry r on r.id=m.registry_id
                    where r.canonical_url=? and (not r.enabled or exists(select from source_document d where d.source_registry_id=r.id)))
                """, Boolean.class, canonicalUrl))) throw problem("DOCUMENT_ALREADY_MANAGED");
    }

    void checkPreviewDuplicate(PolicyNewsReview.Preview preview) {
        registration.checkHtmlDuplicate(null, "korea.kr", preview.title(), preview.published(), SourceHashing.sha256(preview.text()));
    }

    public UUID register(String url, boolean rightsConfirmed, String basisUrl, String reason, OfficialDocumentAttachments.Selection attachment) {
        return register(url, rightsConfirmed, basisUrl, reason, attachment, null, null);
    }

    UUID registerReviewed(String url, boolean confirmed, String reviewedBodySha256, String reviewedEditionSha256) {
        access();
        if (!KoreaPolicyNews.allowed(java.net.URI.create(url))) throw problem("DOCUMENT_BOARD_URL_REQUIRED");
        if (reviewedEditionSha256 == null || !reviewedEditionSha256.matches("[0-9a-f]{64}")
                || reviewedBodySha256 == null || !reviewedBodySha256.matches("[0-9a-f]{64}"))
            throw problem("SOURCE_TEXT_REVIEW_REQUIRED");
        checkNewPolicyUrl(url);
        return register(url, confirmed, url, KoreaPolicyNews.TEXT_BASIS, null, reviewedBodySha256, reviewedEditionSha256);
    }

    private UUID register(String url, boolean rightsConfirmed, String basisUrl, String reason,
                  OfficialDocumentAttachments.Selection attachment, String reviewedBodySha256, String reviewedEditionSha256) {
        checkRights(rightsConfirmed,basisUrl,reason);
        var pending=tx.execute(t -> {
            java.net.URI submitted;
            try { submitted=java.net.URI.create(url); }
            catch (IllegalArgumentException | NullPointerException invalid) { throw problem("DOCUMENT_BOARD_URL_REQUIRED"); }
            boolean syndicated=KoreaPolicyNews.allowed(submitted);
            if (syndicated && attachment!=null) throw OfficialDocumentAttachments.invalid();
            var candidate=fetcher.registerCandidate(syndicated ? "korea.kr" : "fsc.go.kr",url);
            var uri=java.net.URI.create(candidate.officialUrl());
            if (!syndicated && !OfficialDocumentAttachments.board(uri))
                throw problem("DOCUMENT_BOARD_URL_REQUIRED");
            String articlePath=uri.getPath().replaceFirst("/$","");
            db.query("select pg_advisory_xact_lock(hashtextextended(?,0))",rs->{},syndicated ? candidate.officialUrl() : articlePath);
            if (!syndicated && Boolean.TRUE.equals(db.queryForObject("""
                    select exists(select from managed_official_document m join source_registry r on r.id=m.registry_id
                        where r.id<>? and r.canonical_url ~ ?)
                    """,Boolean.class,candidate.registryId(),"^https://(www[.])?fsc[.]go[.]kr(:443)?"+articlePath+"/?$")))
                throw problem("DOCUMENT_ALREADY_MANAGED");
            if (candidate.documentId()!=null && !Boolean.TRUE.equals(db.queryForObject("""
                    select exists(select from source_text_registration where source_document_id=? and extraction_version in (?,?))
                    """,Boolean.class,candidate.documentId(),DocumentHtmlText.VERSION,OfficialDocumentAttachments.POLICY)))
                throw problem("SOURCE_TEXT_LEGACY_VERSION_REVIEW_REQUIRED");
            db.update("insert into managed_official_document(registry_id) values(?) on conflict do nothing",candidate.registryId());
            var row=rows(" where m.registry_id=? for update of m,r",candidate.registryId()).getFirst();
            if (!row.enabled() || row.reactivating() || row.documentId()!=null)
                throw problem("DOCUMENT_ALREADY_MANAGED");
            return row;
        });
        var permission=new DocumentChunkRegistrationService.Permission(basisUrl,reason,true,true,true,reviewedBodySha256,reviewedEditionSha256);
        collect(pending.id(),pending.revision(),permission,Collection.REGISTER,attachment);
        return pending.id();
    }

    private Row lock(UUID id,long revision) {
        var rows=rows(" where m.registry_id=? and m.revision=? for update of m,r",id,revision);
        if (rows.size()!=1 || !rows.getFirst().enabled()) throw problem("DOCUMENT_STATE_CHANGED");
        return rows.getFirst();
    }

    private Row begin(UUID id,long revision,String operation,boolean scheduled) {
        return tx.execute(t -> {
            var row=lock(id,revision);
            if (row.operation()!=null) throw problem("DOCUMENT_BUSY");
            int claimed=db.update("""
                    update managed_official_document set revision=revision+1,operation=?,started_at=clock_timestamp(),
                    last_attempt_day=case when ?='COLLECT' then %s else last_attempt_day end,
                    error_code=null
                    where registry_id=? and (not ? or (not reactivating and refresh_failures<3
                    and (last_attempt_day is distinct from %s or
                         (operation='COLLECT' and started_at<=clock_timestamp()-interval '10 minutes'))))
                    """.formatted(SERVICE_DAY,SERVICE_DAY),operation,operation,id,scheduled);
            if (claimed!=1) throw problem("DOCUMENT_BUSY");
            return row;
        });
    }

    private Row guard(UUID id,long revision,String operation) {
        var row=lock(id,revision);
        if (!operation.equals(row.operation())) throw problem("DOCUMENT_STATE_CHANGED");
        return row;
    }

    private void finish(UUID id,long revision,String error) {
        db.update("update managed_official_document set operation=null,started_at=null,error_code=?,"
                +"refresh_failures=case when ? then 0 else refresh_failures+1 end where registry_id=? and revision=?",error,error==null,id,revision);
    }

    public void collect(UUID id,long revision,DocumentChunkRegistrationService.Permission permission) {
        collect(id,revision,permission,null);
    }

    public void collect(UUID id,long revision,DocumentChunkRegistrationService.Permission permission, OfficialDocumentAttachments.Selection attachment) {
        access();
        if (permission==null || !permission.storageAndExtractionApproved() || !permission.privacyReviewed() || !permission.thirdPartyReviewed())
            throw problem("SOURCE_TEXT_REVIEW_REQUIRED");
        rights.validateBasis(permission.basisUrl());
        validateReason(permission.reason());
        collect(id,revision,permission,Collection.MANUAL,attachment);
    }

    private static void validateReason(String reason) {
        if (reason==null || reason.isBlank() || reason.length()>1000) throw problem("SOURCE_USAGE_DECISION_INVALID");
    }

    @org.springframework.context.event.EventListener(org.springframework.boot.context.event.ApplicationReadyEvent.class)
    public void requestStartupRefresh() {
        refreshPending = true;
    }

    @org.springframework.scheduling.annotation.Scheduled(fixedDelay=60000,initialDelay=1000)
    public void catchUp() {
        if (refreshPending && !"-".equals(refreshCron)) checkDaily();
    }

    @org.springframework.scheduling.annotation.Scheduled(cron="${app.managed-documents.check-cron:0 0 3 * * *}",zone="Asia/Seoul")
    public void checkDaily() {
        refreshPending = true;
        var due=rows("""
                 where r.enabled and not m.reactivating and d.id is not null and u.decision='ALLOWED'
                 and m.refresh_failures<3 and (
                     coalesce(m.last_attempt_day, ((d.last_checked_at at time zone 'Asia/Seoul') - interval '3 hours')::date)
                         is distinct from %s or m.operation='COLLECT')
                 order by r.id
                """.formatted(SERVICE_DAY));
        if (!due.isEmpty() && !runtime.metadata().dependenciesAvailable()) return;
        boolean busy = false;
        for (var row:due) {
            if (row.operation()!=null) {
                busy = true;
                continue;
            }
            try { collect(row.id(),row.revision(),null,Collection.SCHEDULED,null); }
            catch (RuntimeException failure) {
                busy = true; // Re-read the lease next tick if a competing operation won before the claim.
                org.slf4j.LoggerFactory.getLogger(getClass()).warn("Managed document refresh deferred for {}",row.id());
            }
        }
        refreshPending = busy;
    }

    private UUID approver(UUID review) {
        var users=db.queryForList("""
                select u.reviewer_account_id from source_document_usage_review u
                join source_reviewer_grant g on g.account_id=u.reviewer_account_id and g.revoked_at is null
                join account a on a.id=g.account_id and a.status='ACTIVE'
                where u.id=? and u.decision='ALLOWED' and u.privacy_reviewed and u.third_party_reviewed
                and not exists(select from source_document_usage_review n where n.previous_review_id=u.id)
                """,UUID.class,review);
        if (users.size()!=1) throw problem("SOURCE_USAGE_REVIEW_REQUIRED");
        return users.getFirst();
    }

    private void collect(UUID id,long revision,DocumentChunkRegistrationService.Permission submitted,Collection mode, OfficialDocumentAttachments.Selection selected) {
        boolean scheduled=mode==Collection.SCHEDULED;
        boolean initial=mode==Collection.REGISTER;
        var row=begin(id,revision,"COLLECT",scheduled);
        long lease=revision+1;
        try {
            if (initial && row.documentId()!=null) throw problem("DOCUMENT_ALREADY_MANAGED");
            var scopes=row.scopes()==null ? List.<String>of() : List.of(row.scopes().split(","));
            if (row.documentId()!=null && (!"ALLOWED".equals(row.decision()) || !scopes.containsAll(List.of("STORE","EXTRACT","REVIEW"))))
                throw problem("SOURCE_USAGE_REVIEW_REQUIRED");
            java.util.function.Supplier<UUID> actor=scheduled ? () -> approver(row.reviewId()) : () -> SourceReviewerService.requireReviewer(db);
            actor.get();
            var permission=scheduled ? new DocumentChunkRegistrationService.Permission(row.basisUrl(),
                    "등록 URL의 후속 판본에 확인된 이용 범위 적용",true,true,true) : submitted;
            var fetched=fetcher.fetchCandidate(id);
            var prior=db.query("select attachment_url,attachment_sha256 from source_text_registration where source_document_id=? and attachment_url is not null",
                    (rs,n)->new OfficialDocumentAttachments.Selection(rs.getString(1),rs.getString(2)),row.documentId());
            if (selected!=null && (selected.sha256()==null || !selected.sha256().matches("[a-f0-9]{64}") ||
                    (!initial && row.documentId()!=null && prior.isEmpty()))) throw OfficialDocumentAttachments.invalid();
            var target=selected!=null ? selected : prior.stream().findFirst().orElse(null);
            var pdf=target==null ? null : attachments.read(OfficialDocumentAttachments.links(java.net.URI.create(row.url()),fetched.html()),target.url(),target.sha256());
            boolean carry=pdf==null && row.standing() && row.basisUrl().equals(permission.basisUrl());
            Runnable check=() -> {
                var current=guard(id,lease,"COLLECT");
                if (initial && current.documentId()!=null) throw problem("DOCUMENT_STATE_CHANGED");
                if (row.reviewId()!=null && !java.util.Objects.equals(row.reviewId(),current.reviewId()))
                    throw problem("SOURCE_USAGE_STALE_DECISION");
            };
            var approvedScopes=initial ? List.of("STORE","EXTRACT","REVIEW","SEARCH","EXCERPT","EXTERNAL_AI")
                    : carry ? scopes : List.of("STORE","EXTRACT","REVIEW");
            var verified=registration.registerManaged(fetched,permission,row.documentId(),check,actor,
                    approvedScopes,() -> {
                        tx.executeWithoutResult(t -> {
                            check.run();
                            db.update("update managed_official_document set blocked_version=? where registry_id=?",row.documentId(),id);
                        });
                        if (scheduled && !carry) throw problem("DOCUMENT_CHANGED_RIGHTS_REQUIRED");
                    },newReview -> db.update("update managed_official_document set standing_review=?, wants_publication=wants_publication or ? where registry_id=?",carry?newReview:null,initial,id),pdf);
            var current=tx.execute(t -> {
                var guarded=guard(id,lease,"COLLECT");
                if (!verified.documentId().equals(guarded.documentId())) throw problem("DOCUMENT_STATE_CHANGED");
                db.update("update source_document set search_change_hold=false where id=? and search_change_hold",verified.documentId());
                db.update("update managed_official_document set blocked_version=null where registry_id=?",id);
                return lock(id,lease);
            });
            if (current.wantsPublication() && !current.reactivating() && !current.searchable()
                    && List.of(current.scopes().split(",")).contains("SEARCH"))
                publishCurrent(current,lease,"COLLECT",scheduled);
            else finish(id,lease,null);
        } catch (RuntimeException failure) {
            String code=failure instanceof ApiException a ? a.getCode() :
                    failure instanceof SourceIngestionException s ? s.getCode() :
                    failure instanceof DocumentChunkRegistrationService.UnsupportedStructure ? "DOCUMENT_STRUCTURE_UNSUPPORTED" : "DOCUMENT_COLLECTION_FAILED";
            tx.executeWithoutResult(t -> {
                if (row.documentId()!=null && !isTemporaryFetchFailure(failure,code))
                    db.update("update managed_official_document set blocked_version=? where registry_id=? and revision=?",row.documentId(),id,lease);
                finish(id,lease,code);
                if (code.equals("DOCUMENT_CHANGED_RIGHTS_REQUIRED") || code.equals("DOCUMENT_STRUCTURE_UNSUPPORTED")
                        || code.equals("DOCUMENT_ATTACHMENT_REVIEW_REQUIRED") || code.equals("DOCUMENT_SYNDICATION_REVIEW_REQUIRED"))
                    db.update("update managed_official_document set refresh_failures=3 where registry_id=? and revision=?",id,lease);
            });
            throw problem(code);
        }
    }

    private static boolean isTemporaryFetchFailure(RuntimeException failure,String code) {
        if (failure instanceof SourceIngestionException fetch && fetch.getHttpStatus()!=null) {
            int status=fetch.getHttpStatus();
            return status==408 || status==429 || status>=500 && status<=599;
        }
        return switch (code) {
            case "SOURCE_REQUEST_TIMEOUT", "SOURCE_REQUEST_FAILED", "SOURCE_HTTP_ERROR",
                 "SOURCE_EMPTY_RESPONSE", "SOURCE_ERROR_PAGE" -> true;
            default -> false;
        };
    }

    public void review(UUID id,Review input) {
        access();
        tx.executeWithoutResult(t -> {
            var row=lock(id,input.revision());
            if (row.documentId()==null || !row.documentId().equals(input.documentId())
                    || !java.util.Objects.equals(row.reviewId(),input.reviewId())) throw problem("DOCUMENT_STATE_CHANGED");
            String raw=db.queryForObject("select raw_sha256 from source_document where id=?",String.class,row.documentId());
            var grant=rights.decideUsage(row.documentId(),raw,row.version(),input.basisUrl(),input.scopes(),input.privacyReviewed(),
                    input.thirdPartyReviewed(),input.decision(),input.reason(),input.reviewId());
            db.update("""
                    update managed_official_document set revision=revision+1,operation=null,started_at=null,error_code=null,
                    refresh_failures=0,standing_review=?,requires_review=? where registry_id=?
                    """,row.attachmentUrl()==null && "ALLOWED".equals(input.decision()) && Boolean.TRUE.equals(input.futureVersions()) ? grant.id():null,
                    !"ALLOWED".equals(input.decision()),id);
        });
    }

    public void publish(UUID id,long revision) {
        access();
        var row=begin(id,revision,"PUBLISH",false);
        try {
            publishCurrent(row,revision+1,"PUBLISH",false);
        } catch(RuntimeException failure) {
            String code=failure instanceof ApiException a ? a.getCode() : "DOCUMENT_PUBLICATION_FAILED";
            finish(id,revision+1,code);
            throw problem(code);
        }
    }

    private void publishCurrent(Row row,long lease,String operation,boolean scheduled) {
        if (row.documentId()==null || row.held() || row.requiresReview() || !"ALLOWED".equals(row.decision())
                || !List.of(row.scopes().split(",")).contains("SEARCH")) throw problem("DOCUMENT_SEARCH_RIGHT_REQUIRED");
        if (operation.equals("PUBLISH"))
            db.update("update managed_official_document set wants_publication=true where registry_id=? and revision=?",row.id(),lease);
        Runnable authorize=() -> {
            if (scheduled) approver(row.reviewId()); else access();
        };
        search.rebuildManaged(row.id(),lease,row.documentId(),row.reviewId(),authorize,() -> guard(row.id(),lease,operation),() -> {
            int count=db.update("""
                    insert into public_document_version(document_id)
                    select distinct e.document_id from buildable_document_search_chunk e
                    join document_search_member m on m.chunk_id=e.id join document_search_pointer p on p.active_id=m.index_id
                    where e.document_id=? and e.usage_id=? and e.chunk_config_version in (?,?)
                    on conflict(document_id) do update set document_id=excluded.document_id
                    """,row.documentId(),row.reviewId(),DocumentHtmlText.VERSION+"-"+chunks.configVersion(),OfficialDocumentAttachments.POLICY+"-"+chunks.configVersion());
            if(count!=1) throw problem("DOCUMENT_STATE_CHANGED");
            db.update("update managed_official_document set reactivating=false where registry_id=?",row.id());
            finish(row.id(),lease,null);
        });
    }

    public void reactivate(UUID id,long revision) {
        access();
        tx.executeWithoutResult(t -> {
            var rows=rows(" where m.registry_id=? and m.revision=? for update of m,r",id,revision);
            if (rows.size()!=1 || rows.getFirst().enabled()) throw problem("DOCUMENT_STATE_CHANGED");
            db.update("update source_registry set enabled=true,updated_at=clock_timestamp() where id=?",id);
            db.update("""
                    update managed_official_document set revision=revision+1,reactivating=true,requires_review=true,
                    standing_review=null,wants_publication=false,blocked_version=?,refresh_failures=0,error_code=null where registry_id=?
                    """,rows.getFirst().documentId(),id);
        });
    }

    public void disable(UUID id,long revision) {
        access();
        tx.executeWithoutResult(t -> {
            lock(id,revision);
            db.update("update source_registry set enabled=false,updated_at=clock_timestamp() where id=?",id);
            db.update("update managed_official_document set revision=revision+1,reactivating=false,operation=null,started_at=null,error_code=null where registry_id=?",id);
        });
    }

    private static SourceReviewException problem(String code) { return new SourceReviewException(HttpStatus.CONFLICT,code); }
}
