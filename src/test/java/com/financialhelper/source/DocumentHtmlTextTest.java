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

    @Test void ambiguousTablesAndMissingBodyFailClosed() {
        assertThatThrownBy(() -> DocumentHtmlText.extract("<p>no article</p>")).isInstanceOf(IllegalArgumentException.class);
        String merged = "<div class=body><div class=cont><table><thead><tr><th colspan=2>merged</th></tr>"
                + "</thead><tbody><tr><td>A</td><td>B</td></tr></tbody></table></div></div>";
        assertThatThrownBy(() -> DocumentHtmlText.extract(merged)).isInstanceOf(IllegalArgumentException.class);
    }
}
