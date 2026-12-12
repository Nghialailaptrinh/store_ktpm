package vn.edu.sales.infrastructure.integration;

import com.fasterxml.jackson.databind.JsonNode;
import vn.edu.sales.application.port.out.ShippingGatewayPort;
import vn.edu.sales.domain.model.Shipment;
import vn.edu.sales.domain.model.ShipmentStatus;
import vn.edu.sales.domain.model.ShippingAddress;
import vn.edu.sales.domain.model.ShippingQuote;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Anti-Corruption Layer (ACL) for External Shipping Provider (Phase 3.5).
 *
 * Translates external snake_case fields (`order_code`, `receiver_info`, `shipping_fee`, `currency_unit=XU`,
 * `status_code=WAITING_PICKUP|IN_TRANSIT|SUCCESS|RETURNED`) into clean Store domain objects
 * (`ShippingQuote`, `Shipment`, `ShipmentStatus`, `ShippingAddress`), rejecting malformed provider values.
 */
public class ShippingAclAdapter implements ShippingGatewayPort {
    private static final BigDecimal XU_PER_VND = new BigDecimal("100");

    private final ProviderHttpTransport transport;
    private final ProviderResilienceCoordinator resilience;

    public ShippingAclAdapter(ProviderHttpTransport transport, ProviderResilienceCoordinator resilience) {
        this.transport = transport;
        this.resilience = resilience;
    }

    @Override
    public ShippingQuote requestFeeQuote(String destinationAddress, int itemCount) {
        JsonNode resp = resilience.execute(
                ProviderResilienceCoordinator.SHIPPING,
                true,
                applyTimeout -> transport.postJson(
                        "/ext/shipping/v1/fee-quote",
                        Map.of(
                                "destination_addr", destinationAddress,
                                "item_count", itemCount
                        ),
                        Map.of(),
                        applyTimeout
                )
        );
        String quoteRef = requiredText(resp, "quote_ref");
        BigDecimal feeVnd = convertProviderFeeToVnd(resp);
        int estDays = resp.path("estimated_delivery_days").asInt(-1);
        if (estDays < 0) {
            throw new IllegalArgumentException("ACL từ chối phản hồi vận chuyển thiếu estimated_delivery_days hợp lệ");
        }
        return new ShippingQuote(quoteRef, feeVnd, "VND", estDays);
    }

    @Override
    public Shipment createOrGetShipment(
            Long orderId,
            String orderCode,
            ShippingAddress address,
            BigDecimal quotedFeeVnd
    ) {
        long feeXu = quotedFeeVnd.multiply(XU_PER_VND).setScale(0, RoundingMode.HALF_UP).longValueExact();
        Map<String, Object> payload = Map.of(
                "order_code", orderCode,
                "shipping_fee_xu", feeXu,
                "receiver_info", Map.of(
                        "full_name", address.recipientName(),
                        "phone_no", address.recipientPhone(),
                        "addr_text", address.addressLine()
                )
        );
        // Provider create endpoint is idempotent by `order_code`, so safe to retry on transient 503/timeout
        JsonNode resp = resilience.execute(
                ProviderResilienceCoordinator.SHIPPING,
                true,
                applyTimeout -> transport.postJson(
                        "/ext/shipping/v1/shipments",
                        payload,
                        Map.of("X-Idempotency-Key", "SHP-" + orderCode),
                        applyTimeout
                )
        );
        return translateShipment(orderId, resp, address);
    }

    @Override
    public Optional<Shipment> fetchShipmentByOrderCode(Long orderId, String orderCode) {
        try {
            JsonNode resp = resilience.execute(
                    ProviderResilienceCoordinator.SHIPPING,
                    true,
                    applyTimeout -> transport.getJson(
                            "/ext/shipping/v1/shipments/" + orderCode,
                            Map.of(),
                            applyTimeout
                    )
            );
            JsonNode rec = resp.path("receiver_info");
            ShippingAddress addr = new ShippingAddress(
                    rec.path("full_name").asText(""),
                    rec.path("phone_no").asText(""),
                    rec.path("addr_text").asText("")
            );
            return Optional.of(translateShipment(orderId, resp, addr));
        } catch (ProviderClientException clientEx) {
            if (clientEx.httpStatus() == 404) {
                return Optional.empty();
            }
            throw new IllegalArgumentException("Lỗi hợp đồng dữ liệu vận chuyển: " + clientEx.getMessage());
        }
    }

    public static ShipmentStatus mapProviderStatus(String externalStatusCode) {
        if (externalStatusCode == null || externalStatusCode.isBlank()) {
            throw new IllegalArgumentException("ACL từ chối status_code vận chuyển rỗng");
        }
        return switch (externalStatusCode.trim().toUpperCase(Locale.ROOT)) {
            case "WAITING_PICKUP" -> ShipmentStatus.PENDING;
            case "IN_TRANSIT" -> ShipmentStatus.SHIPPING;
            case "SUCCESS" -> ShipmentStatus.DELIVERED;
            case "RETURNED" -> ShipmentStatus.RETURNED;
            default -> throw new IllegalArgumentException(
                    "ACL không chấp nhận status_code vận chuyển không xác định: " + externalStatusCode
            );
        };
    }

    public static BigDecimal convertProviderFeeToVnd(JsonNode resp) {
        if (!resp.hasNonNull("shipping_fee") || !resp.get("shipping_fee").isNumber()) {
            throw new IllegalArgumentException("ACL từ chối phản hồi thiếu shipping_fee kiểu số");
        }
        BigDecimal rawFee = resp.get("shipping_fee").decimalValue();
        if (rawFee.signum() < 0) {
            throw new IllegalArgumentException("ACL từ chối shipping_fee âm: " + rawFee);
        }
        String unit = resp.path("currency_unit").asText("XU").trim().toUpperCase(Locale.ROOT);
        return switch (unit) {
            case "XU" -> rawFee.divide(XU_PER_VND, 2, RoundingMode.HALF_UP);
            case "VND" -> rawFee.setScale(2, RoundingMode.HALF_UP);
            default -> throw new IllegalArgumentException("ACL từ chối đơn vị tiền tệ lạ: " + unit);
        };
    }

    private static Shipment translateShipment(Long orderId, JsonNode resp, ShippingAddress fallbackAddr) {
        String waybill = requiredText(resp, "waybill_no");
        String orderCode = requiredText(resp, "order_code");
        BigDecimal feeVnd = convertProviderFeeToVnd(resp);
        ShipmentStatus mappedStatus = mapProviderStatus(resp.path("status_code").asText(null));
        Instant now = Instant.now();
        return new Shipment(
                UUID.randomUUID().toString(),
                orderId,
                orderCode,
                waybill,
                feeVnd,
                "VND",
                mappedStatus,
                fallbackAddr,
                now,
                now
        );
    }

    private static String requiredText(JsonNode node, String field) {
        String v = node.path(field).asText("").trim();
        if (v.isEmpty()) {
            throw new IllegalArgumentException("ACL từ chối phản hồi vận chuyển thiếu trường bắt buộc: " + field);
        }
        return v;
    }
}
