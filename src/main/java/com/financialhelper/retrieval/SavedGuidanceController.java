package com.financialhelper.retrieval;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/guidance")
class SavedGuidanceController {
    record Saved(UUID id) {}
    record Page(List<SavedGuidanceReports.Summary> items, boolean hasNext) {}
    private final SavedGuidanceReports reports;

    SavedGuidanceController(SavedGuidanceReports reports) { this.reports=reports; }

    @PostMapping("/{id}/report")
    Saved save(@PathVariable UUID id) { return new Saved(reports.save(id)); }

    @GetMapping("/reports")
    Page list(@RequestParam(defaultValue="0") int page) {
        var items=reports.list(page);
        return new Page(List.copyOf(items.subList(0,Math.min(items.size(),10))),items.size()>10);
    }

    @GetMapping("/reports/{id}")
    SavedGuidanceReports.Report detail(@PathVariable UUID id) { return reports.read(id); }

    @DeleteMapping("/reports/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(@PathVariable UUID id) { reports.delete(id); }
}
