package com.financialhelper.retrieval;

import com.financialhelper.consultation.ConsultationInputPrivacy;
import com.financialhelper.consultation.UnsafeConsultationInputException;
import com.financialhelper.source.SourceChunkingProperties;
import com.financialhelper.source.SourceUrlPolicy;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.*;

@Service
@Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
class PublicDocumentCatalog {
    record Document(UUID id,String title,String organization,LocalDate published,LocalDate lastChecked,String url) {}
    record Hit(Document document,List<String> excerpts) {}
    record Page(List<Document> documents,int page,boolean hasNext) {}
    private final JdbcTemplate db;
    private final DocumentSearchCorpus corpus;
    private final DocumentRagEvidence evidence;
    private final SourceChunkingProperties chunks;
    private final SourceUrlPolicy urls;

    PublicDocumentCatalog(JdbcTemplate db, DocumentSearchCorpus corpus, DocumentRagEvidence evidence,
                          SourceChunkingProperties chunks, SourceUrlPolicy urls) {
        this.db=db;
        this.corpus=corpus;
        this.evidence=evidence;
        this.chunks=chunks;
        this.urls=urls;
    }

    public Page list(String title,int page,boolean forGuidance) {
        if (page<0 || title.length()>200) throw GuidanceApiException.invalid();
        var rows=db.query("""
                select d.id,d.title,d.organization_name,d.published_at,d.canonical_url,d.official_domain,(d.last_checked_at at time zone 'Asia/Seoul')::date
                from public_document_version pub join source_document d on d.id=pub.document_id
                where strpos(lower(d.title),lower(?))>0 and exists (
                    select from eligible_document_search_chunk e
                    join document_search_member m on m.chunk_id=e.id
                    join document_search_pointer p on p.active_id=m.index_id
                    where e.document_id=d.id and e.chunk_config_version in (?,?)
                      and (not ? or exists (select from source_document_usage_review u where u.id=e.usage_id
                          and string_to_array(u.allowed_scope,',') @> ARRAY['EXCERPT','EXTERNAL_AI'])))
                order by d.published_at desc nulls last,d.id limit 11 offset ?
                """,(rs,n) -> new Document(rs.getObject(1,UUID.class),rs.getString(2),rs.getString(3),
                rs.getObject(4,LocalDate.class),rs.getObject(7,LocalDate.class),urls.validate(rs.getString(5),rs.getString(6)).toString()),
                title.strip(),DocumentSearchCorpus.KIND+"-"+chunks.configVersion(),DocumentSearchCorpus.PDF+"-"+chunks.configVersion(),forGuidance,page*10L);
        return new Page(List.copyOf(rows.subList(0,Math.min(10,rows.size()))),page,rows.size()>10);
    }

    public List<Hit> display(DocumentHybridSearch.Result hits) {
        if (hits.passages().isEmpty() || !Objects.equals(hits.indexId(),db.queryForObject(
                "select active_id from document_search_pointer where singleton",UUID.class))) return List.of();
        var ids=hits.passages().stream().map(DocumentHybridSearch.Passage::chunkId).toList();
        var members=corpus.read(hits.indexId(),ids,true);
        var output=new LinkedHashMap<UUID,Hit>();
        for (var p:hits.passages()) {
            var current=members.get(p.chunkId());
            if (current==null || !current.passage().equals(p)) continue;
            db.query("""
                    select d.organization_name,d.published_at,(d.last_checked_at at time zone 'Asia/Seoul')::date,'EXCERPT'=any(string_to_array(u.allowed_scope,','))
                    from source_document_usage_review u join source_document d on d.id=u.source_document_id where u.id=?
                    """,(org.springframework.jdbc.core.RowCallbackHandler)rs -> {
                var doc=new Document(p.documentId(),p.title(),rs.getString(1),rs.getObject(2,LocalDate.class),rs.getObject(3,LocalDate.class),p.url());
                var hit=output.computeIfAbsent(doc.id(),ignored -> new Hit(doc,new ArrayList<>()));
                if (rs.getBoolean(4)) {
                    try {
                        ConsultationInputPrivacy.requireSafe(p.body());
                        hit.excerpts().add(p.body());
                    } catch (UnsafeConsultationInputException sensitive) {
                        // A link to the approved publication can still be displayed.
                    }
                }
            },current.usage());
        }
        return List.copyOf(output.values());
    }

    public boolean current(List<DocumentRagEvidence.Reference> basis) {
        if (basis.isEmpty()) return true;
        GuidanceDeadline.boundCurrentSql(db);
        var ids=basis.stream().map(DocumentRagEvidence.Reference::chunk).distinct().toList();
        int published=db.query("select count(*) from source_chunk c join public_document_version p "+
                "on p.document_id=c.source_document_id where c.id=any(?)",
                ps -> ps.setArray(1,ps.getConnection().createArrayOf("uuid",ids.toArray())),
                rs -> { rs.next(); return rs.getInt(1); });
        return published==ids.size() && evidence.current(basis);
    }

    // Called only after the caller checks the live or historical guide's rights.
    // Use the cited edition's UUID even when a newer edition has the same URL.
    FinancialGuidance.Guide withPublicationDetails(FinancialGuidance.Guide guide) {
        var ids = new LinkedHashSet<UUID>();
        for (var block : guide.blocks()) {
            for (var citation : block.path("citations")) ids.add(UUID.fromString(citation.get("documentId").asString()));
        }
        if (ids.isEmpty()) return guide;
        record Edition(UUID id, int version) {}
        record Details(String organization, LocalDate published) {}
        var publications = new HashMap<Edition, Details>();
        db.query("select id, document_version, organization_name, published_at from source_document where id=any(?)",
                ps -> ps.setArray(1, ps.getConnection().createArrayOf("uuid", ids.toArray())),
                (org.springframework.jdbc.core.RowCallbackHandler) rs -> publications.put(
                        new Edition(rs.getObject(1, UUID.class), rs.getInt(2)),
                        new Details(rs.getString(3), rs.getObject(4, LocalDate.class))));
        var blocks = guide.blocks().stream().map(block -> {
            var copy = block.deepCopy();
            for (var citation : copy.path("citations")) {
                var details = publications.get(new Edition(UUID.fromString(citation.get("documentId").asString()),
                        citation.get("version").asInt()));
                if (details == null) throw new IllegalStateException("Missing cited edition");
                var fields = (tools.jackson.databind.node.ObjectNode) citation;
                fields.put("organization", details.organization());
                if (details.published() != null) fields.put("published", details.published().toString());
            }
            return copy;
        }).toList();
        return new FinancialGuidance.Guide(guide.status(), blocks, guide.missing());
    }
}
