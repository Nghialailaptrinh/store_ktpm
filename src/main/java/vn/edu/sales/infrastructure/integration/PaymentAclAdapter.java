package vn.edu.sales.infrastructure.integration;

import com.fasterxml.jackson.databind.JsonNode;
import vn.edu.sales.application.port.out.PaymentGatewayPort;
import vn.edu.sales.domain.exception.BusinessConflictException;
import vn.edu.sales.domain.model.PaymentStatus;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Anti-Corruption Layer (ACL) for External Payment Provider (Phase 3.5).
 *
 * Enforces:
 *   - Explicit {@code X-Idempotency-Key} on every charge attempt.
 *   - Translates HTTP 422 {@code CARD_DECLINED_BY_ISSUER} into business {@link PaymentStatus#FAILED}
 *     without tripping Circuit Breaker or triggering retries.
 *   - Validates {@code tx_state == SETTLED}, {@code provider_tx_id}, {@code approved_amount_minor},
 *     and {@code iso_currency} rather than trusting HTTP 200 blindly.
 */
public class PaymentAclAdapter implements PaymentGatewayPort {
    private static final BigDecimal MINOR_PER_VND = new BigDecimal("100");

    private final ProviderHttpTransport transport;
    private final ProviderResilienceCoordinator resilience;

    public PaymentAclAdapter(ProviderHttpTransport transport, ProviderResilienceCoordinator resilience) {
        this.transport = transport;
        this.resilience = resilience;
    }

    @Override
    public ChargeOutcome charge(ChargeCommand command) {
        long minorUnits = command.amountVnd().multiply(MINOR_PER_VND).setScale(0, RoundingMode.UNNECESSARY).longValueExact();
        Map<String, Object> body = Map.of(
                "merchant_order_ref", command.orderCode(),
                "charge_amount_minor", minorUnits,
                "iso_currency", command.currency(),
                "payment_token", command.paymentToken()
        );
        try {
            // safeTimeoutRetryOperation = false -> timeout after send raises ExternalProviderTimeoutUnknownException -> UNKNOWN!
            JsonNode resp = resilience.execute(
                    ProviderResilienceCoordinator.PAYMENT,
                    false,
                    applyTimeout -> transport.postJson(
                            "/ext/payment/v1/charges",
                            body,
                            Map.of("X-Idempotency-Key", command.idempotencyKey()),
                            applyTimeout
                    )
            );
            return translateChargeResponse(resp, command.orderCode());
        } catch (ProviderClientException clientEx) {
            if (clientEx.httpStatus() == 409) {
                throw new BusinessConflictException(
                        "Xung đột Idempotency-Key tại cổng thanh toán: thông số giao dịch không khớp lần gửi ban đầu"
                );
            }
            if (clientEx.httpStatus() == 422) {
                JsonNode err = clientEx.errorPayload();
                ChargeOutcome outcome = translateChargeResponse(err, command.orderCode());
                if (outcome.status() != PaymentStatus.FAILED
                        || !command.currency().equals(outcome.currency())) {
                    throw new IllegalArgumentException("Invalid provider decline receipt");
                }
                return outcome;
            }
            throw new IllegalArgumentException("Cổng thanh toán từ chối yêu cầu không hợp lệ: " + clientEx.getMessage());
        }
    }

    @Override
    public Optional<ChargeOutcome> lookupByIdempotencyKey(String idempotencyKey) {
        try {
            JsonNode resp = resilience.execute(
                    ProviderResilienceCoordinator.PAYMENT,
                    true,
                    applyTimeout -> transport.getJson(
                            "/ext/payment/v1/charges/by-key/" + idempotencyKey,
                            Map.of(),
                            applyTimeout
                    )
            );
            return Optional.of(translateChargeResponse(resp));
        } catch (ProviderClientException clientEx) {
            if (clientEx.httpStatus() == 404) {
                return Optional.empty();
            }
            throw new IllegalArgumentException("Lỗi tra cứu đối soát thanh toán: " + clientEx.getMessage());
        }
    }

    public static ChargeOutcome translateChargeResponse(JsonNode resp) {
        return translateChargeResponse(resp, null);
    }

    public static ChargeOutcome translateChargeResponse(JsonNode resp, String expectedOrderCode) {
        if (resp == null || !resp.isObject()) {
            throw new IllegalArgumentException("ACL từ chối biên lai thanh toán rỗng hoặc sai định dạng JSON");
        }
        String txState = resp.path("tx_state").asText("").trim().toUpperCase(Locale.ROOT);
        String txId = resp.path("provider_tx_id").asText("").trim();
        String isoCurrency = resp.path("iso_currency").asText("").trim().toUpperCase(Locale.ROOT);
        String merchantRef = resp.path("merchant_order_ref").asText("").trim();
        if (!resp.path("provider_tx_id").isTextual() || txId.isEmpty() || !"VND".equals(isoCurrency)) {
            throw new IllegalArgumentException("ACL từ chối phản hồi thanh toán sai provider_tx_id hoặc iso_currency");
        }
        if (expectedOrderCode != null && !expectedOrderCode.isBlank() && !expectedOrderCode.equals(merchantRef)) {
            throw new IllegalArgumentException("ACL từ chối biên lai thanh toán sai merchant_order_ref");
        }
        if ("SETTLED".equals(txState)) {
            if (!resp.hasNonNull("approved_amount_minor") || !resp.get("approved_amount_minor").isIntegralNumber()) {
                throw new IllegalArgumentException("ACL từ chối SETTLED thiếu approved_amount_minor");
            }
            BigDecimal approvedVnd = resp.get("approved_amount_minor").decimalValue()
                    .divide(MINOR_PER_VND, 2, RoundingMode.HALF_UP);
            return new ChargeOutcome(PaymentStatus.CONFIRMED, txId, approvedVnd, isoCurrency, null);
        }
        if ("DECLINED".equals(txState)) {
            return new ChargeOutcome(
                    PaymentStatus.FAILED,
                    txId,
                    BigDecimal.ZERO,
                    isoCurrency,
                    resp.path("decline_code").asText("DECLINED")
            );
        }
        throw new IllegalArgumentException("ACL từ chối tx_state thanh toán không xác định: " + txState);
    }
}
