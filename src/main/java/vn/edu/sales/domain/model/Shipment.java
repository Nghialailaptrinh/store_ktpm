package vn.edu.sales.domain.model;

import java.math.BigDecimal;
import java.time.Instant;

public record Shipment(
        String shipmentId,
        Long orderId,
        String orderCode,
        String waybillCode,
        BigDecimal shippingFee,
        String currency,
        ShipmentStatus status,
        ShippingAddress address,
        Instant createdAt,
        Instant updatedAt
) {}
