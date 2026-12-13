package vn.edu.sales.infrastructure.persistence.integration;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import vn.edu.sales.application.port.out.FulfillmentIntegrationStore;
import vn.edu.sales.domain.model.LegacyOrderSnapshot;
import vn.edu.sales.domain.model.OrderStatus;
import vn.edu.sales.domain.model.PaymentRecord;
import vn.edu.sales.domain.model.PaymentStatus;
import vn.edu.sales.domain.model.Shipment;
import vn.edu.sales.domain.model.ShipmentStatus;
import vn.edu.sales.domain.model.ShippingAddress;
import vn.edu.sales.infrastructure.persistence.ReadWriteRoutingDataSource;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.Duration;
import java.util.Optional;

@Repository
public class JdbcFulfillmentIntegrationStore implements FulfillmentIntegrationStore {
    private static final RowMapper<PaymentRecord> PAYMENT_MAPPER = JdbcFulfillmentIntegrationStore::mapPayment;
    private static final RowMapper<Shipment> SHIPMENT_MAPPER = JdbcFulfillmentIntegrationStore::mapShipment;
    private static final RowMapper<LegacyOrderSnapshot> LEGACY_MAPPER = JdbcFulfillmentIntegrationStore::mapLegacy;

    private final JdbcTemplate jdbc;

    public JdbcFulfillmentIntegrationStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void insertPayment(PaymentRecord p) {
        jdbc.update("""
                INSERT INTO payments (
                    payment_id, order_id, user_id, amount, currency, status,
                    provider_tx_id, idempotency_key, failure_reason, created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                p.paymentId(),
                p.orderId(),
                p.userId(),
                p.amount(),
                p.currency(),
                p.status().name(),
                p.providerTransactionId(),
                p.idempotencyKey(),
                p.failureReason(),
                Timestamp.from(p.createdAt()),
                Timestamp.from(p.updatedAt())
        );
    }

    @Override
    public boolean renewPendingSubmission(String paymentId, Instant now, Duration lease) {
        return jdbc.update("""
                UPDATE payments SET updated_at=? WHERE payment_id=? AND status='PENDING' AND updated_at <= ?
                """, Timestamp.from(now), paymentId, Timestamp.from(now.minus(lease))) == 1;
    }

    @Override
    public boolean updatePaymentOutcome(
            String paymentId,
            PaymentStatus status,
            String providerTransactionId,
            String failureReason,
            Instant updatedAt
    ) {
        String safeReason = failureReason != null && failureReason.length() > 290
                ? failureReason.substring(0, 290)
                : failureReason;
        return jdbc.update("""
                UPDATE payments
                SET status = ?,
                    provider_tx_id = COALESCE(?, provider_tx_id),
                    failure_reason = ?,
                    updated_at = ?
                WHERE payment_id = ? AND status IN ('PENDING', 'UNKNOWN') AND status <> ?
                """,
                status.name(),
                providerTransactionId,
                safeReason,
                Timestamp.from(updatedAt),
                paymentId, status.name()
        ) == 1;
    }

    @Override
    public Optional<PaymentRecord> findLatestPaymentByOrderId(Long orderId) {
        return ReadWriteRoutingDataSource.withStrongConsistency(() ->
                jdbc.query("""
                        SELECT * FROM payments
                        WHERE order_id = ?
                        ORDER BY created_at DESC
                        LIMIT 1
                        """, PAYMENT_MAPPER, orderId).stream().findFirst()
        );
    }

    @Override
    public Optional<PaymentRecord> findPayment(String paymentId) {
        return ReadWriteRoutingDataSource.withStrongConsistency(() ->
                jdbc.query("SELECT * FROM payments WHERE payment_id = ?", PAYMENT_MAPPER, paymentId)
                        .stream().findFirst());
    }

    @Override
    public long countPaymentAttemptsByOrderId(Long orderId) {
        return ReadWriteRoutingDataSource.withStrongConsistency(() -> {
            Long cnt = jdbc.queryForObject("SELECT COUNT(*) FROM payments WHERE order_id = ?", Long.class, orderId);
            return cnt == null ? 0L : cnt;
        });
    }

    @Override
    public boolean blocksCancellation(Long orderId) {
        // Current reads also see the winner of a concurrent order lock under REPEATABLE READ.
        return !jdbc.queryForList("""
                SELECT payment_id FROM payments WHERE order_id = ?
                AND status IN ('PENDING', 'UNKNOWN', 'CONFIRMED') FOR UPDATE
                """, String.class, orderId).isEmpty()
                || !jdbc.queryForList("SELECT order_id FROM shipment_requests WHERE order_id = ? FOR UPDATE",
                        Long.class, orderId).isEmpty()
                || !jdbc.queryForList("SELECT order_id FROM shipments WHERE order_id = ? FOR UPDATE",
                        Long.class, orderId).isEmpty();
    }

    @Override
    public void reserveShipment(Long orderId) {
        if (jdbc.queryForList("SELECT order_id FROM shipment_requests WHERE order_id = ? FOR UPDATE",
                Long.class, orderId).isEmpty()) {
            jdbc.update("INSERT INTO shipment_requests(order_id) VALUES (?)", orderId);
        }
    }

    @Override
    public boolean hasShipmentReservation(Long orderId) {
        return ReadWriteRoutingDataSource.withStrongConsistency(() ->
                !jdbc.queryForList("SELECT order_id FROM shipment_requests WHERE order_id = ?",
                        Long.class, orderId).isEmpty()
        );
    }

    @Override
    public void releaseShipmentReservationIfUnconfirmed(Long orderId) {
        ReadWriteRoutingDataSource.withStrongConsistency(() -> {
            jdbc.update("""
                    DELETE FROM shipment_requests
                    WHERE order_id = ?
                      AND NOT EXISTS (SELECT 1 FROM shipments WHERE order_id = ?)
                    """, orderId, orderId);
            return null;
        });
    }

    @Override
    public void upsertShipment(Shipment s) {
        int updated = jdbc.update("""
                UPDATE shipments
                SET waybill_code = ?,
                    shipping_fee = ?,
                    currency = ?,
                    status = ?,
                    recipient_name = ?,
                    recipient_phone = ?,
                    shipping_address = ?,
                    updated_at = ?
                WHERE order_id = ?
                """,
                s.waybillCode(),
                s.shippingFee(),
                s.currency(),
                s.status().name(),
                s.address().recipientName(),
                s.address().recipientPhone(),
                s.address().addressLine(),
                Timestamp.from(s.updatedAt()),
                s.orderId()
        );
        if (updated == 0) {
            jdbc.update("""
                    INSERT INTO shipments (
                        shipment_id, order_id, order_code, waybill_code, shipping_fee, currency,
                        status, recipient_name, recipient_phone, shipping_address, created_at, updated_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    s.shipmentId(),
                    s.orderId(),
                    s.orderCode(),
                    s.waybillCode(),
                    s.shippingFee(),
                    s.currency(),
                    s.status().name(),
                    s.address().recipientName(),
                    s.address().recipientPhone(),
                    s.address().addressLine(),
                    Timestamp.from(s.createdAt()),
                    Timestamp.from(s.updatedAt())
            );
        }
    }

    @Override
    public Optional<Shipment> findShipmentByOrderId(Long orderId) {
        return ReadWriteRoutingDataSource.withStrongConsistency(() ->
                jdbc.query("SELECT * FROM shipments WHERE order_id = ?", SHIPMENT_MAPPER, orderId)
                        .stream().findFirst()
        );
    }

    @Override
    public boolean existsLiveOrderWithCode(String orderCode) {
        return ReadWriteRoutingDataSource.withStrongConsistency(() -> {
            Long cnt = jdbc.queryForObject("SELECT COUNT(*) FROM orders WHERE order_code = ?", Long.class, orderCode);
            return cnt != null && cnt > 0;
        });
    }

    @Override
    public Optional<LegacyOrderSnapshot> findImportedLegacyOrder(String sourceSystem, String sourceOrderCode) {
        return ReadWriteRoutingDataSource.withStrongConsistency(() ->
                jdbc.query("""
                        SELECT * FROM legacy_order_imports
                        WHERE source_system = ? AND source_order_code = ?
                        """, LEGACY_MAPPER, sourceSystem, sourceOrderCode).stream().findFirst()
        );
    }

    @Override
    public void insertLegacyOrder(LegacyOrderSnapshot s) {
        jdbc.update("""
                INSERT INTO legacy_order_imports (
                    source_system, source_order_code, customer_name, customer_phone,
                    total_amount, mapped_status, imported_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?)
                """,
                s.sourceSystem(),
                s.orderReference(),
                s.customerName(),
                s.customerPhone(),
                s.totalAmountVnd(),
                s.mappedStatus().name(),
                Timestamp.from(s.importedAt() != null ? s.importedAt() : Instant.now())
        );
    }

    private static PaymentRecord mapPayment(ResultSet rs, int rowNum) throws SQLException {
        return new PaymentRecord(
                rs.getString("payment_id"),
                rs.getLong("order_id"),
                rs.getLong("user_id"),
                rs.getBigDecimal("amount"),
                rs.getString("currency"),
                PaymentStatus.valueOf(rs.getString("status")),
                rs.getString("provider_tx_id"),
                rs.getString("idempotency_key"),
                rs.getString("failure_reason"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant()
        );
    }

    private static Shipment mapShipment(ResultSet rs, int rowNum) throws SQLException {
        return new Shipment(
                rs.getString("shipment_id"),
                rs.getLong("order_id"),
                rs.getString("order_code"),
                rs.getString("waybill_code"),
                rs.getBigDecimal("shipping_fee"),
                rs.getString("currency"),
                ShipmentStatus.valueOf(rs.getString("status")),
                new ShippingAddress(
                        rs.getString("recipient_name"),
                        rs.getString("recipient_phone"),
                        rs.getString("shipping_address")
                ),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant()
        );
    }

    private static LegacyOrderSnapshot mapLegacy(ResultSet rs, int rowNum) throws SQLException {
        return new LegacyOrderSnapshot(
                rs.getString("source_system"),
                rs.getString("source_order_code"),
                rs.getString("customer_name"),
                rs.getString("customer_phone"),
                rs.getBigDecimal("total_amount"),
                OrderStatus.valueOf(rs.getString("mapped_status")),
                rs.getTimestamp("imported_at").toInstant()
        );
    }
}
