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
    static String previewPage() {
        return PAGE.replace("<link rel=canonical", "<meta property='og:title' content='검증용 제목'><link rel=canonical")
                .replace("<div class=info>", "<div class=info>2026.06.01 ")
                .replace("원문 문단의 조건과 예외를 포함한 충분한 길이의 설명입니다.", "조건과 예외를 원문에서 확인합니다. ".repeat(12));
    }

    @Test void previewDerivesItsRightsAndMetadataFromTheFetchedEdition() {
        var domains = org.mockito.Mockito.mock(OfficialSourceDomainRepository.class);
        org.mockito.Mockito.when(domains.existsByDomainAndEnabledTrue("korea.kr")).thenReturn(true);
        String content = previewPage();
        var html = new java.util.concurrent.atomic.AtomicReference<>(content);
        var review = new PolicyNewsReview(source -> new SourceIngestionData.Fetched(MOBILE.toString(),
                "text/html", null, null, html.get().getBytes(java.nio.charset.StandardCharsets.UTF_8),
                java.time.OffsetDateTime.now(), 200), new SourceUrlPolicy(), domains, new HtmlSourceDocumentParser());
        var preview = review.preview(MOBILE + "&utm_source=chatgpt.com");
        assertThat(preview.title()).isEqualTo("검증용 제목");
        assertThat(preview.published()).isEqualTo(java.time.LocalDate.of(2026,6,1));
        assertThat(preview.organization()).isEqualTo(KoreaPolicyNews.ISSUER);
        assertThat(preview.basisUrl()).isEqualTo(MOBILE.toString());
        assertThat(preview.reason()).contains("제1유형");
        html.set(content.replace("제1유형", "제2유형"));
        assertThatThrownBy(() -> review.preview(MOBILE.toString())).isInstanceOfSatisfying(SourceIngestionException.class,
                error -> assertThat(error.getCode()).isEqualTo("DOCUMENT_SYNDICATION_REVIEW_REQUIRED"));
        html.set(content.replace("<p class=remark_briefing>", "<table><tr><td>구간</td><td>예외</td></tr></table><p class=remark_briefing>"));
        assertThatThrownBy(() -> review.preview(MOBILE.toString())).isInstanceOfSatisfying(SourceIngestionException.class,
                error -> assertThat(error.getCode()).isEqualTo("DOCUMENT_STRUCTURE_UNSUPPORTED"));
        html.set(content.replace("2026.06.01", "2026.06.02"));
        assertThat(review.preview(MOBILE.toString()).reviewedEditionSha256()).isNotEqualTo(preview.reviewedEditionSha256());
    }

    @Test void mobilePreviewIsBoundToOriginalBodyAndMetadata() {
        var dom = Jsoup.parse(PAGE);
        var digest = KoreaPolicyNews.bodyFingerprint(dom.selectFirst(KoreaPolicyNews.BODY), MOBILE);
        assertThat(KoreaPolicyNews.reviewedText(dom, MOBILE, digest).text()).contains("조건과 예외");
        assertThatThrownBy(() -> KoreaPolicyNews.reviewedText(Jsoup.parse(PAGE.replace("조건과", "수정된 조건과")), MOBILE, digest))
                .isInstanceOf(SourceIngestionException.class);
        var date = java.time.LocalDate.of(2026, 1, 1);
        var edition = KoreaPolicyNews.editionFingerprint(digest, "제목", date);
        assertThat(KoreaPolicyNews.editionFingerprint(digest, "변경된 제목", date)).isNotEqualTo(edition);
        assertThat(KoreaPolicyNews.editionFingerprint(digest, "제목", date.plusDays(1))).isNotEqualTo(edition);
    }

    @Test void desktopEditionRequiresMatchingReviewAndUnambiguousFigure() {
        var url=URI.create("https://www.korea.kr/news/policyNewsView.do?newsId=123456789");
        var figure="<div class=imageWrap><figure><span class=imageSpan><img src='/photo.jpg' alt='장면'></span>"
                +"<figcaption class=captions><b>장면</b></figcaption></figure></div>";
        var page=PAGE.replace("/briefing/pressReleaseView.do",url.getPath())
                .replace("class=law_copy_wrap","class=article_footer")
                .replace("<div class=kogl>","<div class=kogl_wrap><div class=kogl>")
                .replace("/images/common/","/images/v5/common/")
                .replace("금융위원회</a>","금융위원회<i>부처별 뉴스 이동</i></a>")
                .replaceAll("<p class=remark_briefing>.*?</p>",figure);
        var dom=Jsoup.parse(page);
        var digest=KoreaPolicyNews.bodyFingerprint(dom.selectFirst(KoreaPolicyNews.BODY),url);
        assertThat(KoreaPolicyNews.reviewedText(dom,url,digest).text())
                .isEqualTo("원문 문단의 조건과 예외를 포함한 충분한 길이의 설명입니다.");
        for (var changed: java.util.List.of(page.replace("photo.jpg","new.jpg"), page.replace("원문 문단","다른 문단"),
                page.replace("제1유형","제4유형"),page.replace("금융위원회<i>","다른기관<i>"),
                page.replace("123456789","987654321"))) {
            assertThatThrownBy(()->KoreaPolicyNews.reviewedText(Jsoup.parse(changed),url,digest))
                    .isInstanceOfAny(IllegalArgumentException.class,SourceIngestionException.class);
        }
        assertThatThrownBy(()->KoreaPolicyNews.reviewedText(Jsoup.parse(page),url))
                .isInstanceOf(SourceIngestionException.class);
        var ambiguous=Jsoup.parse(page.replace("<b>장면</b>","<b>도표에만 있는 절차</b>"));
        var approved=KoreaPolicyNews.bodyFingerprint(ambiguous.selectFirst(KoreaPolicyNews.BODY),url);
        assertThatThrownBy(()->KoreaPolicyNews.reviewedText(ambiguous,url,approved))
                .isInstanceOf(SourceIngestionException.class);
        assertThatThrownBy(()->KoreaPolicyNews.reviewedText(Jsoup.parse(page.replace(figure,"")),url,digest))
                .isInstanceOf(SourceIngestionException.class);
        var referenced=Jsoup.parse(page.replace("src='/photo.jpg'","usemap='#steps' src='/photo.jpg'"));
        var mapDigest=KoreaPolicyNews.bodyFingerprint(referenced.selectFirst(KoreaPolicyNews.BODY),url);
        assertThatThrownBy(()->KoreaPolicyNews.reviewedText(referenced,url,mapDigest))
                .isInstanceOf(SourceIngestionException.class);
        assertThat(KoreaPolicyNews.reviewedText(Jsoup.parse(page.replace(figure,"")),url).text())
                .contains("조건과 예외");
    }

    @Test void generalContactLabelCanFollowTheColonOnlyInAnEditorialFooter() {
        var url=URI.create("https://www.korea.kr/news/policyNewsView.do?newsId=123456789");
        String page=previewPage().replace("/briefing/pressReleaseView.do",url.getPath())
                .replace("class=law_copy_wrap","class=article_footer")
                .replace("<div class=kogl>","<div class=kogl_wrap><div class=kogl>")
                .replace("/images/common/","/images/v5/common/")
                .replaceAll("<p class=remark_briefing>.*?</p>","FOOTER");
        var plain=KoreaPolicyNews.reviewedText(Jsoup.parse(page.replace("FOOTER","")),url);
        String desks="<p>문의: 안내기관 정보ICT운영팀(02-0000-0000), 안내기관 공동대응단(044-000-0000)</p>";
        assertThat(KoreaPolicyNews.reviewedText(Jsoup.parse(page.replace("FOOTER",desks)),url)).isEqualTo(plain);
        String regional = "문의: 안내기관 기록관리실(044-000-0000)";
        for (String layout : java.util.List.of("<div>"+regional+"</div>", "<p>"+regional+"<br></p>",
                "<p>"+regional+"</p><br>\n<br>")) {
            assertThat(KoreaPolicyNews.reviewedText(Jsoup.parse(page.replace("FOOTER",layout)),url)).isEqualTo(plain);
        }
        for (String layout : java.util.List.of("<div>"+regional+"</div><br><p>적용 기한</p>",
                "<div>"+regional+"<br>예외가 있습니다</div>", "<div>"+regional+"</div> 별도 조건",
                "<div>문의: 독서실(044-000-0000)</div>", "<div>"+regional.replace("044-", "010-")+"</div>", "<div>"+regional+"</div><br id='note'>")) {
            assertThatThrownBy(() -> KoreaPolicyNews.reviewedText(Jsoup.parse(page.replace("FOOTER",layout)),url))
                    .isInstanceOfAny(com.financialhelper.consultation.UnsafeConsultationInputException.class,IllegalArgumentException.class);
        }
        for (var unsafe:java.util.List.of(desks.replace("문의", "신청"), desks+"<p>적용 예외</p>",
                desks.replace("정보ICT운영팀", "작성자"), desks.replace("044-", "010-"),
                desks.replace("공동대응단", "단체협회"), desks.replace("</p>", " 신청 마감</p>"),
                desks.replace("정보ICT운영팀", "신청 기간 연장 시 정보ICT운영팀"))) {
            assertThatThrownBy(() -> KoreaPolicyNews.reviewedText(Jsoup.parse(page.replace("FOOTER",unsafe)),url))
                    .isInstanceOfAny(com.financialhelper.consultation.UnsafeConsultationInputException.class,IllegalArgumentException.class);
        }
        for (var label:java.util.List.of("(총괄)", "&lt;총괄&gt;")) {
            String footer="<p>문의 : "+label+"안내기관 담당부서팀(02-0000-0000)</p>";
            var extracted=KoreaPolicyNews.reviewedText(Jsoup.parse(page.replace("FOOTER",footer)),url);
            assertThat(extracted).isEqualTo(plain);
            for (var unsafe:java.util.List.of(footer+"<p>다음 조건</p>", footer.replace("문의", "신청"),
                    footer.replace("</p>", " 기한 내 신청</p>"), footer.replace("담당부서팀","작성자"),
                    footer.replace("02-0000-0000","010-0000-0000"))) {
                assertThatThrownBy(() -> KoreaPolicyNews.reviewedText(Jsoup.parse(page.replace("FOOTER",unsafe)),url))
                        .isInstanceOfAny(com.financialhelper.consultation.UnsafeConsultationInputException.class,IllegalArgumentException.class);
            }
        }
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
