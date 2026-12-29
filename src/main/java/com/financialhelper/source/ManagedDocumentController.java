package com.financialhelper.source;

import org.springframework.web.bind.annotation.*;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/source-review/managed-documents")
class ManagedDocumentController {
    record Registration(String url, Boolean rightsConfirmed, String basisUrl, String reason, OfficialDocumentAttachments.Selection attachment, String reviewedBodySha256, String reviewedEditionSha256) {}
    record Revision(long revision) {}
    record Collect(long revision, DocumentChunkRegistrationService.Permission permission, OfficialDocumentAttachments.Selection attachment) {}
    record Page(List<ManagedDocumentService.Row> items,boolean hasNext) {}
    record AttachmentRequest(String url,String attachmentUrl) {}
    record PreviewRequest(String url,String attachmentUrl,Boolean inspectionConfirmed,String basisUrl,String reason) {}
    private final ManagedDocumentService documents;
    private final OfficialDocumentAttachments attachments;
    private final PolicyNewsReview news;
    private final SourceUrlPolicy urls;
    ManagedDocumentController(ManagedDocumentService documents,OfficialDocumentAttachments attachments, PolicyNewsReview news, SourceUrlPolicy urls) {
        this.urls=urls;
        this.news=news;
        this.documents=documents;
        this.attachments=attachments;
    }

    @PostMapping("/policy-news/preview")
    PolicyNewsReview.Preview newsPreview(@RequestBody PreviewRequest input) {
        documents.access();
        if (!Boolean.TRUE.equals(input.inspectionConfirmed()))
            throw new SourceReviewException(org.springframework.http.HttpStatus.CONFLICT, "DOCUMENT_SERVICE_RIGHTS_REQUIRED");
        boolean newRegistration = input.basisUrl() == null && input.reason() == null;
        String url = newRegistration ? registrationUrl(input.url()) : input.url();
        if (newRegistration) documents.checkNewPolicyUrl(url);
        else documents.checkRights(true, input.basisUrl(), input.reason());
        var preview = inspect(() -> news.preview(url));
        if (newRegistration) documents.checkPreviewDuplicate(preview);
        return preview;
    }

    private String registrationUrl(String submitted) {
        if (submitted == null || submitted.length() > 2000 || submitted.contains("#"))
            throw new SourceReviewException(org.springframework.http.HttpStatus.CONFLICT, "DOCUMENT_BOARD_URL_REQUIRED");
        return inspect(() -> {
            var uri = urls.normalizeRegisteredUrl(submitted, "korea.kr");
            if (!KoreaPolicyNews.allowed(uri)) throw KoreaPolicyNews.reviewRequired();
            return uri.toString();
        });
    }

    @PostMapping("/attachments")
    List<OfficialDocumentAttachments.Link> attachments(@RequestBody AttachmentRequest input) {
        documents.access();
        return inspect(()->attachments.list(input.url()));
    }

    @PostMapping("/attachments/preview")
    OfficialDocumentAttachments.Preview preview(@RequestBody PreviewRequest input) {
        documents.checkRights(Boolean.TRUE.equals(input.inspectionConfirmed()),input.basisUrl(),input.reason());
        return inspect(()->attachments.preview(input.url(),input.attachmentUrl()));
    }

    private static <T> T inspect(java.util.function.Supplier<T> read) {
        try { return read.get(); }
        catch (SourceIngestionException failure) {
            throw new SourceReviewException(org.springframework.http.HttpStatus.CONFLICT,failure.getCode());
        }
    }

    @GetMapping("/access") boolean access() { documents.access(); return true; }
    @GetMapping Page list(@RequestParam(defaultValue="0") int page, @RequestParam(defaultValue="false") boolean inactive) {
        var rows=documents.list(page,inactive);
        return new Page(rows.subList(0,Math.min(rows.size(),20)),rows.size()>20);
    }
    @PostMapping UUID register(@RequestBody Registration body) {
        documents.access();
        // Keep the pre-existing FSC board contract for separately documented permissions.
        // A rejected policy-news preview must never switch to that contract.
        if (body.reviewedEditionSha256() == null && body.reviewedBodySha256() == null
                && body.basisUrl() != null && body.reason() != null && body.url() != null) {
            java.net.URI original;
            try { original = java.net.URI.create(body.url()); }
            catch (IllegalArgumentException invalid) {
                throw new SourceReviewException(org.springframework.http.HttpStatus.CONFLICT, "DOCUMENT_BOARD_URL_REQUIRED");
            }
            if (OfficialDocumentAttachments.board(original))
                return documents.register(body.url(), Boolean.TRUE.equals(body.rightsConfirmed()),
                        body.basisUrl(), body.reason(), body.attachment());
        }
        if (body.attachment() != null) throw OfficialDocumentAttachments.invalid();
        return documents.registerReviewed(registrationUrl(body.url()), Boolean.TRUE.equals(body.rightsConfirmed()),
                body.reviewedBodySha256(), body.reviewedEditionSha256());
    }
    @ResponseStatus(org.springframework.http.HttpStatus.NO_CONTENT)
    @PostMapping("/{id}/collect") void collect(@PathVariable UUID id,@RequestBody Collect body) {
        documents.collect(id,body.revision(),body.permission(),body.attachment());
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
