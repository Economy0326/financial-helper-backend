package com.financialhelper.source;

import org.junit.jupiter.api.Test;
import java.net.URI;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class OfficialDocumentAttachmentsTest {
    @Test
    void aHeldAttachmentNeverReachesTheBodyExtractor() throws Exception {
        byte[] bytes;
        try (var pdf = new org.apache.pdfbox.pdmodel.PDDocument();
             var output = new java.io.ByteArrayOutputStream()) {
            for (int i = 0; i < 65; i++) pdf.addPage(new org.apache.pdfbox.pdmodel.PDPage());
            pdf.save(output);
            bytes = output.toByteArray();
        }
        var uri = URI.create("https://www.fsc.go.kr/comm/getFile");
        var parser = mock(PdfSourceDocumentParser.class);
        var urls = mock(SourceUrlPolicy.class);
        var fetcher = mock(SourceContentFetcher.class);
        when(urls.validate(uri.toString(), "fsc.go.kr")).thenReturn(uri);
        when(fetcher.fetch(any())).thenReturn(new SourceIngestionData.Fetched(uri.toString(),
                "application/pdf", null, null, bytes, java.time.OffsetDateTime.now(), 200));
        var attachments = new OfficialDocumentAttachments(fetcher, urls, mock(OfficialSourceDomainRepository.class), parser);
        var link = new OfficialDocumentAttachments.Link("attachment.pdf", uri.toString());
        assertThatThrownBy(() -> attachments.read(java.util.List.of(link), link.url(), SourceHashing.sha256(bytes)))
                .isInstanceOf(SourceReviewException.class);
        verifyNoInteractions(parser);
    }

    @Test
    void linksMustBelongToThisBoardEntryAndOrigin() {
        URI page=URI.create("https://www.fsc.go.kr/po040200/123");
        String file="/comm/getFile?fileTy=ATTACH&upperNo=123&srvcId=BBSTY1&fileNo=2";
        String html=anchor(file)+anchor(file)+anchor(file.replace("123","456"))
                +anchor("//other.fsc.go.kr"+file)+anchor(file+"&fileNo=3")+anchor(file+"#fragment");
        assertThat(OfficialDocumentAttachments.links(page,html))
                .containsExactly(new OfficialDocumentAttachments.Link("검토본.pdf",page.resolve(file).toString()));
        assertThat(OfficialDocumentAttachments.board(URI.create("https://www.fsc.go.kr/no010101/123"))).isTrue();
        assertThat(OfficialDocumentAttachments.board(URI.create("https://www.fsc.go.kr/po040200/123?other=1"))).isFalse();
    }

    private static String anchor(String href) { return "<a href='"+href+"'>검토본.pdf</a>"; }
}
