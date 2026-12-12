package vn.edu.sales.infrastructure.integration;

import com.fasterxml.jackson.databind.JsonNode;
import vn.edu.sales.application.port.out.EmailGatewayPort;

import java.util.Map;

/**
 * Anti-Corruption Layer (ACL) + Outbound Rate-Limited Email Adapter (Phase 3.5 & 3.8).
 */
public class EmailAclAdapter implements EmailGatewayPort {
    private final ProviderHttpTransport transport;
    private final ProviderResilienceCoordinator resilience;

    public EmailAclAdapter(ProviderHttpTransport transport, ProviderResilienceCoordinator resilience) {
        this.transport = transport;
        this.resilience = resilience;
    }

    @Override
    public EmailDispatchReceipt sendTransactionalEmail(
            String recipientEmail,
            String subject,
            String body,
            String idempotencyKey
    ) {
        JsonNode resp = resilience.execute(
                ProviderResilienceCoordinator.EMAIL,
                true,
                applyTimeout -> transport.postJson(
                        "/ext/email/v1/send",
                        Map.of(
                                "to_email", recipientEmail,
                                "subject_line", subject,
                                "plain_body", body
                        ),
                        idempotencyKey != null ? Map.of("X-Idempotency-Key", idempotencyKey) : Map.of(),
                        applyTimeout
                )
        );
        String msgId = resp.path("message_id").asText("").trim();
        if (msgId.isEmpty()) {
            throw new IllegalArgumentException("ACL từ chối phản hồi email thiếu message_id");
        }
        return new EmailDispatchReceipt(msgId, resp.path("delivery_state").asText("ACCEPTED"));
    }
}
