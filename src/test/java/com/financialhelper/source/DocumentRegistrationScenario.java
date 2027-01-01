package com.financialhelper.source;

import com.financialhelper.account.AccountPrincipal;
import com.financialhelper.account.AccountProvider;
import com.financialhelper.account.AccountSessionService;
import org.jsoup.Jsoup;
import org.springframework.context.ApplicationContext;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** Run only on an isolated fixture database. Shared by the Spring test and standalone verification. */
final class DocumentRegistrationScenario {
    private final JdbcTemplate db;
    private final TextOnlySourceRegistrationService legacy;
    private final SourceRegistryRepository registries;
    private final SourceChunkRepository chunks;
    private final DocumentUsageReviewService usage;
    private final DocumentChunkRegistrationService service;
    private final AccountPrincipal principal;
    private final String key = UUID.randomUUID().toString();
    private final DocumentChunkRegistrationService.Permission grant = new DocumentChunkRegistrationService.Permission(
            "https://fsc.go.kr/synthetic-permission", "합성 문서 저장 및 추출 시연", true, true, true);

    DocumentRegistrationScenario(ApplicationContext app) {
        db = app.getBean(JdbcTemplate.class);
        service = app.getBean(DocumentChunkRegistrationService.class);
        legacy = app.getBean(TextOnlySourceRegistrationService.class);
        registries = app.getBean(SourceRegistryRepository.class);
        chunks = app.getBean(SourceChunkRepository.class);
        usage = app.getBean(DocumentUsageReviewService.class);
        var account = app.getBean(AccountSessionService.class).createSession(AccountProvider.NAVER, key, "시연").account();
        db.update("insert into source_reviewer_grant(account_id,granted_by) values (?,'synthetic')", account.getId());
        principal = new AccountPrincipal(account.getId(), AccountProvider.NAVER, key);
    }

    void verify() throws Exception {
        login();
        try {
            for (String name : List.of("01-bridge","02-harbor","03-orbit","04-forest","05-lamp","06-wave")) {
                var input = fixture(name);
                var result = service.register(input, grant, null);
                check(result.outcome() == SourceIngestionResult.Outcome.CREATED && result.version() == 1);
                UUID id = result.documentId();
                String text = db.queryForObject("select normalized_content from source_document where id=?", String.class, id);
                var stored = chunks.findAllBySourceDocument_IdOrderBySequenceAsc(id);
                check(stored.size() == result.chunks() && !stored.isEmpty());
                var mapper = tools.jackson.databind.json.JsonMapper.builder().build();
                int min = Integer.MAX_VALUE, max = 0;
                int tableChunks = 0;
                for (var chunk : stored) {
                    check(chunk.getBody().equals(text.substring(chunk.getSourceStartOffset(), chunk.getSourceEndOffset())));
                    check(SourceHashing.sha256(chunk.getBody()).equals(chunk.getBodySha256()));
                    check(chunk.getReviewStatus() == SourceChunkReviewStatus.PENDING);
                    var metadata = mapper.readTree(chunk.getRepresentationMetadataJson());
                    if (!metadata.path("tableContext").isEmpty()) {
                        tableChunks++;
                        var spans = metadata.path("tableContext");
                        check(spans.size() == 3);
                        var first = spans.get(0);
                        var last = spans.get(2);
                        check(text.substring(first.path("start").asInt(), first.path("end").asInt()).contains("단위"));
                        check(text.substring(last.path("start").asInt(), last.path("end").asInt()).startsWith("※"));
                    }
                    int tokens = metadata.path("inputTokens").asInt();
                    check(tokens > 0 && tokens <= 600);
                    min = Math.min(min, tokens);
                    max = Math.max(max, tokens);
                }
                if (name.equals("04-forest")) check(tableChunks >= 2);
                check(count("select count(*) from document_search_member m join source_chunk c on c.id=m.chunk_id where c.source_document_id=?", id) == 0);
                check(count("select count(*) from eligible_document_search_chunk where document_id=?", id) == 0);
                check(count("select count(*) from source_text_registration where source_document_id=? and submitted_html_sha256=? and stored_text_sha256=?",
                        id, SourceHashing.sha256(input.html()), SourceHashing.sha256(text)) == 1);
                check(count("select count(*) from source_document where id=? and raw_sha256=? and original_content=convert_to(normalized_content,'UTF8') and title=? and published_at=?",
                        id, SourceHashing.sha256(text), input.title(), input.publishedAt()) == 1);
                var retry = service.register(withHtml(input,input.html().replace("상단 메뉴","다른 메뉴")), grant, id);
                check(retry.documentId().equals(id) && retry.outcome() == SourceIngestionResult.Outcome.UNCHANGED);
                check(count("select count(*) from source_chunk where source_document_id=?", id) == stored.size());
                System.out.printf("Synthetic document %s: %d chunks, %d..%d input tokens%n", name, stored.size(), min, max);
                if (name.equals("01-bridge")) verifyChanges(input, id);
            }
            var duplicate = fixture("05-lamp");
            expect(SourceReviewException.class, () -> service.register(duplicate, grant, null));
            // Race two registrations of the same new edition, distinct from the cross-URL duplicate above.
            concurrentRegistration(withHtml(duplicate, duplicate.html().replace("<h2>자격 기준</h2>", "<h2>동시 등록 시연</h2>")));
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private void verifyChanges(TextOnlySourceRegistrationService.FetchedRegistration first, UUID id) {
        var changed = withHtml(first, first.html().replace("서류를 준비합니다", "새 양식을 준비합니다"));
        var second = service.register(changed, grant, id);
        check(second.version() == 2 && !second.documentId().equals(id));
        check(count("select count(*) from source_document where id=? and status='SUPERSEDED'", id) == 1);
        expect(SourceReviewException.class, () -> service.register(first, grant, id));
        String marker = "FAIL" + key.replace("-", "");
        String constraint = "fixture_" + key.replace("-", "");
        db.execute("alter table source_chunk add constraint " + constraint + " check (position('" + marker + "' in body)=0) not valid");
        try {
            var broken = withHtml(changed, changed.html().replace("접수 내역을 확인합니다", marker));
            expect(DataIntegrityViolationException.class, () -> service.register(broken, grant, second.documentId()));
        } finally {
            db.execute("alter table source_chunk drop constraint " + constraint);
        }
        check(count("select count(*) from source_document where source_registry_id=?", first.snapshot().sourceRegistryId()) == 2);
        check(count("select count(*) from source_document where id=? and status='ACTIVE'", second.documentId()) == 1);
        expect(SourceReviewException.class, () -> service.register(first,
                new DocumentChunkRegistrationService.Permission(grant.basisUrl(), grant.reason(), false, true, true), second.documentId()));
        SecurityContextHolder.clearContext();
        try {
            expect(SourceReviewException.class, () -> service.register(first, grant, second.documentId()));
        } finally {
            login();
        }
        String hash = db.queryForObject("select raw_sha256 from source_document where id=?", String.class, second.documentId());
        var latest = usage.usageReviews(second.documentId(), hash).getFirst();
        usage.decideUsage(second.documentId(), hash, 2, grant.basisUrl(), List.of(), true, true,
                "HOLD", "합성 문서 이용권 재검토", latest.id());
        expect(SourceReviewException.class, () -> service.register(changed, grant, second.documentId()));
    }

    private void concurrentRegistration(TextOnlySourceRegistrationService.FetchedRegistration input) throws Exception {
        var barrier = new CyclicBarrier(2);
        Callable<DocumentChunkRegistrationService.Result> register = () -> {
            login();
            try {
                barrier.await(20, TimeUnit.SECONDS);
                return service.register(input, grant, null);
            } finally {
                SecurityContextHolder.clearContext();
            }
        };
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(register);
            var b = pool.submit(register);
            var one = a.get(90, TimeUnit.SECONDS);
            var two = b.get(90, TimeUnit.SECONDS);
            check(one.documentId().equals(two.documentId()) && one.outcome() != two.outcome());
            check(count("select count(*) from source_document where source_registry_id=?", input.snapshot().sourceRegistryId()) == 1);
            check(count("select count(*) from source_chunk where source_document_id=?", one.documentId()) == one.chunks());
        }
    }

    private TextOnlySourceRegistrationService.FetchedRegistration fixture(String name) throws Exception {
        String html;
        try (var in = Objects.requireNonNull(getClass().getResourceAsStream("/document-chunks/" + name + ".html"))) {
            html = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        var dom = Jsoup.parse(html);
        var registry = legacy.registerCandidate("fsc.go.kr","https://fsc.go.kr/synthetic/" + UUID.randomUUID());
        var source = registries.findById(registry.registryId()).orElseThrow();
        return new TextOnlySourceRegistrationService.FetchedRegistration(SourceIngestionData.Snapshot.from(source),
                html, dom.title(), LocalDate.parse(dom.selectFirst("time").attr("datetime")));
    }

    private TextOnlySourceRegistrationService.FetchedRegistration withHtml(
            TextOnlySourceRegistrationService.FetchedRegistration input, String html) {
        return new TextOnlySourceRegistrationService.FetchedRegistration(input.snapshot(),html,input.title(),input.publishedAt());
    }
    private int count(String sql, Object... args) { return db.queryForObject(sql, Integer.class, args); }
    private void login() {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(principal, null, List.of()));
    }
    private static void check(boolean condition) { if (!condition) throw new AssertionError("Document registration contract failed"); }
    private static void expect(Class<? extends RuntimeException> type, Runnable call) {
        try { call.run(); }
        catch (RuntimeException failure) { if (type.isInstance(failure)) return; throw failure; }
        throw new AssertionError("Expected " + type.getSimpleName());
    }
}
