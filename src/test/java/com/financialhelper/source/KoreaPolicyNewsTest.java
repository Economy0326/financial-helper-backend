package com.financialhelper.source;

import org.jsoup.Jsoup;
import org.junit.jupiter.api.Test;
import java.net.URI;
import static org.assertj.core.api.Assertions.*;

class KoreaPolicyNewsTest {
    private static final URI MOBILE = URI.create("https://m.korea.kr/briefing/pressReleaseView.do?newsId=123456789");
    private static final String PAGE = """
            <link rel=canonical href="https://www.korea.kr/briefing/pressReleaseView.do?newsId=123456789">
            <div class=article_head><div class=info><a>금융위원회</a></div></div>
            <div class=article_body><div class=view_cont data-title=금융위원회>
            <p>원문 문단의 조건과 예외를 포함한 충분한 길이의 설명입니다.</p>
            <p class=remark_briefing>“이 자료는 금융위원회의 보도자료를 전재하여 제공함을 알려드립니다.”</p></div>
            <div class=law_copy_wrap><div class=kogl><div class=guide><div class=type>
            <img src="/images/common/open_type_01.png"><span>이 자료는 텍스트에 한하여 공공누리 제1유형(출처표시)의 조건에 따라 이용할 수 있습니다.</span>
            </div></div></div></div></div>
            """;

    @Test void checksPublisherEditionAndTextLicenseOnEveryRead() {
        assertThat(KoreaPolicyNews.reviewedText(Jsoup.parse(PAGE), MOBILE).text())
                .isEqualTo("원문 문단의 조건과 예외를 포함한 충분한 길이의 설명입니다.");
        var editorial=PAGE.replace("<p class=remark_briefing>",
                "<img role=presentation alt=''><p>문의: 안내센터 (02-000-0000)</p><p class=remark_briefing>");
        assertThat(KoreaPolicyNews.reviewedText(Jsoup.parse(editorial),MOBILE).text())
                .isEqualTo(KoreaPolicyNews.reviewedText(Jsoup.parse(PAGE),MOBILE).text());
        for (String changed : new String[]{PAGE.replace("123456789","223456789"),PAGE.replace("제1유형","제4유형"),
                PAGE.replace("01.png","02.png"),PAGE.replace("data-title=금융위원회","data-title=다른기관"),
                PAGE.replace("원문 문단","<img alt=절차>원문 문단")})
            assertThatThrownBy(() -> KoreaPolicyNews.reviewedText(Jsoup.parse(changed), MOBILE))
                    .isInstanceOfAny(IllegalArgumentException.class,SourceIngestionException.class);
    }
    @Test void onlyExactPolicyNewsHostPathAndQueryAreAllowed() {
        assertThat(KoreaPolicyNews.allowed(URI.create("https://www.korea.kr/news/policyNewsView.do?newsId=148960978"))).isTrue();
        for (String url : new String[]{"https://other.korea.kr/news/policyNewsView.do?newsId=148960978",
                "https://www.korea.kr/other?newsId=148960978", "https://www.korea.kr/news/policyNewsView.do?newsId=148960978&x=1",
                "http://www.korea.kr/news/policyNewsView.do?newsId=148960978"})
            assertThat(KoreaPolicyNews.allowed(URI.create(url))).isFalse();
    }

    @Test void requiresUniqueFscAgencyAndBody() {
        var doc = Jsoup.parse("<div class='article_head'><div class='info'>2025.01.01 <a>금융위원회<span>부처별 뉴스 이동</span></a></div></div><div class='article_body'><div class='view_cont'>본문</div></div>");
        assertThat(KoreaPolicyNews.select(doc)).isEqualTo(KoreaPolicyNews.BODY);
        assertThatThrownBy(() -> KoreaPolicyNews.select(Jsoup.parse("<div class='article_head'><div class='info'>다른 기관</div></div><div class='article_body'><div class='view_cont'>본문</div></div>"))).isInstanceOf(IllegalArgumentException.class);
        doc.selectFirst(".article_body").append("<div class='view_cont'>중복</div>");
        assertThatThrownBy(() -> KoreaPolicyNews.select(doc)).isInstanceOf(IllegalArgumentException.class);
    }
}
