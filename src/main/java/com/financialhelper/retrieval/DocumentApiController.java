package com.financialhelper.retrieval;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.financialhelper.consultation.ConsultationInputPrivacy;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.Semaphore;

@RestController
@RequestMapping("/api/v1")
class DocumentApiController {
    interface StrictInput {
        @JsonAnySetter
        default void unexpected(String name,Object value) { throw GuidanceApiException.invalid(); }
    }
    record Search(String question) implements StrictInput {}
    record Start(UUID startKey,String question,JsonNode consent,GuidanceSessions.Replacement replacement) implements StrictInput {}
    record StartStatus(UUID startKey) implements StrictInput {}
    record Selection(UUID questionId,UUID optionId) implements StrictInput {}
    record Submission(List<Selection> choices) implements StrictInput {}

    private final DocumentHybridSearch search;
    private final PublicDocumentCatalog catalog;
    private final GuidanceAllowance allowance;
    private final GuidanceSessions sessions;
    private final Semaphore searches=new Semaphore(2);

    DocumentApiController(DocumentHybridSearch search, PublicDocumentCatalog catalog, GuidanceAllowance allowance,
                          GuidanceSessions sessions) {
        this.search=search;
        this.catalog=catalog;
        this.allowance=allowance;
        this.sessions=sessions;
    }

    @GetMapping("/official-documents")
    PublicDocumentCatalog.Page list(@RequestParam(defaultValue="") String title,@RequestParam(defaultValue="0") int page) {
        return catalog.list(title,page);
    }

    @PostMapping("/official-documents/search")
    List<PublicDocumentCatalog.Hit> search(@RequestBody Search input) {
        if (input.question()==null || input.question().isBlank() || input.question().length()>2000)
            throw GuidanceApiException.invalid();
        ConsultationInputPrivacy.requireSafe(input.question());
        if (!searches.tryAcquire()) throw new GuidanceApiException(HttpStatus.TOO_MANY_REQUESTS,
                "DOCUMENT_SEARCH_BUSY","검색 요청이 많습니다. 잠시 후 다시 시도해 주세요.");
        try {
            return catalog.display(search.searchPublic(input.question().strip()));
        } catch (KureRuntimeException | IllegalStateException unavailable) {
            throw GuidanceApiException.unavailable();
        } finally { searches.release(); }
    }

    @GetMapping("/guidance/usage")
    GuidanceAllowance.Usage usage() { return allowance.usage(); }

    @PostMapping("/guidance")
    ResponseEntity<GuidanceSessions.View> start(@RequestBody Start input) {
        if (input.consent()==null || !input.consent().isBoolean() || !input.consent().asBoolean())
            throw GuidanceApiException.invalid();
        return response(service().start(input.startKey(),input.question(),true,input.replacement()));
    }

    record Recovery(GuidanceSessions.Recoverable current) {}

    @GetMapping("/guidance/recoverable")
    ResponseEntity<Recovery> recoverable() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new Recovery(sessions.recoverable()));
    }

    @PostMapping("/guidance/start-status")
    ResponseEntity<GuidanceSessions.View> startStatus(@RequestBody StartStatus input) {
        return response(sessions.byStartKey(input.startKey()));
    }

    @GetMapping("/guidance/{id}")
    ResponseEntity<GuidanceSessions.View> view(@PathVariable UUID id) { return response(sessions.view(id)); }

    @PostMapping("/guidance/{id}/end")
    ResponseEntity<Void> end(@PathVariable UUID id) {
        sessions.end(id);
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    @PostMapping("/guidance/{id}/skip")
    ResponseEntity<GuidanceSessions.View> skip(@PathVariable UUID id) { return response(sessions.skip(id)); }

    @PostMapping("/guidance/{id}/answers")
    ResponseEntity<GuidanceSessions.View> submit(@PathVariable UUID id,@RequestBody Submission input) {
        if (input.choices()==null || input.choices().isEmpty() || input.choices().size()>5
                || input.choices().stream().anyMatch(c -> c==null || c.questionId()==null || c.optionId()==null))
            throw GuidanceApiException.invalid();
        return response(service().submit(id,input.choices().stream()
                .map(c -> new GuidanceSessions.Choice(c.questionId(),c.optionId())).toList()));
    }

    private GuidanceSessions service() {
        if (!allowance.admitsPublicTurns()) throw GuidanceApiException.unavailable();
        return sessions;
    }

    private static ResponseEntity<GuidanceSessions.View> response(GuidanceSessions.View view) {
        HttpStatus status=switch (view.state()) {
            case INITIAL,FOLLOWUP -> HttpStatus.ACCEPTED;
            case EXPIRED -> HttpStatus.GONE;
            default -> HttpStatus.OK;
        };
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(view);
    }
}
