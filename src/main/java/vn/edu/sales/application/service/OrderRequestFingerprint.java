package vn.edu.sales.application.service;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;

public class OrderRequestFingerprint {

    public String forDirectOrder(OrderCommandService.DirectOrderRequest request) {
        if (request == null) {
            return sha256(List.of("DIRECT"));
        }
        List<String> parts = new ArrayList<>();
        parts.add("DIRECT");
        parts.add(request.customerEmail());
        parts.add(request.recipientName());
        parts.add(request.recipientPhone());
        parts.add(request.shippingAddress());
        List<OrderService.CreateLine> lines = request.lines();
        parts.add(lines == null ? null : Integer.toString(lines.size()));
        if (lines != null) {
            for (OrderService.CreateLine line : lines) {
                parts.add(line == null || line.productId() == null ? null : line.productId().toString());
                parts.add(line == null ? null : Integer.toString(line.quantity()));
            }
        }
        return sha256(parts);
    }

    public String forCartCheckout(OrderCommandService.CartCheckoutRequest request) {
        if (request == null) {
            return sha256(List.of("CART"));
        }
        List<String> parts = new ArrayList<>();
        parts.add("CART");
        parts.add(request.customerEmail());
        parts.add(request.recipientName());
        parts.add(request.recipientPhone());
        parts.add(request.shippingAddress());
        return sha256(parts);
    }

    private String sha256(List<String> parts) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (String part : parts) {
                if (part == null) {
                    digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(-1).array());
                } else {
                    byte[] bytes = part.getBytes(StandardCharsets.UTF_8);
                    digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
                    digest.update(bytes);
                }
            }
            byte[] hash = digest.digest();
            StringBuilder hex = new StringBuilder(hash.length * 2);
            for (byte value : hash) {
                hex.append(Character.forDigit((value >>> 4) & 0x0f, 16));
                hex.append(Character.forDigit(value & 0x0f, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("Thuật toán SHA-256 không khả dụng", e);
        }
    }
}
