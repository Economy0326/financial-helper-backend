package com.financialhelper.retrieval;

import com.financialhelper.consultation.ConsultationInputPrivacy;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** A short consistent DB snapshot for one transmission or publication boundary. */
@Component
class DocumentRagEvidence {
    record Span(int start, String text) {}
    record ModelPassage(String id, int rank, String title, int version, LocalDate published,
                        String section, Span body, List<Span> tableContext) {}
    record Evidence(ModelPassage model, DocumentHybridSearch.Passage source, UUID usageReview) {}
    record Reference(UUID chunk, String fingerprint, UUID permission) {}
    private final JdbcTemplate db;
    private final DocumentSearchCorpus corpus;
    private final JsonMapper json;

    DocumentRagEvidence(JdbcTemplate db, DocumentSearchCorpus corpus, JsonMapper json) {
        this.db = db;
        this.corpus = corpus;
        this.json = json;
    }

    Reference reference(Evidence evidence) {
        return new Reference(evidence.source().chunkId(), com.financialhelper.source.SourceHashing.sha256(
                json.writeValueAsString(evidence.source())), evidence.usageReview());
    }

    /** Revalidate the entire basis, including sources used only for choices or a negative answer. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public boolean current(List<Reference> references) {
        if (references.isEmpty()) return true;
        UUID index = db.queryForObject("select active_id from document_search_pointer where singleton",UUID.class);
        if (index == null) return false;
        var members = corpus.read(index,references.stream().map(Reference::chunk).distinct().toList());
        for (var reference : references) {
            var member = members.get(reference.chunk());
            if (member == null || !reference.fingerprint().equals(member.fingerprint())
                    || !reference.permission().equals(member.usage())) return false;
            if (!Boolean.TRUE.equals(db.queryForObject("""
                    select exists(select from source_document_usage_review where id=?
                      and string_to_array(allowed_scope,',') @> ARRAY['EXCERPT','EXTERNAL_AI'])
                    """,Boolean.class,member.usage()))) return false;
        }
        return true;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<Evidence> read(DocumentHybridSearch.Result search) {
        GuidanceDeadline.boundCurrentSql(db);
        if (!Objects.equals(search.indexId(), db.queryForObject(
                "select active_id from document_search_pointer where singleton", UUID.class))) return List.of();
        var members = corpus.read(search.indexId(), search.passages().stream()
                .map(DocumentHybridSearch.Passage::chunkId).toList());
        var offered = new ArrayList<Evidence>();
        for (int i = 0; i < search.passages().size(); i++) {
            var p = search.passages().get(i);
            var member = members.get(p.chunkId());
            if (member == null || !member.passage().equals(p)) continue;
            int rank = i + 1;
            db.query("""
                    select d.published_at, d.normalized_content, c.representation_metadata_json
                    from source_document_usage_review u join source_document d on d.id=u.source_document_id
                    join source_chunk c on c.source_document_id=d.id
                    where u.id=? and c.id=? and string_to_array(u.allowed_scope,',') @> ARRAY['EXCERPT','EXTERNAL_AI']
                    """, rs -> {
                var spans = new ArrayList<Span>();
                String text = rs.getString(2);
                for (var range : json.readTree(rs.getString(3)).path("tableContext")) {
                    int a = range.path("start").asInt(-1), b = range.path("end").asInt(-1);
                    if (a < p.start() || b > p.end()) spans.add(new Span(a, text.substring(a,b)));
                }
                var model = new ModelPassage("E" + (offered.size()+1), rank, p.title(), p.version(),
                        rs.getObject(1, LocalDate.class), p.section(), new Span(p.start(), p.body()), List.copyOf(spans));
                ConsultationInputPrivacy.requireSafe(p.title());
                ConsultationInputPrivacy.requireSafe(p.section());
                ConsultationInputPrivacy.requireSafe(p.body());
                spans.forEach(s -> ConsultationInputPrivacy.requireSafe(s.text()));
                offered.add(new Evidence(model, p, member.usage()));
            }, member.usage(), p.chunkId());
        }
        return List.copyOf(offered);
    }
}
