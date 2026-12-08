package com.financialhelper.source;

import org.springframework.web.bind.annotation.*;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/source-review/managed-documents")
class ManagedDocumentController {
    record Registration(String url, Boolean rightsConfirmed, String basisUrl, String reason) {}
    record Revision(long revision) {}
    record Collect(long revision, DocumentChunkRegistrationService.Permission permission) {}
    record Page(List<ManagedDocumentService.Row> items,boolean hasNext) {}
    private final ManagedDocumentService documents;
    ManagedDocumentController(ManagedDocumentService documents) { this.documents=documents; }

    @GetMapping("/access") boolean access() { documents.access(); return true; }
    @GetMapping Page list(@RequestParam(defaultValue="0") int page, @RequestParam(defaultValue="false") boolean inactive) {
        var rows=documents.list(page,inactive);
        return new Page(rows.subList(0,Math.min(rows.size(),20)),rows.size()>20);
    }
    @PostMapping UUID register(@RequestBody Registration body) {
        return documents.register(body.url(), Boolean.TRUE.equals(body.rightsConfirmed()), body.basisUrl(), body.reason());
    }
    @ResponseStatus(org.springframework.http.HttpStatus.NO_CONTENT)
    @PostMapping("/{id}/collect") void collect(@PathVariable UUID id,@RequestBody Collect body) {
        documents.collect(id,body.revision(),body.permission());
    }
    @ResponseStatus(org.springframework.http.HttpStatus.NO_CONTENT)
    @PostMapping("/{id}/rights") void review(@PathVariable UUID id,@RequestBody ManagedDocumentService.Review body) {
        documents.review(id,body);
    }
    @ResponseStatus(org.springframework.http.HttpStatus.NO_CONTENT)
    @PostMapping("/{id}/publish") void publish(@PathVariable UUID id,@RequestBody Revision body) { documents.publish(id,body.revision()); }
    @ResponseStatus(org.springframework.http.HttpStatus.NO_CONTENT)
    @PostMapping("/{id}/reactivate") void reactivate(@PathVariable UUID id,@RequestBody Revision body) { documents.reactivate(id,body.revision()); }
    @ResponseStatus(org.springframework.http.HttpStatus.NO_CONTENT)
    @PostMapping("/{id}/disable") void disable(@PathVariable UUID id,@RequestBody Revision body) { documents.disable(id,body.revision()); }
}
