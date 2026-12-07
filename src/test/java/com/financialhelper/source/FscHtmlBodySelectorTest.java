package com.financialhelper.source;

import org.jsoup.Jsoup;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class FscHtmlBodySelectorTest {
    @Test void selectsOnlySingleArticleBody() {
        String html = "<nav>합성 메뉴</nav><div class='body'><div class='cont'><p>합성 정책은 다음 조건에 따라 적용됩니다.</p></div></div><footer>합성 주변 정보</footer>";
        assertThat(DocumentHtmlText.extract(html).text()).isEqualTo("합성 정책은 다음 조건에 따라 적용됩니다.");
    }

    @Test void rejectsAnArticleWithImageOnlyEvidence() {
        String html = "<div class='body'><div class='cont'><p>합성 정책은 다음 조건에 따라 적용됩니다.</p><figure><img src='x'><figcaption>조건표</figcaption></figure></div></div>";
        assertThatThrownBy(() -> DocumentHtmlText.extract(html)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void rejectsMissingOrMultipleBodies() {
        assertThatThrownBy(() -> FscHtmlBodySelector.select(Jsoup.parse("<div>empty</div>"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> FscHtmlBodySelector.select(Jsoup.parse("<div class='body'><div class='cont'>a</div><div class='cont'>b</div></div>"))).isInstanceOf(IllegalArgumentException.class);
    }
}
