package com.financialhelper.source;

import org.jsoup.Jsoup;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import static org.assertj.core.api.Assertions.*;

class DocumentHtmlTextTest {
    @Test
    void reusesExactTokenInputsOnlyWithinOneHtmlPreparation() {
        var calls = new java.util.HashMap<String,Integer>();
        SourceChunkTokenizer tokenizer = text -> {
            calls.merge(text, 1, Integer::sum);
            return text.codePointCount(0, text.length());
        };
        var chunker = new SourceChunkingService(null, tokenizer,
                new SourceChunkingProperties(60, 80, 0, "test", "unknown", "unknown"), JsonMapper.builder().build());
        var doc = DocumentHtmlText.extract("<div class='body'><div class='cont'><p>문자 🧭와 결합 문자 é를 포함한 시험 문단입니다.</p></div></div>");
        var first = chunker.prepareHtml("제목", doc);
        assertThat(first).hasSize(1);
        String fullInput = "제목\n" + first.getFirst().body();
        assertThat(calls.get(fullInput)).isEqualTo(1);
        assertThat(chunker.prepareHtml("제목", doc)).isEqualTo(first);
        assertThat(calls.get(fullInput)).isEqualTo(2);
    }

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

    @Test void multipleDistinctNotesRemainInOneExactSourceSpan() {
        String paragraph = "<p>😀 첫 항목<sup>*</sup>과 다음 항목<sup><b>**</b></sup> 설명</p>";
        String notes = "<p>* 첫째 조건</p><p><br></p><p>** 별도의 예외</p>";
        String body = "<div class=body><div class=cont>" + paragraph + notes + "<p>독립 문단</p></div></div>";
        var article = DocumentHtmlText.extract(body);
        assertThat(article.extractionPolicy()).isEqualTo("document-html-v1.2");
        assertThat(article.blocks()).hasSize(2);
        var group = article.blocks().getFirst();
        assertThat(group.keepTogether()).isTrue();
        assertThat(group.body().slice(article.text())).isEqualTo("😀 첫 항목*과 다음 항목** 설명\n* 첫째 조건\n** 별도의 예외");
        for (String ambiguous : List.of(body.replace("** 별도의 예외", "* 중복 정의"),
                body.replace("**</b>", "*</b>"), body.replace("첫 항목", "첫* 항목"),
                body.replace("독립 문단", "*** 추가 정의"), body.replace(notes, "<p>** 예외</p><p>* 조건</p>"))) {
            assertThatThrownBy(() -> DocumentHtmlText.extract(ambiguous)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test void aCaptionAndVisiblyIndentedSiblingsCanPackButCannotSplit() {
        var article = DocumentHtmlText.extract("<div class=body><div class=cont>"
                + "<p>제8조(표시) 설명</p><p><span>&nbsp;첫 항목</span></p><p>　둘째 항목</p>"
                + "<p><br></p><p>&nbsp;독립 문단</p></div></div>");
        var group = article.blocks().getFirst();
        assertThat(article.blocks()).hasSize(2);
        assertThat(group.body().slice(article.text())).isEqualTo("제8조(표시) 설명\n첫 항목\n둘째 항목");
        assertThat(group.keepTogether()).isTrue();
        assertThat(group.standalone()).isFalse();
        assertThat(article.blocks().getLast().body().slice(article.text())).isEqualTo("독립 문단");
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

    @Test void singleColumnPanelPreservesRowParagraphAndLiteralLabelOffsets() {
        String panel = "<table><tbody><tr><td><p>😀 합성 제목</p></td></tr>"
                + "<tr><td><p>단위는 원입니다.</p><p>특정 조건에서만 적용됩니다.</p></td></tr></tbody></table>";
        String source = "<div class=body><div class=cont><p>&lt;안내&gt; 원문</p>" + panel + "</div></div>";
        var article = DocumentHtmlText.extract(source);
        assertThat(article.extractionPolicy()).isEqualTo("document-html-v1.1");
        var block = article.blocks().getLast();
        assertThat(block.keepTogether()).isTrue();
        assertThat(block.body().slice(article.text())).isEqualTo("😀 합성 제목\n\n단위는 원입니다.\n특정 조건에서만 적용됩니다.");
        assertThat(article.text()).startsWith("<안내>");
        var adjacent = DocumentHtmlText.extract(source.replace("</table>", "</table><p>😀 참조<sup>*</sup>가 붙은 문단</p><p>* 적용 범위</p>"));
        assertThat(adjacent.blocks().getLast().body().slice(adjacent.text())).endsWith("문단\n* 적용 범위");
        for (String bad : List.of(panel.replaceFirst("<td>", "<td rowspan=2>"),
                panel.replaceFirst("<td>", "<td headers=x>"), panel.replaceFirst("😀 합성 제목", ""),
                panel.replaceFirst("<table>", "<table aria-label='별도의 표 제목'>"),
                panel + "<p>표 밖의 조건</p><p>범위가 불명확한 후속 조건</p>",
                panel.replace("원입니다.", "&lt;script&gt;원입니다.")))
            assertThatThrownBy(() -> DocumentHtmlText.extract(source.replace(panel,bad)))
                    .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void neutralTerminalWrapperKeepsSingleCellParagraphsAndTheirOffsets() {
        String cell = "<div>일반 본문 문단과 단위</div><div><br></div><div>별도로 명시된 적용 조건</div>";
        String wrapped = "<div><table><tr><td>" + cell + "</td></tr></table></div>";
        String source = "<div class=body><div class=cont>" + wrapped + "</div></div>";
        var article = DocumentHtmlText.extract(source);
        assertThat(article.extractionPolicy()).isEqualTo("document-html-v1.4");
        assertThat(article.blocks()).hasSize(1);
        assertThat(article.blocks().getFirst().body().slice(article.text()))
                .isEqualTo("일반 본문 문단과 단위\n별도로 명시된 적용 조건");
        for (String invalid : List.of(source.replace(wrapped, wrapped + "<p>밖에 있는 추가 조건</p>"),
                source.replace("<div><table>", "<div role=note><table>"),
                source.replace(cell, "<div><ul><li>중첩 목록</li></ul></div>"),
                source.replace(cell, "<div title='추가 조건'>값</div>"))) {
            assertThatThrownBy(() -> DocumentHtmlText.extract(invalid)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test void preservesPlainMultiwordLabelsWithoutAcceptingTagSyntax() {
        String label = "<신청 시 유의 사항>";
        var article = DocumentHtmlText.extract("<div class=body><div class=cont><p>원문에 쓰인 항목명입니다. &lt;신청 시 유의 사항&gt;</p></div></div>");
        assertThat(article.extractionPolicy()).isEqualTo("document-html-v1.3");
        assertThat(article.blocks().getFirst().body().slice(article.text())).endsWith(label);
        for (String invalid : List.of("<abc def>", "<안내 a>", "<안내 속성=값>", "<안내 /끝>", "<안내\n끝>", "<안내  끝>", "<안내 >")) {
            assertThat(DocumentHtmlText.containsMarkupDelimiter(invalid)).isTrue();
        }
    }

    @Test void blankFormattingNextToVerifiedFootnotePreservesSpaceAndScope() {
        String source="<div class=body><div class=cont><p>첫 조건<sup>*</sup>과<sup><span> </span></sup>다음 조건을 설명합니다.</p><p>* 첫 조건의 예외입니다.</p></div></div>";
        var article=DocumentHtmlText.extract(source);
        assertThat(article.blocks()).hasSize(1);
        assertThat(article.blocks().getFirst().body().slice(article.text())).isEqualTo("첫 조건*과 다음 조건을 설명합니다.\n* 첫 조건의 예외입니다.");
        assertThat(article.extractionPolicy()).isEqualTo("document-html-v1.3");
        for (String changed : List.of(source.replace("<span> </span>","<span id=n> </span>"),
                source.replace("<sup>*</sup>",""),source.replace("* 첫 조건의","연결되지 않은"))) {
            assertThatThrownBy(() -> DocumentHtmlText.extract(changed)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test void onlyEmptyUnannotatedOrFontOnlySpansCanSeparatePanelParagraphs() {
        String source = "<div class=body><div class=cont><table><tbody><tr><td>"
                + "<p>😀 첫 문단과 금액 단위</p><p>다음 문단의 적용 범위와 예외</p></td></tr></tbody></table></div></div>";
        var plain = DocumentHtmlText.extract(source);
        for (String style : List.of("font-size: 10pt;", "font-family: 글꼴; font-size: 11pt;")) {
            var marked = DocumentHtmlText.extract(source.replace("</p><p>", "</p><span style='" + style + "'> </span><p>"));
            assertThat(marked.text()).isEqualTo(plain.text());
            assertThat(marked.blocks()).isEqualTo(plain.blocks());
            assertThat(marked.extractionPolicy()).isEqualTo("document-html-v1.5");
        }
        for (String spacer : List.of("<span></span>", "<span> \t </span>")) {
            assertThat(DocumentHtmlText.extract(source.replace("</p><p>", "</p>" + spacer + "<p>"))).isEqualTo(plain);
        }
        for (String meaningful : List.of("<span>원</span>", "<span id='note'> </span>",
                  "<span><br></span>", "<span><!-- 주석 --></span>",
                  "<span style='font-size: 10pt;'>예외</span>", "<span style='font-size: 10pt;' id='note'></span>",
                  "<span style='font-size: 10pt; display:none;'></span>", "<span style='font-size: 10pt;'><br></span>",
                  "<span style='" + "font-size: 10pt;".repeat(32) + "'></span>")) {
            assertThatThrownBy(() -> DocumentHtmlText.extract(source.replace("</p><p>", "</p>" + meaningful + "<p>")))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> DocumentHtmlText.extract(source.replaceAll("<p>[^<]*</p>", "<span> </span>")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void fullWidthExplicitFooterStaysWithEachDataRow() {
        String source = "<div class=body><div class=cont><table><thead><tr><th>분류</th><th>수량</th></tr></thead>"
                + "<tbody><tr><td>가</td><td>10개</td></tr><tr><td>나</td><td>20개</td></tr></tbody>"
                + "<tfoot><tr><td colspan=2>단위 및 적용 조건을 포함한 주석</td></tr></tfoot></table></div></div>";
        var article = DocumentHtmlText.extract(source);
        assertThat(article.blocks()).hasSize(2).allSatisfy(row ->
                assertThat(row.tableContext().getLast().slice(article.text())).isEqualTo("단위 및 적용 조건을 포함한 주석"));
    }

    @Test void ambiguousTablesAndMissingBodyFailClosed() {
        assertThatThrownBy(() -> DocumentHtmlText.extract("<p>no article</p>")).isInstanceOf(IllegalArgumentException.class);
        String merged = "<div class=body><div class=cont><table><thead><tr><th colspan=2>merged</th></tr>"
                + "</thead><tbody><tr><td>A</td><td>B</td></tr></tbody></table></div></div>";
        assertThatThrownBy(() -> DocumentHtmlText.extract(merged)).isInstanceOf(IllegalArgumentException.class);
    }
}
