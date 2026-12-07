package com.financialhelper.source;

import org.jsoup.Jsoup;
import org.junit.jupiter.api.Test;
import java.net.URI;
import static org.assertj.core.api.Assertions.*;

class KoreaPolicyNewsTest {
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
