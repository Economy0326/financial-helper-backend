package com.financialhelper.retrieval;

import com.financialhelper.source.SourceChunkingProperties;
import com.financialhelper.source.SourceHashing;
import com.financialhelper.source.SourceUrlPolicy;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

import java.util.*;
import java.util.regex.Pattern;

/** The same immutable representation and eligibility query serve build, lookup and final recheck. */
@Component
class DocumentSearchCorpus {
    static final String KIND = "document-html-v1";
    static final String PDF = "document-pdf-v1";
    static final String MIXED = "document-text-v2";
    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{N}]+");
    private final JdbcTemplate db;
    private final JsonMapper json;
    private final SourceUrlPolicy urls;
    private final SourceChunkingProperties chunking;

    DocumentSearchCorpus(JdbcTemplate db, JsonMapper json, SourceUrlPolicy urls, SourceChunkingProperties chunking) {
        this.db = db;
        this.json = json;
        this.urls = urls;
        this.chunking = chunking;
    }

    record Member(DocumentHybridSearch.Passage passage, UUID usage, String fingerprint, String kind) {}

    Map<UUID,Member> read(UUID index) {
        return read(index, null);
    }

    Map<UUID,Member> read(UUID index, List<UUID> ids) {
        return read(index, ids, false);
    }

    Map<UUID,Member> read(UUID index, List<UUID> ids, boolean publishedOnly) {
        if (ids != null && ids.isEmpty()) return Map.of();
        String sql = "SELECT e.*" + (index == null ? "" : ",m.fingerprint")
                + (index == null ? " FROM buildable_document_search_chunk e " : " FROM eligible_document_search_chunk e ")
                + (index == null ? "" : " JOIN document_search_member m ON m.chunk_id=e.id AND m.index_id=? ")
                + (publishedOnly ? " JOIN public_document_version pub ON pub.document_id=e.document_id " : "")
                + " WHERE e.chunk_config_version in (?,?)"
                + (ids == null ? "" : " AND e.id IN (" + String.join(",", Collections.nCopies(ids.size(), "?")) + ")")
                + " ORDER BY e.id";
        String version = KIND + "-" + chunking.configVersion();
        var params = new ArrayList<Object>();
        if (index != null) params.add(index);
        params.add(version);
        params.add(PDF+"-"+chunking.configVersion());
        if (ids != null) params.addAll(ids);
        return db.query(sql, rs -> {
            Map<UUID,Member> result = new LinkedHashMap<>();
            while (rs.next()) {
                String text = rs.getString("normalized_content"), body = rs.getString("body");
                int start = rs.getInt("source_start_offset"), end = rs.getInt("source_end_offset");
                if (start < 0 || end <= start || end > text.length() || !body.equals(text.substring(start,end))) continue;
                var metadata = json.readTree(rs.getString("representation_metadata_json"));
                String kind=metadata.path("kind").asString();
                if (!rs.getString("chunk_config_version").equals(kind+"-"+chunking.configVersion()) || !metadata.path("tableContext").isArray()) continue;
                String title = rs.getString("title"), section = rs.getString("parent_section");
                var context = new LinkedHashSet<String>();
                var present = new HashSet<String>();
                body.lines().map(line -> line.replaceFirst("^#{1,6} ", "")).forEach(present::add);
                context.add(title);
                if (section != null) Collections.addAll(context, section.split(" / "));
                for (var span : metadata.path("tableContext")) {
                    int a = span.path("start").asInt(-1), b = span.path("end").asInt(-1);
                    if (a < 0 || b <= a || b > text.length()) throw new IllegalStateException("Invalid table span");
                    if (a < start || b > end) context.add(text.substring(a,b));
                }
                context.removeAll(present);
                String searchText = String.join("\n", context) + (context.isEmpty() ? "" : "\n") + body;
                String url = rs.getString("canonical_url");
                urls.validate(url,rs.getString("official_domain"));
                UUID id = rs.getObject("id",UUID.class);
                var passage = new DocumentHybridSearch.Passage(id, rs.getObject("document_id",UUID.class),
                        rs.getInt("document_version"), rs.getInt("sequence"), url,title,section,start,end,
                        rs.getString("content_sha256"),rs.getString("body_sha256"),body,searchText);
                String fingerprint = SourceHashing.sha256(json.writeValueAsString(passage));
                if (index == null || fingerprint.equals(rs.getString("fingerprint")))
                    result.put(id,new Member(passage,rs.getObject("usage_id",UUID.class),fingerprint,kind));
            }
            return Collections.unmodifiableMap(result);
        }, params.toArray());
    }

    void stage(UUID index, Collection<Member> rows) {
        db.batchUpdate("INSERT INTO document_search_member(index_id,chunk_id,fingerprint,keywords) "
                        + "VALUES (?,?,?,to_tsvector('simple',?))", rows, 100, (s,m) -> {
            s.setObject(1,index);
            s.setObject(2,m.passage().chunkId());
            s.setString(3,m.fingerprint());
            s.setString(4,m.passage().searchText());
        });
    }

    static String prefixOr(String question) {
        var terms = new LinkedHashSet<String>();
        var matcher = WORD.matcher(question);
        while (matcher.find() && terms.size() < 24) {
            String word = matcher.group();
            // Common Korean case markers. Keep a single-syllable base intact.
            String stem = word.replaceFirst("(?<=[가-힣]{2})(에서도|에게도|으로는|에는|에도|에서|으로|에게|이나|은|는|이|가|을|를|의|에|도)$", "");
            if (stem.length() <= 64 && (stem.codePointCount(0,stem.length()) >= 2 || stem.matches("[0-9]")))
                terms.add(stem + ":*");
        }
        return String.join(" | ", terms);
    }

    List<UUID> keyword(UUID index, Set<UUID> eligible, String question, int limit) {
        String query = prefixOr(question);
        if (query.isEmpty() || eligible.isEmpty()) return List.of();
        return db.query("""
                SELECT chunk_id FROM document_search_member, to_tsquery('simple', ?) q
                WHERE index_id=? AND chunk_id=ANY(?) AND keywords @@ q
                ORDER BY ts_rank(keywords,q) DESC, chunk_id LIMIT ?
                """, ps -> {
            ps.setString(1,query);
            ps.setObject(2,index);
            ps.setArray(3,ps.getConnection().createArrayOf("uuid",eligible.toArray()));
            ps.setInt(4,limit);
        }, (r,n) -> r.getObject(1,UUID.class));
    }
}
