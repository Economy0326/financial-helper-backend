package com.financialhelper.source;

import org.jsoup.nodes.Document;
import java.net.URI;

/** Narrow boundary for FSC-labelled policy-news pages, not a general korea.kr crawler. */
final class KoreaPolicyNews {
    static final String BODY = ".article_body .view_cont";
    static boolean allowed(URI uri) {
        return uri != null && "https".equalsIgnoreCase(uri.getScheme())
                && (mobilePress(uri) || "www.korea.kr".equalsIgnoreCase(uri.getHost())
                    && "/news/policyNewsView.do".equals(uri.getRawPath()))
                && uri.getRawQuery() != null && uri.getRawQuery().matches("newsId=[0-9]{9}")
                && uri.getFragment() == null && uri.getUserInfo() == null && (uri.getPort() == -1 || uri.getPort() == 443);
    }

    static boolean mobilePress(URI uri) {
        return "m.korea.kr".equalsIgnoreCase(uri.getHost())
                && "/briefing/pressReleaseView.do".equals(uri.getRawPath());
    }

    static final String TEXT_BASIS = "공식 판본 본문 텍스트의 공공누리 제1유형(출처표시). 사진·첨부 제외.";
    static String editionFingerprint(String body, String title, java.time.LocalDate date) {
        return SourceHashing.sha256(body + "\n" + date + "\n" + title.strip());
    }

    static final String ISSUER = "금융위원회";

    static DocumentHtmlText reviewedText(Document doc, URI fetched) {
        return reviewedText(doc, fetched, null);
    }

    static DocumentHtmlText reviewedText(Document doc, URI fetched, String reviewedBody) {
        if (!allowed(fetched))
            throw new IllegalArgumentException("Unsupported policy briefing URL");
        var canonical = doc.select("link[rel=canonical]");
        String expected = "https://www.korea.kr" + fetched.getRawPath() + "?" + fetched.getRawQuery();
        var authors = doc.select(".article_head .info a");
        var root = doc.select(select(doc)).first();
        boolean press = mobilePress(fetched);
        var license = doc.select(press ? ".law_copy_wrap .kogl .guide .type"
                : ".article_footer .kogl_wrap .kogl .guide .type");
        String licenseImage = press ? "/images/common/open_type_01.png" : "/images/v5/common/open_type_01.png";
        if (canonical.size() != 1 || !expected.equals(canonical.first().attr("href"))
                || authors.size() != 1 || !ISSUER.equals(press ? authors.first().text() : authors.first().ownText())
                || (press && !ISSUER.equals(root.attr("data-title"))) || license.size() != 1
                || license.first().select("img").size() != 1
                || !licenseImage.equals(license.first().selectFirst("img").attr("src"))
                || !"이 자료는 텍스트에 한하여 공공누리 제1유형(출처표시)의 조건에 따라 이용할 수 있습니다."
                    .equals(license.first().select("span").text()))
            throw reviewRequired();
        if (reviewedBody != null && !bodyFingerprint(root, fetched).equals(reviewedBody)) throw reviewRequired();
        if (press) {
            var notes = root.select("p.remark_briefing");
            if (notes.size() != 1 || !notes.text().equals("“이 자료는 " + ISSUER + "의 보도자료를 전재하여 제공함을 알려드립니다.”"))
                throw reviewRequired();
            notes.remove();
        } else {
            removeReviewedFigures(root, fetched, reviewedBody);
        }
        if (press) root.select(".law_copy_wrap,.area_page,.view_opt").remove();
        // Both the accessible name and the declared role must identify a decoration.
        // An illustration, figure caption or link can carry steps that the text omits.
        for (var image : root.select("img[role=presentation][alt]")) {
            if (image.attr("alt").isEmpty() && !image.hasAttr("title") && !image.hasAttr("longdesc")
                    && image.attributes().asList().stream().noneMatch(a -> a.getKey().startsWith("aria-"))
                    && image.closest("figure,table,a,picture")==null) image.remove();
        }
        var last=root.lastElementChild();
        if (last!=null && last.is("p") && last.children().isEmpty()
                && root.childNodes().stream().skip(last.siblingIndex()+1L)
                        .allMatch(n -> n instanceof org.jsoup.nodes.TextNode t && t.isBlank())
                && (press ? last.text().matches("문의\\s*[:：]\\s*[가-힣 ]{1,50}(?:과|팀|센터)\\s*\\(0[0-9]{1,2}-[0-9]{3,4}-[0-9]{4}\\)")
                    : NEWS_CONTACT.matcher(last.text()).matches() || GENERAL_DESK.matcher(last.text()).matches()
                            || REGIONAL_DESK.matcher(last.text()).matches()))
            last.remove();
        else if (!press) removePlainRegionalContact(root);
        return DocumentHtmlText.extractRoot(root, BODY);
    }

    // A publisher may end an otherwise plain contact line with bare HTML line breaks.
    // Ignore only those breaks and blank text; a sibling clause must stay in the article.
    private static void removePlainRegionalContact(org.jsoup.nodes.Element root) {
        var node = root.lastChild();
        while (node instanceof org.jsoup.nodes.TextNode text && text.isBlank()
                || node instanceof org.jsoup.nodes.Element e && e.is("br") && e.attributesSize() == 0) {
            node = node.previousSibling();
        }
        if (node instanceof org.jsoup.nodes.Element line && line.is("p,div") && line.attributesSize() == 0
                && line.childNodes().stream().allMatch(child -> child instanceof org.jsoup.nodes.TextNode
                    || child instanceof org.jsoup.nodes.Element br && br.is("br") && br.attributesSize() == 0)
                && REGIONAL_DESK.matcher(line.text()).matches()) {
            line.remove();
        }
    }

    private static java.util.regex.Pattern contactLine(String label, String office, String areaCode) {
        String desk = office + "\\s*\\(" + areaCode
                + "-[0-9]{3,4}-[0-9]{4}(?:,\\s*[0-9]{4})*\\)";
        return java.util.regex.Pattern.compile(label + desk + "(?:\\s*,\\s*" + desk + ")*");
    }
    private static final String DEPARTMENT = "[가-힣 ]{1,60}(?:과|팀|센터|처|국|부)";
    private static final java.util.regex.Pattern NEWS_CONTACT = contactLine("문의(?:\\(총괄\\))?\\s*[:：]\\s*", DEPARTMENT, "0[0-9]{1,2}");
    private static final java.util.regex.Pattern GENERAL_DESK = contactLine(
            "문의\\s*[:：]\\s*(?:\\(총괄\\)|<총괄>)\\s*", DEPARTMENT, "(?:02|0[3-6][1-5])");
    private static final String INSTITUTION = "[가-힣]{1,24}(?:회|원|부|처|청|공사|공단|은행|기관) +";
    private static final String OFFICE_NAME = "[가-힣]{1,24}(?:[A-Z]{2,5}[가-힣]{1,20})?";
    // Allow a department's embedded initialism only on a complete regional office phone line.
    private static final java.util.regex.Pattern REGIONAL_DESK = contactLine(
            "문의\\s*[:：]\\s*",
            "(?:(?:" + INSTITUTION + ")?" + OFFICE_NAME + "(?:과|팀|센터|처|국|부|대응단|지원단)"
                    + "|" + INSTITUTION + OFFICE_NAME + "실)",
            "(?:02|03[1-3]|04[1-4]|05[1-5]|06[1-4])");

    // The reviewer attests that the text stands on its own in this edition.
    // A photo credit or matching alt text alone says nothing about omitted conditions.
    static String bodyFingerprint(org.jsoup.nodes.Element root, URI uri) {
        return SourceHashing.sha256(uri.toASCIIString() + "\n" + root.outerHtml());
    }

    private static void removeReviewedFigures(org.jsoup.nodes.Element root, URI uri, String reviewedBody) {
        var wrappers = root.children().stream().filter(e -> e.is("div.imageWrap")).toList();
        if (wrappers.isEmpty()) return;
        if (reviewedBody == null) throw reviewRequired();
        for (var wrap : wrappers) {
            if (!wrap.select("[usemap],[longdesc],[aria-describedby],map").isEmpty()) throw reviewRequired();
            var figures = wrap.children();
            if (!wrap.ownText().isBlank() || figures.size() != 1 || !figures.first().is("figure")) throw reviewRequired();
            var figure = figures.first();
            var parts = figure.children();
            if (!figure.ownText().isBlank() || parts.size()!=2 || !parts.get(0).is("span.imageSpan")
                    || !parts.get(1).is("figcaption.captions")) throw reviewRequired();
            var span=parts.first();
            var caption=parts.last();
            if (!span.ownText().isBlank() || span.childrenSize()!=1 || !span.child(0).is("img[src][alt]")
                    || !caption.select("*").stream().allMatch(e -> e==caption || e.is("b,strong,em,span,i"))
                    || caption.text().isBlank() || !caption.text().equals(span.child(0).attr("alt").strip()))
                throw reviewRequired();
            wrap.remove();
        }
    }

    static SourceIngestionException reviewRequired() {
        return new SourceIngestionException("DOCUMENT_SYNDICATION_REVIEW_REQUIRED",
                "Syndicated edition, author or text licence could not be confirmed");
    }
    static String select(Document doc) {
        var info = doc.select(".article_head .info");
        boolean agency = info.size() == 1 && info.first().select("a").stream()
                .anyMatch(a -> a.text().replaceAll("\\s+", "").matches("금융위원회(?:부처별뉴스이동)?"));
        if (!agency || doc.select(BODY).size() != 1)
            throw new IllegalArgumentException("Policy-news agency or body could not be verified");
        return BODY;
    }
    private KoreaPolicyNews() {}
}
