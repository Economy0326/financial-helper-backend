package com.financialhelper.source;

import org.jsoup.Jsoup;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.io.ByteArrayInputStream;
import java.io.IOException;

/** Show only the eligible text so that a reviewer can compare it to the official edition. */
@Service
class PolicyNewsReview {
    record Preview(String text, int excludedFigures, String reviewedBodySha256, String reviewedEditionSha256,
                   String title, java.time.LocalDate published, String organization, String basisUrl, String reason) {}
    private final SourceContentFetcher fetcher;
    private final HtmlSourceDocumentParser parser;
    private final SourceUrlPolicy urls;
    private final OfficialSourceDomainRepository domains;

    PolicyNewsReview(@Qualifier("pinnedOfficialSourceContentFetcher") SourceContentFetcher fetcher,
                     SourceUrlPolicy urls, OfficialSourceDomainRepository domains, HtmlSourceDocumentParser parser) {
        this.parser = parser;
        this.fetcher = fetcher;
        this.urls = urls;
        this.domains = domains;
    }

    Preview preview(String url) {
        if (url == null || url.length() > 2000) throw KoreaPolicyNews.reviewRequired();
        var uri = urls.normalizeRegisteredUrl(url, "korea.kr");
        if (!KoreaPolicyNews.allowed(uri)
                || !domains.existsByDomainAndEnabledTrue("korea.kr")) throw KoreaPolicyNews.reviewRequired();
        var snapshot = new SourceIngestionData.Snapshot(null, "managed-source-review",
                KoreaPolicyNews.ISSUER, "korea.kr", uri.toString(), SourceAcquisitionType.HTML, null);
        var response = fetcher.fetch(snapshot);
        if (!Integer.valueOf(200).equals(response.httpStatus()) || !uri.toString().equals(response.resolvedUrl()))
            throw KoreaPolicyNews.reviewRequired();
        try (var bytes = new ByteArrayInputStream(response.originalContent())) {
            // Registration submits the decoded Jsoup HTML to the shared text extractor.
            var doc = Jsoup.parse(Jsoup.parse(bytes, null, uri.toString()).outerHtml());
            var root = doc.selectFirst(KoreaPolicyNews.select(doc));
            int figures = root.select("figure").size();
            var digest = KoreaPolicyNews.bodyFingerprint(root, uri);
            var text = KoreaPolicyNews.reviewedText(doc, uri, digest).text();
            var metadata = parser.parse(snapshot, response);
            if (metadata.title() == null || metadata.title().isBlank() || metadata.title().length() > 500
                    || metadata.publishedAt() == null) throw KoreaPolicyNews.reviewRequired();
            com.financialhelper.consultation.ConsultationInputPrivacy.requireSafe(metadata.title());
            return new Preview(text, figures, digest, KoreaPolicyNews.editionFingerprint(digest, metadata.title(), metadata.publishedAt()),
                    metadata.title(), metadata.publishedAt(), KoreaPolicyNews.ISSUER, uri.toString(), KoreaPolicyNews.TEXT_BASIS);
        } catch (DocumentHtmlText.UnsupportedArticle unsupported) {
            throw new SourceIngestionException("DOCUMENT_STRUCTURE_UNSUPPORTED", unsupported.getMessage());
        } catch (IOException | IllegalArgumentException invalid) {
            throw KoreaPolicyNews.reviewRequired();
        }
    }
}
