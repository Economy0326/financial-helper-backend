package com.financialhelper.source;

import org.junit.jupiter.api.Test;
import java.net.URI;
import static org.assertj.core.api.Assertions.assertThat;

class OfficialDocumentAttachmentsTest {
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
