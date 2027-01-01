package com.financialhelper.retrieval;

import com.financialhelper.source.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.json.JsonMapper;

import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class DocumentHybridSearchTest {
    private final DocumentSearchCorpus corpus=mock(DocumentSearchCorpus.class);
    private final DocumentIndexBuilds builds=mock(DocumentIndexBuilds.class);
    private final JdbcTemplate db=mock(JdbcTemplate.class);
    private final KureRuntimeClient runtime=mock(KureRuntimeClient.class);
    private final SourceChunkTokenizer tokenizer=mock(SourceChunkTokenizer.class);
    private final KureRuntimeProperties model=mock(KureRuntimeProperties.class);
    private final JsonMapper json=JsonMapper.builder().build();
    private final DocumentHybridSearch service=new DocumentHybridSearch(corpus,db,runtime,model,tokenizer,
            new SourceChunkingProperties(500,600,0,"test","model","revision"),mock(SourceReviewerService.class),
            json,mock(PlatformTransactionManager.class),builds);
    private final UUID index=UUID.randomUUID(), chunk=UUID.randomUUID(), other=UUID.randomUUID();
    private final String pointer="SELECT active_id FROM document_search_pointer WHERE singleton";
    private final UUID usage=UUID.randomUUID();

    private DocumentSearchCorpus.Member member(UUID id) {
        var passage=new DocumentHybridSearch.Passage(id,other,1,0,"https://example.test","title","section",0,4,"hash","hash","body","title\nbody");
        return new DocumentSearchCorpus.Member(passage,usage,"fingerprint",DocumentSearchCorpus.KIND);
    }

    private void active(UUID generation) {
        when(db.queryForObject(pointer,UUID.class)).thenReturn(generation);
        when(db.queryForObject(contains("manifest::text"),eq(String.class))).thenReturn("{}");
        when(corpus.read(generation)).thenReturn(Map.of(chunk,member(chunk),other,member(other)));
        when(runtime.readiness(generation)).thenReturn(new KureRuntimeClient.KureRuntimeReadiness(generation,true,2,"{}"));
    }

    @Test void semanticOnlyAndDuplicatesGetOneVote() {
        active(index);
        var hit=new KureRuntimeClient.KureRuntimeQueryResult.Hit(chunk,1,3.0,index);
        when(runtime.query(any())).thenReturn(new KureRuntimeClient.KureRuntimeQueryResult(index,List.of(hit,hit)));
        var response=service.search("질문 표현",5);
        assertThat(response.semantic()).containsExactly(chunk);
        assertThat(response.keyword()).isEmpty();
        assertThat(response.passages()).extracting(DocumentHybridSearch.Passage::chunkId).containsExactly(chunk);
    }

    @Test void emptySemanticAndEmptyCorpusAreNotErrors() {
        active(index);
        when(corpus.keyword(eq(index),anySet(),anyString(),eq(100))).thenReturn(List.of(other));
        when(runtime.query(any())).thenReturn(new KureRuntimeClient.KureRuntimeQueryResult(index,List.of()));
        assertThat(service.search("질문",5).passages()).extracting(DocumentHybridSearch.Passage::chunkId).containsExactly(other);
        when(corpus.read(index)).thenReturn(Map.of());
        when(corpus.keyword(eq(index),eq(Set.of()),anyString(),eq(100))).thenReturn(List.of());
        assertThat(service.search("질문",5).passages()).isEmpty();
        verify(runtime,times(1)).query(any());
    }

    @Test void keywordOrSemanticFailureDoesNotBecomeNoMatch() {
        active(index);
        when(runtime.query(any())).thenThrow(new KureRuntimeException("offline"));
        assertThatThrownBy(()->service.search("질문",3)).isInstanceOf(KureRuntimeException.class);
        when(corpus.keyword(any(),anySet(),anyString(),anyInt())).thenThrow(new IllegalStateException("FTS offline"));
        assertThatThrownBy(()->service.search("질문",3)).hasMessage("FTS offline");
    }

    @Test void missingIdAndChangedManifestAreRejected() {
        active(index);
        var unknown=new KureRuntimeClient.KureRuntimeQueryResult.Hit(UUID.randomUUID(),1,1,index);
        when(runtime.query(any())).thenReturn(new KureRuntimeClient.KureRuntimeQueryResult(index,List.of(unknown)));
        assertThatThrownBy(()->service.search("질문",3)).isInstanceOf(KureRuntimeException.class);
        when(runtime.readiness(index)).thenReturn(new KureRuntimeClient.KureRuntimeReadiness(index,true,2,"{\"bad\":true}"));
        assertThatThrownBy(()->service.search("질문",3)).hasMessageContaining("artifact");
    }

    @Test void replacementDuringSearchRetriesBothBranchesOnOneIndex() {
        UUID newer=UUID.randomUUID();
        active(index);
        active(newer);
        when(db.queryForObject(pointer,UUID.class)).thenReturn(index,newer,newer,newer);
        when(corpus.read(newer)).thenReturn(Map.of(other,member(other)));
        when(runtime.query(any())).thenAnswer(a -> {
            KureRuntimeClient.KureRuntimeQueryRequest q=a.getArgument(0);
            UUID id=q.generationId().equals(index)?chunk:other;
            var hit=new KureRuntimeClient.KureRuntimeQueryResult.Hit(id,1,1,q.generationId());
            return new KureRuntimeClient.KureRuntimeQueryResult(q.generationId(),List.of(hit));
        });
        var response=service.search("질문",3);
        assertThat(response.indexId()).isEqualTo(newer);
        assertThat(response.semantic()).containsExactly(other);
        verify(corpus).keyword(eq(index),anySet(),anyString(),eq(100));
        verify(corpus).keyword(eq(newer),eq(Set.of(other)),anyString(),eq(100));
    }

    @Test void rightsLostDuringSearchSuppressEvenDiagnosticRanks() {
        active(index);
        when(corpus.read(index)).thenReturn(Map.of(chunk,member(chunk)),Map.of());
        when(corpus.keyword(any(),anySet(),anyString(),anyInt())).thenReturn(List.of(chunk));
        when(runtime.query(any())).thenReturn(new KureRuntimeClient.KureRuntimeQueryResult(index,List.of()));
        var result=service.search("질문",3);
        assertThat(result.passages()).isEmpty();
        assertThat(result.keyword()).isEmpty();
    }

    private void buildFixture(boolean invalid) {
        doAnswer(call -> {
            call.getArgument(2,Runnable.class).run();
            return null;
        }).when(builds).run(any(),anyString(),any());
        when(model.maxDocumentTokens()).thenReturn(8192);
        when(model.modelIdentifier()).thenReturn("model"); when(model.tokenizerIdentifier()).thenReturn("model");
        when(model.modelRevision()).thenReturn("revision"); when(model.tokenizerRevision()).thenReturn("revision");
        when(tokenizer.countDocumentTokens(anyString())).thenReturn(5);
        when(corpus.read(null)).thenReturn(Map.of(chunk,member(chunk)));
        when(runtime.build(any())).thenAnswer(a->{
            KureRuntimeClient.KureRuntimeBuildRequest q=a.getArgument(0);
            var fields=new HashMap<String,Object>();
            fields.put("generationId",q.generationId()); fields.put("documentIds",List.of(chunk));
            fields.put("documentCount",1); fields.put("corpusSnapshotSha256",invalid?"wrong":q.corpusSnapshotSha256());
            fields.put("chunkConfigVersion",q.chunkConfigVersion()); fields.put("modelIdentifier","model");
            fields.put("tokenizerIdentifier","model"); fields.put("modelRevision","revision"); fields.put("tokenizerRevision","revision");
            fields.put("indexBackend","PLAID"); fields.put("indexSeed",42); fields.put("indexNbits",4);
            fields.put("indexUseFast",true); fields.put("indexUseTriton",false); fields.put("queryExpansion",true);
            fields.put("queryLength",64); fields.put("instructionPrefixes",false); fields.put("maxDocumentTokens",8192);
            fields.put("tokenVectorDimension",128);
            String manifest=json.writeValueAsString(fields);
            when(runtime.readiness(q.generationId())).thenReturn(new KureRuntimeClient.KureRuntimeReadiness(q.generationId(),true,1,manifest));
            return new KureRuntimeClient.KureRuntimeBuildResult(q.generationId(),List.of(chunk),manifest);
        });
    }

    @Test void failureAndManifestMismatchDoNotSwapPointer() {
        buildFixture(true);
        assertThatThrownBy(service::rebuild).hasMessageContaining("manifest");
        doThrow(new KureRuntimeException("build failed")).when(runtime).build(any());
        assertThatThrownBy(service::rebuild).hasMessage("build failed");
        assertNoSwap();
    }

    @Test void corpusChangedWhileBuildingDoesNotActivate() {
        buildFixture(false);
        when(corpus.read(null)).thenReturn(Map.of(chunk,member(chunk)),Map.of());
        assertThatThrownBy(service::rebuild).hasMessageContaining("corpus changed");
        assertNoSwap();
    }

    private void assertNoSwap() {
        assertThat(mockingDetails(db).getInvocations()).noneMatch(i -> i.getArguments().length>0 &&
                String.valueOf(i.getArgument(0,Object.class)).startsWith("UPDATE document_search_pointer"));
    }
    @Test void prefixQueryOnlyContainsBoundedLiteralOperands() {
        assertThat(DocumentSearchCorpus.prefixOr("초록항에서 | !'금액':* (수수료는)")).isEqualTo("초록항:* | 금액:* | 수수료:*");
        assertThat(DocumentSearchCorpus.prefixOr("!:()'*")).isEmpty();
    }
}
