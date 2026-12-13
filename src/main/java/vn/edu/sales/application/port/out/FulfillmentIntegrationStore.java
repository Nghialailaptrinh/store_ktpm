package vn.edu.sales.application.port.out;

import vn.edu.sales.domain.model.LegacyOrderSnapshot;
import vn.edu.sales.domain.model.PaymentRecord;
import vn.edu.sales.domain.model.PaymentStatus;
import vn.edu.sales.domain.model.Shipment;

import java.time.Instant;
import java.time.Duration;
import java.util.Optional;

public interface FulfillmentIntegrationStore {

    void insertPayment(PaymentRecord payment);

    boolean renewPendingSubmission(String paymentId, Instant now, Duration lease);

    boolean updatePaymentOutcome(
            String paymentId,
            PaymentStatus status,
            String providerTransactionId,
            String failureReason,
            Instant updatedAt
    );

    Optional<PaymentRecord> findLatestPaymentByOrderId(Long orderId);

    Optional<PaymentRecord> findPayment(String paymentId);

    long countPaymentAttemptsByOrderId(Long orderId);

    boolean blocksCancellation(Long orderId);

    void reserveShipment(Long orderId);

    boolean hasShipmentReservation(Long orderId);

    void releaseShipmentReservationIfUnconfirmed(Long orderId);

    void upsertShipment(Shipment shipment);

    Optional<Shipment> findShipmentByOrderId(Long orderId);

    boolean existsLiveOrderWithCode(String orderCode);

    Optional<LegacyOrderSnapshot> findImportedLegacyOrder(String sourceSystem, String sourceOrderCode);

    void insertLegacyOrder(LegacyOrderSnapshot snapshot);
}
