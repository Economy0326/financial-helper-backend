package com.financialhelper.source;

import com.financialhelper.common.error.ApiException;
import com.financialhelper.retrieval.DocumentHybridSearch;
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
    record Row(UUID id, long revision, boolean enabled, String url, String title, UUID documentId, Integer version,
               OffsetDateTime checkedAt, OffsetDateTime changedAt, UUID reviewId, String decision, String scopes,
               String basisUrl, boolean searchable, String operation, String error) {}
    record Review(long revision, UUID documentId, UUID reviewId, String basisUrl, String reason,
                  List<String> scopes, boolean privacyReviewed, boolean thirdPartyReviewed, String decision) {}
    private final JdbcTemplate db;
    private final TextOnlySourceRegistrationService fetcher;
    private final DocumentChunkRegistrationService registration;
    private final DocumentUsageReviewService rights;
    private final DocumentHybridSearch search;
    private final TransactionTemplate tx;
    private final SourceChunkingProperties chunks;

    ManagedDocumentService(JdbcTemplate db, TextOnlySourceRegistrationService fetcher,
            DocumentChunkRegistrationService registration, DocumentUsageReviewService rights,
            DocumentHybridSearch search, PlatformTransactionManager manager, SourceChunkingProperties chunks) {
        this.db=db; this.fetcher=fetcher; this.registration=registration; this.rights=rights;
        this.search=search; this.tx=new TransactionTemplate(manager); this.chunks=chunks;
    }

    public void access() { SourceReviewerService.requireReviewer(db); }

    public List<Row> list(int page) {
        access();
        if (page<0) throw problem("DOCUMENT_PAGE_INVALID");
        return rows(" order by r.created_at desc,r.id limit 21 offset ?",20L*page);
    }

    private List<Row> rows(String tail,Object... args) {
        var params=new java.util.ArrayList<Object>();
        params.add(DocumentHtmlText.VERSION+"-"+chunks.configVersion());
        params.addAll(java.util.Arrays.asList(args));
        return db.query("""
            select r.id,m.revision,r.enabled,r.canonical_url,d.title,d.id as doc,d.document_version,
                d.last_checked_at,case when d.document_version>1 then d.retrieved_at end as changed,
                u.id as review,u.decision,u.allowed_scope,u.basis_url,
                exists(select from eligible_document_search_chunk e
                    join document_search_member mem on mem.chunk_id=e.id
                    join document_search_pointer ptr on ptr.active_id=mem.index_id
                    join public_document_version pub on pub.document_id=e.document_id
                    where e.document_id=d.id and e.chunk_config_version=?) as searchable,
                case when m.started_at<=clock_timestamp()-interval '10 minutes' then null else m.operation end as operation,
                case when m.started_at<=clock_timestamp()-interval '10 minutes' then 'DOCUMENT_PROCESS_INTERRUPTED' else m.error_code end as error
            from managed_official_document m join source_registry r on r.id=m.registry_id
            left join source_document d on d.source_registry_id=r.id and d.status='ACTIVE'
            left join lateral (select u.*,count(*) over() as leaves from source_document_usage_review u
                where u.source_document_id=d.id and u.document_version=d.document_version and u.raw_sha256=d.raw_sha256
                and not exists(select from source_document_usage_review n where n.previous_review_id=u.id)
                ) u on u.leaves=1
            """+tail,(rs,n)->new Row(rs.getObject("id",UUID.class),rs.getLong("revision"),rs.getBoolean("enabled"),
                rs.getString("canonical_url"),rs.getString("title"),rs.getObject("doc",UUID.class),rs.getObject("document_version",Integer.class),
                rs.getObject("last_checked_at",OffsetDateTime.class),rs.getObject("changed",OffsetDateTime.class),
                rs.getObject("review",UUID.class),rs.getString("decision"),rs.getString("allowed_scope"),rs.getString("basis_url"),
                rs.getBoolean("searchable"),rs.getString("operation"),rs.getString("error")),params.toArray());
    }

    public UUID candidate(String url) {
        access();
        return tx.execute(t -> {
            var candidate=fetcher.registerCandidate("fsc.go.kr",url);
            var uri=java.net.URI.create(candidate.officialUrl());
            if (!uri.getRawPath().matches("/no010101/[0-9]+/?") || uri.getRawQuery()!=null)
                throw problem("DOCUMENT_BOARD_URL_REQUIRED");
            if (candidate.documentId()!=null && !Boolean.TRUE.equals(db.queryForObject("""
                    select exists(select from source_text_registration where source_document_id=? and extraction_version=?)
                    """,Boolean.class,candidate.documentId(),DocumentHtmlText.VERSION)))
                throw problem("SOURCE_TEXT_LEGACY_VERSION_REVIEW_REQUIRED");
            db.update("insert into managed_official_document(registry_id) values(?) on conflict do nothing",candidate.registryId());
            return candidate.registryId();
        });
    }

    private Row lock(UUID id,long revision) {
        access();
        var rows=rows(" where m.registry_id=? and m.revision=? for update of m,r",id,revision);
        if (rows.size()!=1 || !rows.getFirst().enabled()) throw problem("DOCUMENT_STATE_CHANGED");
        return rows.getFirst();
    }

    private Row begin(UUID id,long revision,String operation) {
        return tx.execute(t -> {
            var row=lock(id,revision);
            if (row.operation()!=null) throw problem("DOCUMENT_BUSY");
            db.update("update managed_official_document set revision=revision+1,operation=?,started_at=clock_timestamp(),error_code=null where registry_id=?",operation,id);
            return row;
        });
    }

    private void guard(UUID id,long revision,String operation) {
        var row=lock(id,revision);
        if (!operation.equals(row.operation())) throw problem("DOCUMENT_STATE_CHANGED");
    }

    private void finish(UUID id,long revision,String error) {
        db.update("update managed_official_document set operation=null,started_at=null,error_code=? where registry_id=? and revision=?",error,id,revision);
    }

    public void collect(UUID id,long revision,DocumentChunkRegistrationService.Permission permission) {
        access();
        if (permission==null || !permission.storageAndExtractionApproved() || !permission.privacyReviewed() || !permission.thirdPartyReviewed())
            throw problem("SOURCE_TEXT_REVIEW_REQUIRED");
        rights.validateBasis(permission.basisUrl());
        if (permission.reason()==null || permission.reason().isBlank() || permission.reason().length()>1000)
            throw problem("SOURCE_USAGE_DECISION_INVALID");
        var row=begin(id,revision,"COLLECT");
        try {
            if (row.documentId()!=null && (!"ALLOWED".equals(row.decision()) || row.scopes()==null
                    || !List.of(row.scopes().split(",")).containsAll(List.of("STORE","EXTRACT","REVIEW"))))
                throw problem("SOURCE_USAGE_REVIEW_REQUIRED");
            var fetched=fetcher.fetchRegistered(id,true,true,true);
            registration.register(fetched,permission,row.documentId(),() -> guard(id,revision+1,"COLLECT"));
            finish(id,revision+1,null);
        } catch (RuntimeException failure) {
            String code=failure instanceof ApiException a ? a.getCode() :
                    failure instanceof SourceIngestionException s ? s.getCode() :
                    failure instanceof DocumentChunkRegistrationService.UnsupportedStructure ? "DOCUMENT_STRUCTURE_UNSUPPORTED" : "DOCUMENT_COLLECTION_FAILED";
            finish(id,revision+1,code);
            throw problem(code);
        }
    }

    public void review(UUID id,Review input) {
        tx.executeWithoutResult(t -> {
            var row=lock(id,input.revision());
            if (row.documentId()==null || !row.documentId().equals(input.documentId())
                    || !java.util.Objects.equals(row.reviewId(),input.reviewId())) throw problem("DOCUMENT_STATE_CHANGED");
            String raw=db.queryForObject("select raw_sha256 from source_document where id=?",String.class,row.documentId());
            rights.decideUsage(row.documentId(),raw,row.version(),input.basisUrl(),input.scopes(),input.privacyReviewed(),
                    input.thirdPartyReviewed(),input.decision(),input.reason(),input.reviewId());
            db.update("update managed_official_document set revision=revision+1,operation=null,started_at=null,error_code=null where registry_id=?",id);
        });
    }

    public void publish(UUID id,long revision) {
        var row=begin(id,revision,"PUBLISH");
        try {
            if (row.documentId()==null || !"ALLOWED".equals(row.decision()) || !List.of(row.scopes().split(",")).contains("SEARCH"))
                throw problem("DOCUMENT_SEARCH_RIGHT_REQUIRED");
            UUID generation=search.rebuild();
            tx.executeWithoutResult(t -> {
                guard(id,revision+1,"PUBLISH");
                db.queryForObject("select singleton from document_search_pointer where singleton for share",Boolean.class);
                int count=db.update("""
                    insert into public_document_version(document_id)
                    select distinct e.document_id from eligible_document_search_chunk e
                    join document_search_member m on m.chunk_id=e.id join document_search_pointer p on p.active_id=m.index_id
                    where e.document_id=? and e.usage_id=? and p.active_id=? and e.chunk_config_version=?
                    on conflict(document_id) do update set document_id=excluded.document_id
                    """,row.documentId(),row.reviewId(),generation,DocumentHtmlText.VERSION+"-"+chunks.configVersion());
                if(count!=1) throw problem("DOCUMENT_STATE_CHANGED");
                finish(id,revision+1,null);
            });
        } catch(RuntimeException failure) {
            String code=failure instanceof ApiException a ? a.getCode() : "DOCUMENT_PUBLICATION_FAILED";
            finish(id,revision+1,code);
            throw problem(code);
        }
    }

    public void disable(UUID id,long revision) {
        tx.executeWithoutResult(t -> {
            lock(id,revision);
            db.update("update source_registry set enabled=false,updated_at=clock_timestamp() where id=?",id);
            db.update("update managed_official_document set revision=revision+1,operation=null,started_at=null,error_code=null where registry_id=?",id);
        });
    }

    private static SourceReviewException problem(String code) { return new SourceReviewException(HttpStatus.CONFLICT,code); }
}
