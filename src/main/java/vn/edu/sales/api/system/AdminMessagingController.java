package vn.edu.sales.api.system;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import vn.edu.sales.application.port.out.MessagingOperationsPort;
import vn.edu.sales.application.service.AdminMessagingService;

import java.util.List;

@RestController
@RequestMapping("/api/admin/messaging")
public class AdminMessagingController {
    private final AdminMessagingService messaging;

    public AdminMessagingController(AdminMessagingService messaging) {
        this.messaging = messaging;
    }

    @GetMapping("/status")
    public MessagingOperationsPort.MessagingTelemetrySnapshot status() {
        return messaging.status();
    }

    @GetMapping("/dlq/{dlqName}")
    public List<MessagingOperationsPort.DlqMessageView> inspectDlq(
            @PathVariable String dlqName,
            @RequestParam(defaultValue = "20") int limit
    ) {
        return messaging.inspectDlq(dlqName, limit);
    }

    @PostMapping("/dlq/{dlqName}/redrive")
    public MessagingOperationsPort.RedriveResult redriveDlq(
            @PathVariable String dlqName,
            @Valid @RequestBody RedriveRequest request
    ) {
        return messaging.redriveDlq(dlqName, request == null ? null : request.maxMessages());
    }

    public record RedriveRequest(
            @Min(1) @Max(100) Integer maxMessages
    ) {}
}
