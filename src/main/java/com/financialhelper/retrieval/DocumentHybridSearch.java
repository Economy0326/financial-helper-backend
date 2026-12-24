package com.financialhelper.retrieval;

import com.financialhelper.consultation.ConsultationInputPrivacy;
import com.financialhelper.source.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.util.*;
import static com.financialhelper.retrieval.ReciprocalRankFusion.*;

/** Internal retrieval only. SEARCH does not authorize display or transmission to a provider. */
@Service
@Transactional(propagation = Propagation.NEVER)
public class DocumentHybridSearch {
    public record Passage(UUID chunkId, UUID documentId, int version, int sequence, String url, String title,
                          String section, int start, int end, String documentHash, String bodyHash,
                          String body, String searchText) {}
    public record Result(UUID indexId, List<UUID> semantic, List<UUID> keyword, List<Passage> passages,
                         long semanticNanos, long keywordNanos, long fusionNanos) {}
    private record Snapshot(UUID index, String manifest, Map<UUID,DocumentSearchCorpus.Member> members, List<UUID> keyword,
                            long keywordNanos) {}

    private final DocumentSearchCorpus corpus;
    private final DocumentIndexBuilds builds;
    private final JdbcTemplate db;
    private final KureRuntimeClient runtime;
    private final KureRuntimeProperties model;
    private final SourceChunkTokenizer tokenizer;
    private final SourceChunkingProperties chunking;
    private final SourceReviewerService reviewer;
    private final JsonMapper json;
    private final TransactionTemplate write;
    private final TransactionTemplate read;
    private static final String ENCODING = "{\"queryLength\":64,\"documentMaxTokens\":8192,\"doQueryExpansion\":true,\"queryPrefix\":\"\",\"documentPrefix\":\"\"}";
    private static final String PLAID = "{\"backend\":\"PLAID\",\"nbits\":4,\"seed\":42,\"useFast\":true,\"useTriton\":false}";

    public DocumentHybridSearch(DocumentSearchCorpus corpus, JdbcTemplate db, KureRuntimeClient runtime,
            KureRuntimeProperties model, SourceChunkTokenizer tokenizer, SourceChunkingProperties chunking,
            SourceReviewerService reviewer, JsonMapper json, PlatformTransactionManager transactions, DocumentIndexBuilds builds) {
        this.corpus=corpus;
        this.builds=builds;
        this.db=db;
        this.runtime=runtime;
        this.model=model;
        this.tokenizer=tokenizer;
        this.chunking=chunking;
        this.reviewer=reviewer;
        this.json=json;
        write=new TransactionTemplate(transactions);
        read=new TransactionTemplate(transactions);
        read.setReadOnly(true);
        read.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    }

    public UUID rebuild() {
        return rebuild(null,reviewer::requireReviewer, () -> {}, () -> {});
    }

    /** The caller owns a revision-checked management lease; finalize publication with the pointer. */
    public UUID rebuildManaged(UUID registry, long revision, UUID document, UUID usage, Runnable authorize,
                               Runnable lockOperation, Runnable publish) {
        Runnable verify = () -> {
            authorize.run();
            if (!Boolean.TRUE.equals(db.queryForObject("""
                    select exists(select from managed_official_document m join source_registry r on r.id=m.registry_id
                      where r.enabled and r.id=? and m.revision=? and m.operation in ('COLLECT','PUBLISH')
                      and m.started_at>clock_timestamp()-interval '10 minutes' and not m.requires_review
                      and exists(select from buildable_document_search_chunk e join source_document d on d.id=e.document_id
                        where d.source_registry_id=r.id and e.document_id=? and e.usage_id=? and e.chunk_config_version in (?,?)))
                    """,Boolean.class,registry,revision,document,usage,DocumentSearchCorpus.KIND+"-"+chunking.configVersion(),DocumentSearchCorpus.PDF+"-"+chunking.configVersion())))
                throw publicationStateChanged();
        };
        for (int attempt=0;attempt<2;attempt++) {
            try {
                return rebuild(registry,verify,lockOperation,publish);
            } catch (PublicationConflict conflict) {
                if (!conflict.otherDocumentsDisabled) break;
            }
        }
        throw publicationStateChanged();
    }

    private static SourceReviewException publicationStateChanged() {
        return new SourceReviewException(org.springframework.http.HttpStatus.CONFLICT,"DOCUMENT_STATE_CHANGED");
    }

    private static final class PublicationConflict extends IllegalStateException {
        private final boolean otherDocumentsDisabled;
        PublicationConflict(String message,boolean otherDocumentsDisabled) {
            super(message);
            this.otherDocumentsDisabled=otherDocumentsDisabled;
        }
    }

    private boolean onlyOtherDocumentsDisabled(UUID registry, Map<UUID,DocumentSearchCorpus.Member> before,
                                                Map<UUID,DocumentSearchCorpus.Member> current) {
        if (current.size()>=before.size() || !before.entrySet().containsAll(current.entrySet())) return false;
        UUID[] removed=before.entrySet().stream().filter(e -> !current.containsKey(e.getKey()))
                .map(e -> e.getValue().passage().documentId()).distinct().toArray(UUID[]::new);
        return db.queryForObject("""
                select count(*) from source_document d join source_registry r on r.id=d.source_registry_id
                where d.id=any(?::uuid[]) and not r.enabled and r.id<>?
                """,Integer.class,removed,registry)==removed.length;
    }

    private UUID rebuild(UUID registry,Runnable authority, Runnable lockOperation, Runnable publish) {
        authority.run();
        UUID previous=active();
        var members=corpus.read(null);
        if (members.isEmpty()) throw new IllegalStateException("No eligible document chunks");
        String indexKind=members.values().stream().anyMatch(m->DocumentSearchCorpus.PDF.equals(m.kind())) ? DocumentSearchCorpus.MIXED : DocumentSearchCorpus.KIND;
        var id=UUID.randomUUID();
        var documents=members.values().stream().map(m -> {
            String text=m.passage().searchText();
            int count=tokenizer.countDocumentTokens(text);
            if (count<1 || count>Math.min(chunking.maxTokens(),model.maxDocumentTokens()))
                throw new IllegalStateException("Invalid final document token count");
            return new KureRuntimeClient.KureRuntimeBuildRequest.Document(m.passage().chunkId(),text);
        }).toList();
        String hash=SourceHashing.sha256(json.writeValueAsString(members.values().stream()
                .map(m -> List.of(m.fingerprint(),m.usage().toString())).toList()));
        var request=new KureRuntimeClient.KureRuntimeBuildRequest(id,"document-"+id,model.modelIdentifier(),
                model.modelRevision(),model.tokenizerIdentifier(),model.tokenizerRevision(),indexKind,
                hash,ENCODING,PLAID,documents);
        builds.run(id,hash,() -> {
            var built=runtime.build(request);
            if (!id.equals(built.generationId()) || !sameIds(members.keySet(),built.readyDocumentIds()))
                throw new KureRuntimeException("Unexpected PLAID membership");
            verifyManifest(built.indexMetadataJson(),id,hash,members.keySet(),indexKind);
            var ready=runtime.readiness(id);
            if (!id.equals(ready.generationId()) || !ready.ready() || ready.documentCount()!=members.size())
                throw new KureRuntimeException("Document index is incomplete");
            verifyManifest(ready.indexMetadataJson(),id,hash,members.keySet(),indexKind);
            write.executeWithoutResult(tx -> {
                builds.lockForStage(id);
                corpus.stage(id,members.values());
            });
            write.executeWithoutResult(tx -> {
                db.queryForObject("SELECT singleton FROM document_search_pointer WHERE singleton FOR UPDATE",Boolean.class);
                // A management writer holding these rows must be able to finish its UPDATE
                // before this transaction takes SHARE locks on its tables.
                lockOperation.run();
                builds.consumeForPublication(id);
                // No network or embedding under locks. Include inserts into rights history, document holds and new registries.
                db.execute("LOCK TABLE source_document,source_chunk,source_registry,official_source_domain,"
                        +"source_document_usage_review,managed_official_document,source_reviewer_grant,account IN SHARE MODE");
                var current=corpus.read(null);
                if (!members.equals(current)) {
                    throw new PublicationConflict("Document corpus changed during build",
                            registry!=null && onlyOtherDocumentsDisabled(registry,members,current));
                }
                if (!Objects.equals(previous,active())) throw new PublicationConflict("Concurrent index replacement",false);
                db.update("""
                        INSERT INTO retired_document_search_index SELECT active_id,corpus_sha256
                        FROM document_search_pointer WHERE active_id IS NOT NULL
                        """);
                db.update("UPDATE document_search_pointer SET active_id=?,corpus_sha256=?,manifest=?::jsonb WHERE singleton",
                        id,hash,ready.indexMetadataJson());
                db.update("DELETE FROM document_search_member WHERE index_id=?",previous);
                // The lease can expire while waiting for locks or checking a large corpus.
                authority.run();
                publish.run();
            });
        });
        return id;
    }

    private UUID active() {
        return db.queryForObject("SELECT active_id FROM document_search_pointer WHERE singleton",UUID.class);
    }

    private void verifyManifest(String payload, UUID id, String hash, Set<UUID> expected,String indexKind) {
        var m=json.readTree(payload);
        List<UUID> ids=new ArrayList<>();
        for (var item:m.path("documentIds")) ids.add(UUID.fromString(item.asString()));
        if (!id.toString().equals(m.path("generationId").asString()) || !hash.equals(m.path("corpusSnapshotSha256").asString())
                || !indexKind.equals(m.path("chunkConfigVersion").asString())
                || !model.modelIdentifier().equals(m.path("modelIdentifier").asString())
                || !model.modelRevision().equals(m.path("modelRevision").asString())
                || !model.tokenizerIdentifier().equals(m.path("tokenizerIdentifier").asString())
                || !model.tokenizerRevision().equals(m.path("tokenizerRevision").asString())
                || !"PLAID".equals(m.path("indexBackend").asString()) || m.path("indexSeed").asInt()!=42
                || m.path("indexNbits").asInt()!=4 || !m.path("indexUseFast").asBoolean()
                || m.path("indexUseTriton").asBoolean(true) || m.path("queryLength").asInt()!=64
                || !m.path("queryExpansion").asBoolean() || m.path("instructionPrefixes").asBoolean(true)
                || m.path("maxDocumentTokens").asInt()!=8192 || m.path("tokenVectorDimension").asInt()!=128
                || m.path("documentCount").asInt()!=expected.size() || !sameIds(expected,ids))
            throw new KureRuntimeException("Document index manifest mismatch");
    }

    private static boolean sameIds(Set<UUID> expected,List<UUID> actual) {
        return expected.size()==actual.size() && expected.equals(new HashSet<>(actual));
    }

    public Result search(String question,int limit) {
        return search(question,limit,false);
    }

    public Result searchPublic(String question) {
        return search(question,5,true);
    }

    private Result search(String question,int limit,boolean publishedOnly) {
        if (question==null || question.isBlank() || question.length()>2000 || limit<1 || limit>100)
            throw new IllegalArgumentException("Invalid document search request");
        ConsultationInputPrivacy.requireSafe(question);
        for (int attempt=0;attempt<2;attempt++) {
            Snapshot snapshot=read.execute(tx -> {
                GuidanceDeadline.boundCurrentSql(db);
                UUID id=active();
                if (id==null && publishedOnly) return null;
                if (id==null) throw new IllegalStateException("No active document search index");
                var members=publishedOnly ? corpus.read(id,null,true) : corpus.read(id);
                long start=System.nanoTime();
                var keywords=corpus.keyword(id,members.keySet(),question,100);
                long keywordTime=System.nanoTime()-start;
                String manifest=db.queryForObject("SELECT manifest::text FROM document_search_pointer WHERE singleton",String.class);
                return new Snapshot(id,manifest,members,keywords,keywordTime);
            });
            if (snapshot==null) return new Result(null,List.of(),List.of(),List.of(),0,0,0);
            long start=System.nanoTime();
            List<RankedHit> semantic=new ArrayList<>();
            if (!snapshot.members().isEmpty()) {
                var ready=runtime.readiness(snapshot.index());
                if (!ready.ready() || !snapshot.index().equals(ready.generationId())
                        || !json.readTree(snapshot.manifest()).equals(json.readTree(ready.indexMetadataJson())))
                    throw new KureRuntimeException("Active document artifact changed");
                var request=new KureRuntimeClient.KureRuntimeQueryRequest(snapshot.index(),question,
                        Math.min(100,snapshot.members().size()),snapshot.members().keySet());
                var response=runtime.query(request);
                Set<UUID> seen=new HashSet<>();
                for (var hit:response.rankedHits(request)) {
                    if (hit.rank()<1 || !Double.isFinite(hit.score()))
                        throw new KureRuntimeException("Invalid document hit");
                    if (seen.add(hit.sourceChunkId())) semantic.add(hit);
                }
            }
            long semanticTime=System.nanoTime()-start;
            List<RankedHit> keywords=new ArrayList<>();
            for (UUID id:snapshot.keyword()) keywords.add(new RankedHit(id,keywords.size()+1,0,Branch.KEYWORD));
            start=System.nanoTime();
            var fused=ReciprocalRankFusion.fuse(semantic,keywords,limit);
            long fusionTime=System.nanoTime()-start;
            Result result=read.execute(tx -> {
                GuidanceDeadline.boundCurrentSql(db);
                if (!snapshot.index().equals(active())) return null;
                var current=publishedOnly ? corpus.read(snapshot.index(),null,true) : corpus.read(snapshot.index());
                var hits=fused.stream().filter(h -> current.containsKey(h.sourceChunkId()))
                        .map(h -> current.get(h.sourceChunkId()).passage()).toList();
                return new Result(snapshot.index(),semantic.stream().map(RankedHit::sourceChunkId).filter(current::containsKey).toList(),
                        snapshot.keyword().stream().filter(current::containsKey).toList(),hits,semanticTime,snapshot.keywordNanos(),fusionTime);
            });
            if (result!=null) return result;
        }
        throw new IllegalStateException("Document search index changed; retry");
    }
}
