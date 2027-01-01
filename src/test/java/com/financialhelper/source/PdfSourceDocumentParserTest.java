package com.financialhelper.source;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.time.OffsetDateTime;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PdfSourceDocumentParserTest {

    @Test
    void extracts_text_with_page_locator_and_preserves_raw_hash() throws Exception {
        byte[] pdf;
        try (PDDocument document = new PDDocument()) {
            PDPage page = new PDPage();
            document.addPage(page);
            document.getDocumentInformation().setTitle("Synthetic source title");
            try (PDPageContentStream content = new PDPageContentStream(document, page)) {
                content.beginText();
                content.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 10);
                content.newLineAtOffset(40, 700);
                content.showText("Official card loss compensation evidence. ".repeat(6));
                content.endText();
            }
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            document.save(output);
            pdf = output.toByteArray();
        }

        SourceIngestionData.Snapshot source = new SourceIngestionData.Snapshot(
                UUID.randomUUID(), "kb-form", "㈜KB국민카드", "img2.kbcard.com",
                "https://img2.kbcard.com/form.pdf", SourceAcquisitionType.PDF, null);
        SourceIngestionData.Parsed parsed = new PdfSourceDocumentParser().parse(
                source,
                new SourceIngestionData.Fetched(
                        source.canonicalUrl(), "application/pdf", null, null,
                        pdf, OffsetDateTime.now()));

        assertThat(parsed.normalizedContent()).contains("[PAGE 1]");
        assertThat(parsed.normalizedContent()).contains("Official card loss compensation evidence");
        assertThat(parsed.rawSha256()).isEqualTo(SourceHashing.sha256(pdf));
        assertThat(parsed.title()).isEqualTo("Synthetic source title");
        assertThat(parsed.publishedAt()).isNull();
        assertThat(parsed.originalContent()).isEqualTo(pdf);

        // Some official download endpoints serve PDF bytes as octet-stream.
        var octetStream = new PdfSourceDocumentParser().parse(source,
                new SourceIngestionData.Fetched(source.canonicalUrl(),
                        "application/octet-stream", null, null, pdf, OffsetDateTime.now()));
        assertThat(octetStream.contentSha256()).isEqualTo(parsed.contentSha256());
        assertThatThrownBy(() -> new PdfSourceDocumentParser().parse(source,
                new SourceIngestionData.Fetched(source.canonicalUrl(),
                        "application/octet-stream", null, null,
                        "<html>not a PDF</html>".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                        OffsetDateTime.now())))
                .isInstanceOf(SourceIngestionException.class)
                .hasMessageContaining("Official source did not return PDF");
    }
}
