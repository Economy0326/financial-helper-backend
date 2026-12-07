package com.financialhelper.source;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Propagation;

import java.time.LocalDate;
import java.util.Locale;
import java.util.UUID;

/** Resolves registered HTML sources and fetches their content for review. */
@Service
public class TextOnlySourceRegistrationService {
    private final SourceRegistryRepository registries;
    private final SourceDocumentRepository documents;
    private final JdbcTemplate jdbc;
    private final OfficialSourceDomainRepository domains;
    private final SourceContentFetcher fetcher;
    private final HtmlSourceDocumentParser parser;
    private final SourceUrlPolicy urlPolicy;

    public TextOnlySourceRegistrationService(SourceRegistryRepository registries, SourceDocumentRepository documents,
            JdbcTemplate jdbc,
            OfficialSourceDomainRepository domains,
            @org.springframework.beans.factory.annotation.Qualifier("pinnedOfficialSourceContentFetcher") SourceContentFetcher fetcher,
            HtmlSourceDocumentParser parser, SourceUrlPolicy urlPolicy) {
        this.registries = registries; this.documents = documents; this.jdbc = jdbc;
        this.domains = domains; this.fetcher = fetcher; this.parser = parser; this.urlPolicy = urlPolicy;
    }

    /** Registry metadata only: does not fetch, store content, or decide usage rights. */
    @Transactional
    public RegistryCandidate registerCandidate(String domain, String url) {
        SourceReviewerService.requireReviewer(jdbc);
        if (domain == null || url == null || url.length() > 2000) throw failure("SOURCE_TEXT_REGISTRY_INVALID");
        String normalizedDomain = domain.strip().toLowerCase(java.util.Locale.ROOT);
        var organizations = jdbc.query("SELECT organization_name FROM official_source_domain WHERE domain=? AND enabled=true",
                (rs, n) -> rs.getString(1), normalizedDomain);
        if (organizations.size() != 1) throw failure("SOURCE_DOMAIN_DISABLED");
        String canonical;
        try { canonical = urlPolicy.normalizeRegisteredUrl(url.strip(), normalizedDomain).toASCIIString(); }
        catch (SourceIngestionException invalid) { throw failure(invalid.getCode()); }
        if ("korea.kr".equals(normalizedDomain) && !KoreaPolicyNews.allowed(java.net.URI.create(canonical)))
            throw failure("SOURCE_URL_NOT_ALLOWED");
        var rows = jdbc.query("SELECT id,enabled,acquisition_type,official_domain,canonical_url FROM source_registry WHERE lower(official_domain)=?",
                (rs, n) -> new RegistryRow(rs.getObject(1, UUID.class), rs.getBoolean(2), rs.getString(3), rs.getString(4), rs.getString(5)), normalizedDomain)
                .stream().filter(row -> {
                    try { return canonical.equals(urlPolicy.normalizeRegisteredUrl(row.url(), normalizedDomain).toASCIIString()); }
                    catch (SourceIngestionException invalid) { return false; }
                }).toList();
        if (rows.isEmpty()) {
            UUID id = UUID.randomUUID();
            jdbc.update("""
                    INSERT INTO source_registry(id,source_key,organization_name,official_domain,canonical_url,acquisition_type)
                    VALUES (?,?,?,?,?,'HTML') ON CONFLICT (canonical_url) DO NOTHING
                    """, id, "review-document-" + id.toString().replace("-", ""), organizations.getFirst(), normalizedDomain, canonical);
            rows = jdbc.query("SELECT id,enabled,acquisition_type,official_domain,canonical_url FROM source_registry WHERE canonical_url=?",
                    (rs, n) -> new RegistryRow(rs.getObject(1, UUID.class), rs.getBoolean(2), rs.getString(3), rs.getString(4), rs.getString(5)), canonical);
        }
        if (rows.size() != 1 || !rows.getFirst().enabled() || !"HTML".equals(rows.getFirst().type())
                || !normalizedDomain.equalsIgnoreCase(rows.getFirst().domain())) throw failure("SOURCE_TEXT_REGISTRY_INVALID");
        var source = rows.getFirst();
        var active = documents.findBySourceRegistry_IdAndStatus(source.id(), SourceDocumentStatus.ACTIVE).orElse(null);
        return new RegistryCandidate(source.id(), canonical, organizations.getFirst(), active == null ? null : active.getId());
    }

    private record RegistryRow(UUID id, boolean enabled, String type, String domain, String url) {}
    public record RegistryCandidate(UUID registryId, String officialUrl, String organization, UUID documentId) {}

    /** Fetch only a registered URL, without holding a database transaction over HTTPS. */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public FetchedRegistration fetchRegistered(UUID registryId, boolean storageApproved, boolean privacyReviewed, boolean thirdPartyReviewed) {
        SourceReviewerService.requireReviewer(jdbc);
        if (!storageApproved || !privacyReviewed || !thirdPartyReviewed) throw failure("SOURCE_TEXT_REVIEW_REQUIRED");
        return fetchCandidate(registryId);
    }

    /** No document, HTML, claim, or rights decision is persisted or returned. */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public CandidateMetadata previewCandidate(UUID registryId) {
        SourceReviewerService.requireReviewer(jdbc);
        var candidate = fetchCandidate(registryId);
        var current = registries.findById(registryId).orElseThrow(() -> failure("SOURCE_NOT_FOUND"));
        if (!current.isEnabled() || !candidate.snapshot().equals(SourceIngestionData.Snapshot.from(current))
                || !domains.existsByDomainAndEnabledTrue(current.getOfficialDomain())) throw failure("SOURCE_REGISTRY_CHANGED");
        SourceReviewerService.requireReviewer(jdbc);
        var dom = Jsoup.parse(candidate.html());
        boolean typeOne = hasTypeOneTextLicense(candidate.snapshot().officialDomain(), dom);
        return new CandidateMetadata(candidate.title(), candidate.publishedAt(), candidate.snapshot().canonicalUrl(),
                "NOT_REVIEWED", typeOne ? "PUBLIC_NURI_TYPE_1_TEXT" : "UNVERIFIED",
                typeOne ? policyPreviewHash(candidate) : null);
    }

    FetchedRegistration fetchCandidate(UUID registryId) {
        var registry = registries.findById(registryId).orElseThrow(() -> failure("SOURCE_NOT_FOUND"));
        if (!registry.isEnabled() || registry.getAcquisitionType() != SourceAcquisitionType.HTML
                || !domains.existsByDomainAndEnabledTrue(registry.getOfficialDomain())) throw failure("SOURCE_TEXT_REGISTRY_INVALID");
        var snapshot = SourceIngestionData.Snapshot.from(registry);
        if ("korea.kr".equalsIgnoreCase(snapshot.officialDomain()) && !KoreaPolicyNews.allowed(java.net.URI.create(snapshot.canonicalUrl())))
            throw failure("SOURCE_URL_NOT_ALLOWED");
        var fetched = fetcher.fetch(snapshot);
        if (fetched.httpStatus() == null || fetched.httpStatus() != 200
                || !snapshot.canonicalUrl().equals(fetched.resolvedUrl())) throw failure("SOURCE_URL_REVIEW_REQUIRED");
        Document dom;
        try (var bytes = new java.io.ByteArrayInputStream(fetched.originalContent())) {
            dom = Jsoup.parse(bytes, null, fetched.resolvedUrl());
        } catch (java.io.IOException invalid) {
            throw new SourceIngestionException("SOURCE_HTML_PARSE_FAILED", "Could not inspect official HTML", invalid);
        }
        if (isUnavailableHtml(dom, fetched.resolvedUrl())) throw failure("SOURCE_ERROR_PAGE");
        var parsed = parser.parse(snapshot, fetched);
        return new FetchedRegistration(snapshot, dom.outerHtml(), parsed.title(), parsed.publishedAt());
    }

    private static boolean isUnavailableHtml(Document html, String resolvedUrl) {
        String title = html.title().toLowerCase(Locale.ROOT);
        String url = java.net.URI.create(resolvedUrl).getPath().toLowerCase(Locale.ROOT);
        return html.selectFirst("input[type=password], meta[http-equiv=refresh]") != null || title.contains("시스템 점검")
                || title.contains("서비스 점검") || title.contains("접근 오류")
                || title.contains("로그인") || title.contains("접근 제한") || title.contains("404")
                || title.contains("maintenance") || title.contains("login") || title.startsWith("error")
                || url.contains("/sorry/") || url.matches(".*/(?:login|signin)(?:[./].*)?");
    }

    public record FetchedRegistration(SourceIngestionData.Snapshot snapshot, String html, String title, LocalDate publishedAt) {}
    public record CandidateMetadata(String title, LocalDate publishedAt, String officialUrl, String usageStatus, String licenseType, String previewSha256) {}

    static String policyPreviewHash(FetchedRegistration fetched) {
        var dom = Jsoup.parse(fetched.html());
        var root = dom.selectFirst(KoreaPolicyNews.select(dom));
        var license = dom.selectFirst(".kogl .guide .type");
        if (root == null || license == null) throw new IllegalArgumentException("preview unavailable");
        return SourceHashing.sha256(String.join("\n", fetched.snapshot().canonicalUrl(), fetched.title(),
                String.valueOf(fetched.publishedAt()), license.text(), root.outerHtml()));
    }

    static boolean hasTypeOneTextLicense(String domain, org.jsoup.nodes.Document dom) {
        var marks = dom.select(".kogl .guide .type");
        String license = marks.size() == 1 ? marks.first().text().replaceAll("\\s+", " ") : "";
        return "korea.kr".equalsIgnoreCase(domain) && license.contains("텍스트에 한하여")
                && license.contains("공공누리 제1유형") && license.contains("출처표시");
    }

    /** Reviewer-only, in-memory inspection; this does not create a document or rights decision. */
    public StructuredTablePreview.Result previewTables(UUID registryId, String html) {
        SourceReviewerService.requireReviewer(jdbc);
        if (html == null || html.isBlank() || html.length() > 2_000_000) throw failure("SOURCE_TEXT_REVIEW_REQUIRED");
        var registry = registries.findById(registryId).orElseThrow(() -> failure("SOURCE_NOT_FOUND"));
        if (!registry.isEnabled() || registry.getAcquisitionType() != SourceAcquisitionType.HTML) throw failure("SOURCE_TEXT_REGISTRY_INVALID");
        var dom = Jsoup.parse(html);
        String selector = registry.getContentSelector();
        if ("fsc.go.kr".equalsIgnoreCase(registry.getOfficialDomain())) {
            try { selector = FscHtmlBodySelector.select(dom); }
            catch (IllegalArgumentException ex) { throw failure("SOURCE_TEXT_SELECTOR_AMBIGUOUS"); }
        }
        if ("korea.kr".equalsIgnoreCase(registry.getOfficialDomain())) {
            try { selector = KoreaPolicyNews.select(dom); }
            catch (IllegalArgumentException ex) { throw failure("SOURCE_TEXT_SELECTOR_AMBIGUOUS"); }
        }
        if (selector == null || selector.isBlank() || dom.select(selector).size() != 1) throw failure("SOURCE_TEXT_SELECTOR_AMBIGUOUS");
        return new StructuredTablePreview().extract(dom.selectFirst(selector));
    }

    private static SourceReviewException failure(String code) { return new SourceReviewException(HttpStatus.CONFLICT, code); }

}
