package com.financialhelper.source;

import jakarta.servlet.http.HttpServletResponse;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/information-evidence-snapshots/reports")
public class ReportClaimChangeController {
    private final ReportClaimChangeService changes;
    public ReportClaimChangeController(ReportClaimChangeService changes) { this.changes = changes; }

    @GetMapping
    public List<ReportClaimChangeService.ReportSummary> reports(HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        return changes.reports();
    }

    @GetMapping("/unread-changes")
    public List<ReportClaimChangeService.Notice> unread(HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        return changes.unread();
    }

    @GetMapping("/{report}/changes")
    public List<ReportClaimChangeService.Change> detail(@PathVariable UUID report, HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        return changes.detail(report);
    }

    @PostMapping("/{report}/changes/{decision}/read")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void markRead(@PathVariable UUID report, @PathVariable String decision) {
        // Concurrent tabs can insert the same receipt under REPEATABLE READ. Retry with a fresh eligibility snapshot.
        for (int attempt = 1; ; attempt++) {
            try {
                changes.markRead(report, decision);
                return;
            } catch (org.springframework.dao.ConcurrencyFailureException conflict) {
                if (attempt >= 3 || !(conflict.getMostSpecificCause() instanceof java.sql.SQLException sql)
                        || !"40001".equals(sql.getSQLState())) throw conflict;
            }
        }
    }
}
