package com.financialhelper.source;

import org.jsoup.Jsoup;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.io.ByteArrayInputStream;
import java.io.IOException;

/** Show only the eligible text so that a reviewer can compare it to the official edition. */
@Service
class PolicyNewsReview {
    record Preview(String text, int excludedFigures, String reviewedBodySha256) {}
    private final SourceContentFetcher fetcher;
    private final SourceUrlPolicy urls;
    private final OfficialSourceDomainRepository domains;

    PolicyNewsReview(@Qualifier("pinnedOfficialSourceContentFetcher") SourceContentFetcher fetcher,
                     SourceUrlPolicy urls, OfficialSourceDomainRepository domains) {
        this.fetcher = fetcher;
        this.urls = urls;
        this.domains = domains;
    }

    Preview preview(String url) {
        if (url == null || url.length() > 2000) throw KoreaPolicyNews.reviewRequired();
        var uri = urls.normalizeRegisteredUrl(url, "korea.kr");
        if (!KoreaPolicyNews.allowed(uri) || KoreaPolicyNews.mobilePress(uri)
                || !domains.existsByDomainAndEnabledTrue("korea.kr")) throw KoreaPolicyNews.reviewRequired();
        var response = fetcher.fetch(new SourceIngestionData.Snapshot(null, "managed-source-review",
                KoreaPolicyNews.ISSUER, "korea.kr", uri.toString(), SourceAcquisitionType.HTML, null));
        if (!Integer.valueOf(200).equals(response.httpStatus()) || !uri.toString().equals(response.resolvedUrl()))
            throw KoreaPolicyNews.reviewRequired();
        try (var bytes = new ByteArrayInputStream(response.originalContent())) {
            // Registration submits the decoded Jsoup HTML to the shared text extractor.
            var doc = Jsoup.parse(Jsoup.parse(bytes, null, uri.toString()).outerHtml());
            var root = doc.selectFirst(KoreaPolicyNews.select(doc));
            int figures = root.select("figure").size();
            var digest = KoreaPolicyNews.bodyFingerprint(root, uri);
            var text = KoreaPolicyNews.reviewedText(doc, uri, digest).text();
            return new Preview(text, figures, digest);
        } catch (IOException | IllegalArgumentException invalid) {
            throw KoreaPolicyNews.reviewRequired();
        }
    }
}
