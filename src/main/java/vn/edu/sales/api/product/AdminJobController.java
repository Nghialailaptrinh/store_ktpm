package vn.edu.sales.api.product;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import vn.edu.sales.application.service.BackgroundJobService;
import vn.edu.sales.application.service.BackgroundJobService.AcceptedJob;
import vn.edu.sales.application.service.BackgroundJobService.CsvUploadIntent;
import vn.edu.sales.application.service.BackgroundJobService.JobDetailView;
import vn.edu.sales.application.service.BackgroundJobService.JobPage;
import vn.edu.sales.application.service.BackgroundJobService.JobQueueTelemetryView;
import vn.edu.sales.application.service.BackgroundJobService.RowErrorPage;
import vn.edu.sales.domain.model.BackgroundJobType;
import vn.edu.sales.domain.model.JobPriority;

import java.util.Locale;

@RestController
@RequestMapping("/api/admin")
public class AdminJobController {
    private final BackgroundJobService jobs;

    public AdminJobController(BackgroundJobService jobs) {
        this.jobs = jobs;
    }

    @PostMapping("/import-jobs/upload-intents")
    @ResponseStatus(HttpStatus.CREATED)
    public CsvUploadIntent createImportUploadIntent(
            Authentication authentication,
            @Valid @RequestBody CreateCsvUploadIntentRequest request
    ) {
        return jobs.createCsvImportUploadIntent(
                authentication.getName(),
                request.fileName(),
                request.sizeBytes()
        );
    }

    @PostMapping("/import-jobs")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public AcceptedJob submitImportJob(
            Authentication authentication,
            @Valid @RequestBody SubmitImportJobRequest request
    ) {
        JobPriority priority = parsePriorityOrNull(request.priority());
        return jobs.submitImportJob(
                authentication.getName(),
                request.objectKey(),
                request.csvContent(),
                request.checksum(),
                priority
        );
    }

    @GetMapping("/import-jobs/{jobId}")
    public JobDetailView getImportJob(
            Authentication authentication,
            @PathVariable String jobId
    ) {
        return jobs.getJobDetail(authentication.getName(), jobId);
    }

    @GetMapping("/import-jobs/{jobId}/errors")
    public RowErrorPage listImportRowErrors(
            Authentication authentication,
            @PathVariable String jobId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size
    ) {
        return jobs.listImportRowErrors(authentication.getName(), jobId, page, size);
    }

    @PostMapping("/report-jobs")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public AcceptedJob submitReportJob(
            Authentication authentication,
            @Valid @RequestBody SubmitReportJobRequest request
    ) {
        JobPriority priority = parsePriorityOrNull(request.priority());
        return jobs.submitReportExportJob(
                authentication.getName(),
                request.reportType(),
                priority
        );
    }

    @PostMapping("/priority-jobs")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public AcceptedJob submitPriorityJob(
            Authentication authentication,
            @Valid @RequestBody SubmitPriorityJobRequest request
    ) {
        BackgroundJobType type;
        try {
            type = BackgroundJobType.valueOf(request.jobType().trim().toUpperCase(Locale.ROOT));
        } catch (RuntimeException ex) {
            throw new IllegalArgumentException("jobType không hợp lệ: " + request.jobType());
        }
        JobPriority priority = parsePriorityOrNull(request.priority());
        return jobs.submitPriorityJob(
                authentication.getName(),
                type,
                priority,
                request.parameter()
        );
    }

    @GetMapping("/jobs")
    public JobPage listJobs(
            Authentication authentication,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size
    ) {
        return jobs.listJobs(authentication.getName(), page, size);
    }

    @GetMapping("/jobs/{jobId}")
    public JobDetailView getJob(
            Authentication authentication,
            @PathVariable String jobId
    ) {
        return jobs.getJobDetail(authentication.getName(), jobId);
    }

    @PostMapping("/jobs/{jobId}/cancel")
    public JobDetailView cancelJob(
            Authentication authentication,
            @PathVariable String jobId
    ) {
        return jobs.cancelQueuedJob(authentication.getName(), jobId);
    }

    @GetMapping("/jobs/queue-telemetry")
    public JobQueueTelemetryView getQueueTelemetry(Authentication authentication) {
        return jobs.getQueueTelemetry(authentication.getName());
    }

    private static JobPriority parsePriorityOrNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return JobPriority.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (RuntimeException ex) {
            throw new IllegalArgumentException("priority không hợp lệ (hỗ trợ HIGH, NORMAL, LOW): " + raw);
        }
    }

    public record CreateCsvUploadIntentRequest(
            @NotBlank @Size(max = 160) String fileName,
            @NotNull @Min(1) Long sizeBytes
    ) {}

    public record SubmitImportJobRequest(
            @Size(max = 255) String objectKey,
            String csvContent,
            @Size(max = 64) String checksum,
            @Size(max = 16) String priority
    ) {}

    public record SubmitReportJobRequest(
            @NotBlank @Size(max = 32) String reportType,
            @Size(max = 16) String priority
    ) {}

    public record SubmitPriorityJobRequest(
            @NotBlank @Size(max = 40) String jobType,
            @Size(max = 16) String priority,
            @Size(max = 500) String parameter
    ) {}
}
