package vn.edu.sales.api.product;

import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import vn.edu.sales.application.service.BackgroundJobService;
import vn.edu.sales.application.service.BackgroundJobService.JobDetailView;
import vn.edu.sales.domain.model.BackgroundJobType;

/**
 * Isolated Mode A synchronous HTTP-thread benchmark baseline endpoint for:
 * - BM-P3-03 (Synchronous Report/Import burst vs Queue-Based Load Leveling)
 * - BM-P3-06 (Row-by-row vs Streaming Batch Pipes-and-Filters CSV Import)
 * Registered ONLY when `app.jobs.benchmark-sync-enabled=true` (disabled in production).
 */
@RestController
@RequestMapping("/api/admin/benchmark-sync")
@ConditionalOnProperty(name = "app.jobs.benchmark-sync-enabled", havingValue = "true")
public class BenchmarkSyncJobEndpoint {
    private final BackgroundJobService jobs;
    private final long simulatedWorkDelayMs;

    public BenchmarkSyncJobEndpoint(
            BackgroundJobService jobs,
            @Value("${app.jobs.simulated-work-delay-ms:0}") long simulatedWorkDelayMs
    ) {
        this.jobs = jobs;
        this.simulatedWorkDelayMs = Math.max(0L, simulatedWorkDelayMs);
    }

    @PostMapping("/report")
    public JobDetailView executeSyncReport(
            Authentication authentication,
            @Valid @RequestBody AdminJobController.SubmitReportJobRequest request
    ) {
        return jobs.executeSynchronousJobForBenchmark(
                authentication.getName(),
                BackgroundJobType.EXPORT_SALES_REPORT,
                null,
                null,
                request.reportType(),
                false,
                simulatedWorkDelayMs
        );
    }

    @PostMapping("/import")
    public JobDetailView executeSyncImport(
            Authentication authentication,
            @RequestBody SyncImportBenchmarkRequest request
    ) {
        return jobs.executeSynchronousJobForBenchmark(
                authentication.getName(),
                BackgroundJobType.IMPORT_PRODUCTS,
                request != null ? request.objectKey() : null,
                request != null ? request.csvContent() : null,
                null,
                request != null && Boolean.TRUE.equals(request.rowByRowMode()),
                0L
        );
    }

    public record SyncImportBenchmarkRequest(
            String objectKey,
            String csvContent,
            Boolean rowByRowMode
    ) {}
}
