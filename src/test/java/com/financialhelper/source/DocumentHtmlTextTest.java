package com.financialhelper.source;

import org.jsoup.Jsoup;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.util.Objects;
import static org.assertj.core.api.Assertions.*;

class DocumentHtmlTextTest {
    @ParameterizedTest
    @ValueSource(strings = {"01-bridge","02-harbor","03-orbit","04-forest","05-lamp","06-wave"})
    void reproducesNormalizedSpansAndBoundsContext(String name) throws Exception {
        String html;
        try (var in = Objects.requireNonNull(getClass().getResourceAsStream("/document-chunks/" + name + ".html"))) {
            html = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        var doc = DocumentHtmlText.extract(html);
        assertThat(doc.text()).contains("합성 문서").doesNotContain("상단 메뉴", "하단 영역");
        var tokenizer = new SourceChunkTokenizer() {
            public int countDocumentTokens(String text) { return text.codePointCount(0, text.length()); }
        };
        var mapper = JsonMapper.builder().build();
        var chunker = new SourceChunkingService(null, tokenizer,
                new SourceChunkingProperties(100, 150, 0, "test", "unknown", "unknown"), mapper);
        var title = Jsoup.parse(html).title();
        var chunks = chunker.prepareHtml(title, doc);
        assertThat(chunker.prepareHtml(title, DocumentHtmlText.extract(html))).isEqualTo(chunks);
        for (var c : chunks) {
            assertThat(doc.text().substring(c.sourceStartOffset(), c.sourceEndOffset())).isEqualTo(c.body());
            assertThat(mapper.readTree(c.representationMetadataJson()).path("inputTokens").asInt()).isBetween(1,150);
        }
        assertThat(chunks).anyMatch(c -> c.parentSection().contains(" / "));
        if (name.equals("02-harbor") || name.equals("04-forest")) {
            var rows = doc.blocks().stream().filter(b -> !b.tableContext().isEmpty()).toList();
            assertThat(rows).hasSize(name.equals("02-harbor") ? 2 : 150);
            for (var row : rows) {
                assertThat(row.tableContext()).hasSize(3);
                assertThat(row.tableContext().getFirst().slice(doc.text())).contains("단위");
                assertThat(row.tableContext().getLast().slice(doc.text())).startsWith("※");
                assertThat(row.body().slice(doc.text())).contains("\t");
            }
            if (name.equals("04-forest"))
                assertThat(chunks.stream().filter(c -> mapper.readTree(c.representationMetadataJson())
                        .path("tableContext").size() > 0).count()).isGreaterThan(1);
        }
    }

    @Test void followAnExplicitNoteButDoNotGuessAnUnlinkedFootnote() {
        String html = "<div class=body><div class=cont><table aria-describedby='note'><thead><tr><th>항목</th></tr></thead>"
                + "<tbody><tr><td>시연 문서에서 사용할 합성 항목</td></tr></tbody></table><p id=note>원문 각주입니다.</p></div></div>";
        var text = DocumentHtmlText.extract(html);
        var row = text.blocks().getFirst();
        assertThat(row.tableContext().getLast().slice(text.text())).isEqualTo("원문 각주입니다.");
        assertThat(text.text().indexOf("원문 각주")).isEqualTo(text.text().lastIndexOf("원문 각주"));
        assertThatThrownBy(() -> DocumentHtmlText.extract(html.replace(" aria-describedby='note'", "")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void adjacentFootnotesKeepTheirLocalReferenceAndUtf16Offsets() {
        var body = "<div class=body><div class=cont><p>😀 첫 범위<sup><span>*</span></sup> 설명입니다.</p><p><br></p>"
                + "<p>* 조건 하나입니다.</p><p>다른 범위<sup>*</sup> 설명입니다.</p><p>* 별개의 조건입니다.</p></div></div>";
        var article = DocumentHtmlText.extract(body);
        assertThat(article.blocks()).hasSize(2).allMatch(DocumentHtmlText.Block::keepTogether);
        assertThat(article.blocks().getFirst().body().slice(article.text())).isEqualTo("😀 첫 범위* 설명입니다.\n* 조건 하나입니다.");
        assertThat(article.blocks().getLast().body().slice(article.text())).isEqualTo("다른 범위* 설명입니다.\n* 별개의 조건입니다.");
        var tokenizer = new SourceChunkTokenizer() {
            public int countDocumentTokens(String text) { return text.length(); }
        };
        var chunker = new SourceChunkingService(null, tokenizer,
                new SourceChunkingProperties(20, 40, 0, "test", "unknown", "unknown"), JsonMapper.builder().build());
        assertThat(chunker.prepareHtml("제목", article)).hasSize(2).allSatisfy(c ->
                assertThat(article.text().substring(c.sourceStartOffset(), c.sourceEndOffset())).isEqualTo(c.body()));
        assertThatThrownBy(() -> chunker.prepareHtml("제목", DocumentHtmlText.extract(body.replace("조건 하나", "긴 주석".repeat(30)))))
                .isInstanceOf(SourceChunkingException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "<p>수식 x<sup>2</sup></p><p>2 지수 설명</p>",
            "<p>표식<sup>*</sup></p><p>일반 문장</p><p>* 떨어진 주석</p>",
            "<p>표식<sup>*</sup></p><p>* 첫 정의</p><p>* 또 다른 정의</p>",
            "<p>표식<sup>*</sup>과 다른 표식<sup>*</sup></p><p>* 모호한 설명</p>",
            "<p>표식<sup>*</sup></p>중간 내용<p>* 설명</p>",
            "<table><tbody><tr><td>첫 셀</td><td>다음 셀</td></tr></tbody></table>"
    })
    void ambiguousOrUnrepresentableStructuresAreRejected(String fragment) {
        assertThatThrownBy(() -> DocumentHtmlText.extract("<div class=body><div class=cont><p>충분한 길이의 원문 소개 문단입니다.</p>"
                + fragment + "</div></div>")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void ambiguousTablesAndMissingBodyFailClosed() {
        assertThatThrownBy(() -> DocumentHtmlText.extract("<p>no article</p>")).isInstanceOf(IllegalArgumentException.class);
        String merged = "<div class=body><div class=cont><table><thead><tr><th colspan=2>merged</th></tr>"
                + "</thead><tbody><tr><td>A</td><td>B</td></tr></tbody></table></div></div>";
        assertThatThrownBy(() -> DocumentHtmlText.extract(merged)).isInstanceOf(IllegalArgumentException.class);
    }
}
