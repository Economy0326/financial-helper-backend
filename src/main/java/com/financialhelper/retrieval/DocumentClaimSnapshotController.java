package com.financialhelper.retrieval;

import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.bind.annotation.*;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/information-evidence-snapshots")
public class DocumentClaimSnapshotController {
    private final DocumentClaimSnapshotService snapshots;

    public DocumentClaimSnapshotController(DocumentClaimSnapshotService snapshots) {
        this.snapshots = snapshots;
    }

    @GetMapping("/{id}")
    public DocumentClaimSnapshotService.Response get(@PathVariable UUID id) { return snapshots.get(id); }
    @GetMapping("/reports")
    public java.util.List<DocumentClaimSnapshotService.ReportSummary> reports(HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        return snapshots.reports();
    }

    @GetMapping("/reports/{id}")
    public DocumentClaimSnapshotService.Report report(@PathVariable UUID id, HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        return snapshots.report(id);
    }
    @DeleteMapping("/reports/{id}")
    @ResponseStatus(org.springframework.http.HttpStatus.NO_CONTENT)
    public void deleteReport(@PathVariable UUID id) { snapshots.deleteReport(id); }
}
