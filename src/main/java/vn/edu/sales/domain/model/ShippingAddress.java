package vn.edu.sales.domain.model;

public record ShippingAddress(
        String recipientName,
        String recipientPhone,
        String addressLine
) {}
