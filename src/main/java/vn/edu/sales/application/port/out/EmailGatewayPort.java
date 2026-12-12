package vn.edu.sales.application.port.out;

public interface EmailGatewayPort {

    EmailDispatchReceipt sendTransactionalEmail(
            String recipientEmail,
            String subject,
            String body,
            String idempotencyKey
    );

    record EmailDispatchReceipt(
            String providerMessageId,
            String deliveryState
    ) {}
}
