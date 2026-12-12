package vn.edu.sales.application.port.out;

import vn.edu.sales.domain.model.PaymentStatus;

import java.math.BigDecimal;
import java.util.Optional;

public interface PaymentGatewayPort {

    ChargeOutcome charge(ChargeCommand command);

    Optional<ChargeOutcome> lookupByIdempotencyKey(String idempotencyKey);

    record ChargeCommand(
            String orderCode,
            BigDecimal amountVnd,
            String currency,
            String paymentToken,
            String idempotencyKey
    ) {}

    record ChargeOutcome(
            PaymentStatus status,
            String providerTransactionId,
            BigDecimal approvedAmountVnd,
            String currency,
            String declineReason
    ) {}
}
