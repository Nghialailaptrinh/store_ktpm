package vn.edu.sales.application.service;

import vn.edu.sales.application.port.out.DomainEventOutboxPort;
import vn.edu.sales.application.port.out.FulfillmentIntegrationStore;
import vn.edu.sales.application.port.out.LegacyOrderGatewayPort;
import vn.edu.sales.application.port.out.OrderRepository;
import vn.edu.sales.application.port.out.PaymentGatewayPort;
import vn.edu.sales.application.port.out.ResilienceTelemetryPort;
import vn.edu.sales.application.port.out.ShippingGatewayPort;
import vn.edu.sales.application.port.out.TransactionRunner;
import vn.edu.sales.application.port.out.UserRepository;
import vn.edu.sales.domain.exception.BusinessConflictException;
import vn.edu.sales.domain.exception.ExternalProviderTimeoutUnknownException;
import vn.edu.sales.domain.exception.ExternalProviderUnavailableException;
import vn.edu.sales.domain.exception.ForbiddenOperationException;
import vn.edu.sales.domain.exception.ResourceNotFoundException;
import vn.edu.sales.domain.model.LegacyOrderSnapshot;
import vn.edu.sales.domain.model.Order;
import vn.edu.sales.domain.model.OrderStatus;
import vn.edu.sales.domain.model.PaymentRecord;
import vn.edu.sales.domain.model.PaymentStatus;
import vn.edu.sales.domain.model.Role;
import vn.edu.sales.domain.model.Shipment;
import vn.edu.sales.domain.model.ShippingAddress;
import vn.edu.sales.domain.model.ShippingQuote;
import vn.edu.sales.domain.model.User;
import vn.edu.sales.domain.model.UserStatus;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Orchestrates external Shipping, Payment, and Legacy Order operations via Anti-Corruption Layer ports.
 *
 * Strict Transaction Boundary Invariant (Section VIII.4):
 *   NEVER holds a database transaction or HikariCP connection open across outbound HTTP network calls!
 *   Uses short localized DB transactions before and after network execution, recording indeterminate
 *   payment timeouts as {@link PaymentStatus#UNKNOWN} so retries never double-charge a customer.
 */
public class OrderIntegrationService {
    public static final String SHIPPING_PROVIDER_KEY = "shippingProvider";
    public static final String PAYMENT_PROVIDER_KEY = "paymentProvider";

    private static final Duration PAYMENT_SUBMISSION_LEASE = Duration.ofMinutes(2);

    private final ShippingGatewayPort shippingGateway;
    private final PaymentGatewayPort paymentGateway;
    private final LegacyOrderGatewayPort legacyGateway;
    private final FulfillmentIntegrationStore fulfillmentStore;
    private final OrderRepository orders;
    private final UserRepository users;
    private final TransactionRunner transactions;
    private final ResilienceTelemetryPort resilienceTelemetry;
    private final DomainEventOutboxPort outbox;
    private final Clock clock;

    public OrderIntegrationService(
            ShippingGatewayPort shippingGateway,
            PaymentGatewayPort paymentGateway,
            LegacyOrderGatewayPort legacyGateway,
            FulfillmentIntegrationStore fulfillmentStore,
            OrderRepository orders,
            UserRepository users,
            TransactionRunner transactions,
            ResilienceTelemetryPort resilienceTelemetry,
            DomainEventOutboxPort outbox
    ) {
        this(
                shippingGateway,
                paymentGateway,
                legacyGateway,
                fulfillmentStore,
                orders,
                users,
                transactions,
                resilienceTelemetry,
                outbox,
                Clock.systemUTC()
        );
    }

    public OrderIntegrationService(
            ShippingGatewayPort shippingGateway,
            PaymentGatewayPort paymentGateway,
            LegacyOrderGatewayPort legacyGateway,
            FulfillmentIntegrationStore fulfillmentStore,
            OrderRepository orders,
            UserRepository users,
            TransactionRunner transactions,
            ResilienceTelemetryPort resilienceTelemetry,
            DomainEventOutboxPort outbox,
            Clock clock
    ) {
        this.shippingGateway = shippingGateway;
        this.paymentGateway = paymentGateway;
        this.legacyGateway = legacyGateway;
        this.fulfillmentStore = fulfillmentStore;
        this.orders = orders;
        this.users = users;
        this.transactions = transactions;
        this.resilienceTelemetry = resilienceTelemetry;
        this.outbox = outbox;
        this.clock = clock;
    }

    public ShippingQuote quoteShippingFee(String destinationAddress, int itemCount) {
        if (destinationAddress == null || destinationAddress.trim().isEmpty()) {
            throw new IllegalArgumentException("Địa chỉ nhận hàng không được để trống");
        }
        if (itemCount < 1 || itemCount > 500) {
            throw new IllegalArgumentException("Số lượng sản phẩm ước tính phải từ 1 đến 500");
        }
        // Executed completely outside any DB transaction; never fabricates fee=0 on failure!
        return shippingGateway.requestFeeQuote(destinationAddress.trim(), itemCount);
    }

    public OrderFulfillmentView getFulfillmentForCustomer(String actorEmail, Long orderId) {
        User customer = requireActiveUser(actorEmail);
        Order order = requireOwnedOrder(customer.id(), orderId);
        return buildFulfillmentView(order);
    }

    public OrderFulfillmentView getFulfillmentForAdmin(String actorEmail, Long orderId) {
        requireActiveAdmin(actorEmail);
        Order order = orders.findById(orderId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy đơn hàng: " + orderId));
        return buildFulfillmentView(order);
    }

    public PaymentRecord initiateTrialPayment(String actorEmail, Long orderId, String paymentToken) {
        User customer = requireActiveUser(actorEmail);
        String safeToken = (paymentToken == null || paymentToken.isBlank()) ? "tok_ok" : paymentToken.trim();

        // Phase 1: Short DB Transaction — validate ownership, server-authoritative amount, and guard against duplicate/UNKNOWN charge
        record PreparedPayment(Order order, PaymentRecord pendingRecord, boolean reuseExisting, boolean resumedExpiredLease) {}
        PreparedPayment prepared = transactions.execute(() -> {
            Order order = orders.findByIdForUpdate(orderId)
                    .filter(found -> found.userId().equals(customer.id()))
                    .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy đơn hàng: " + orderId));
            if (order.status() == OrderStatus.CANCELLED) {
                throw new BusinessConflictException("Không thể thanh toán cho đơn hàng đã hủy");
            }
            Optional<PaymentRecord> latestOpt = fulfillmentStore.findLatestPaymentByOrderId(orderId);
            if (latestOpt.isPresent()) {
                PaymentRecord latest = latestOpt.get();
                if (latest.status() == PaymentStatus.PENDING
                        && fulfillmentStore.renewPendingSubmission(latest.paymentId(), Instant.now(clock), PAYMENT_SUBMISSION_LEASE)) {
                    return new PreparedPayment(order, latest, false, true);
                }
                if (latest.status() == PaymentStatus.CONFIRMED || latest.status() == PaymentStatus.PENDING) {
                    return new PreparedPayment(order, latest, true, false);
                }
                if (latest.status() == PaymentStatus.UNKNOWN) {
                    throw new BusinessConflictException(
                            "Giao dịch trước đó đang ở trạng thái UNKNOWN (chưa xác định kết quả từ cổng thanh toán). "
                                    + "Vui lòng bấm Đối soát trạng thái trước để tránh thanh toán trùng."
                    );
                }
            }
            if (latestOpt.isPresent() && latestOpt.get().status() != PaymentStatus.FAILED) {
                throw new BusinessConflictException("Không thể tạo thêm giao dịch cho đơn hàng này");
            }
            long attemptNo = fulfillmentStore.countPaymentAttemptsByOrderId(orderId) + 1;
            Instant now = Instant.now(clock);
            PaymentRecord pending = new PaymentRecord(
                    UUID.randomUUID().toString(),
                    order.id(),
                    customer.id(),
                    order.totalAmount(),
                    "VND",
                    PaymentStatus.PENDING,
                    null,
                    "PAY-" + order.orderCode() + "-ATT-" + attemptNo,
                    null,
                    now,
                    now
            );
            fulfillmentStore.insertPayment(pending);
            return new PreparedPayment(order, pending, false, false);
        });

        if (prepared.reuseExisting()) {
            return prepared.pendingRecord();
        }

        // Phase 2: Outbound HTTP call strictly OUTSIDE any DB transaction
        PaymentRecord pending = prepared.pendingRecord();
        Order order = prepared.order();
        try {
            if (prepared.resumedExpiredLease()) {
                // Reconcile first before re-posting charge so an already-settled or declined provider transaction
                // is recovered faithfully without allowing a new request payload/token to alter the original intent.
                Optional<PaymentGatewayPort.ChargeOutcome> existingRemote =
                        paymentGateway.lookupByIdempotencyKey(pending.idempotencyKey());
                if (existingRemote.isPresent()) {
                    recordOutcome(order, pending, existingRemote.get());
                    return fulfillmentStore.findPayment(pending.paymentId()).orElseThrow();
                }
            }
            PaymentGatewayPort.ChargeOutcome outcome = paymentGateway.charge(
                    new PaymentGatewayPort.ChargeCommand(
                            order.orderCode(),
                            pending.amount(),
                            pending.currency(),
                            safeToken,
                            pending.idempotencyKey()
                    )
            );
            recordOutcome(order, pending, outcome);
        } catch (ExternalProviderTimeoutUnknownException timeoutUnknown) {
            // Indeterminate network timeout after sending charge -> transition to UNKNOWN (never FAILED, never auto-new-tx!)
            Instant now = Instant.now(clock);
            transactions.execute(() -> {
                fulfillmentStore.updatePaymentOutcome(
                        pending.paymentId(),
                        PaymentStatus.UNKNOWN,
                        null,
                        timeoutUnknown.getMessage(),
                        now
                );
                return null;
            });
        } catch (ExternalProviderUnavailableException unavailable) {
            Instant now = Instant.now(clock);
            transactions.execute(() -> {
                fulfillmentStore.updatePaymentOutcome(
                        pending.paymentId(),
                        PaymentStatus.UNKNOWN,
                        null,
                        unavailable.getReasonCode() + ": " + unavailable.getMessage(),
                        now
                );
                return null;
            });
            throw unavailable;
        }

        return fulfillmentStore.findPayment(pending.paymentId()).orElseThrow();
    }

    public PaymentRecord reconcilePayment(String actorEmail, Long orderId, boolean adminActor) {
        Order order;
        if (adminActor) {
            requireActiveAdmin(actorEmail);
            order = orders.findById(orderId)
                    .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy đơn hàng: " + orderId));
        } else {
            User customer = requireActiveUser(actorEmail);
            order = requireOwnedOrder(customer.id(), orderId);
        }

        PaymentRecord latest = fulfillmentStore.findLatestPaymentByOrderId(orderId)
                .orElseThrow(() -> new ResourceNotFoundException("Đơn hàng chưa có giao dịch thanh toán để đối soát"));
        if (latest.status() == PaymentStatus.CONFIRMED || latest.status() == PaymentStatus.FAILED) {
            return latest;
        }

        // Query provider outside DB transaction using the stored idempotencyKey
        Optional<PaymentGatewayPort.ChargeOutcome> remoteOpt =
                paymentGateway.lookupByIdempotencyKey(latest.idempotencyKey());
        remoteOpt.ifPresent(outcome -> recordOutcome(order, latest, outcome));
        return fulfillmentStore.findPayment(latest.paymentId()).orElseThrow();
    }

    private void recordOutcome(Order order, PaymentRecord attempt, PaymentGatewayPort.ChargeOutcome outcome) {
        if (outcome.status() == PaymentStatus.CONFIRMED) {
            validateApprovedAmountAndCurrency(attempt.amount(), outcome);
        }
        Instant now = Instant.now(clock);
        transactions.execute(() -> {
            orders.findByIdForUpdate(order.id()).orElseThrow();
            boolean changed = fulfillmentStore.updatePaymentOutcome(attempt.paymentId(), outcome.status(),
                    outcome.providerTransactionId(), outcome.declineReason(), now);
            if (changed && outcome.status() == PaymentStatus.CONFIRMED) {
                outbox.enqueue("PaymentConfirmed", "payment.confirmed", "ORDER", String.valueOf(order.id()),
                        now.toEpochMilli(), Map.of("orderId", order.id(), "orderCode", order.orderCode(),
                                "userId", order.userId(), "paymentId", attempt.paymentId(),
                                "providerTxId", outcome.providerTransactionId(), "amount", attempt.amount()));
            }
            return null;
        });
    }

    public Shipment createOrSyncShipment(String actorEmail, Long orderId, boolean adminActor) {
        Order order;
        if (adminActor) {
            requireActiveAdmin(actorEmail);
            order = orders.findById(orderId)
                    .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy đơn hàng: " + orderId));
        } else {
            User customer = requireActiveUser(actorEmail);
            order = requireOwnedOrder(customer.id(), orderId);
        }
        if (order.status() == OrderStatus.CANCELLED) {
            throw new BusinessConflictException("Không thể tạo vận đơn cho đơn hàng đã hủy");
        }

        Optional<Shipment> existingLocal = fulfillmentStore.findShipmentByOrderId(orderId);
        BigDecimal fee = existingLocal.map(Shipment::shippingFee).orElseGet(() ->
                shippingGateway.requestFeeQuote(order.shippingAddress(), Math.max(1, order.items().size())).feeVnd());
        transactions.execute(() -> {
            Order locked = orders.findByIdForUpdate(orderId).orElseThrow();
            if (locked.status() == OrderStatus.CANCELLED) {
                throw new BusinessConflictException("Không thể giao đơn đã hủy");
            }
            fulfillmentStore.reserveShipment(orderId);
            return null;
        });
        Shipment remoteShipment;
        if (existingLocal.isPresent()) {
            // Sync latest status from external carrier outside DB transaction
            remoteShipment = shippingGateway.fetchShipmentByOrderCode(order.id(), order.orderCode())
                    .orElseGet(() -> shippingGateway.createOrGetShipment(
                            order.id(),
                            order.orderCode(),
                            new ShippingAddress(order.recipientName(), order.recipientPhone(), order.shippingAddress()),
                            existingLocal.get().shippingFee()
                    ));
        } else {
            try {
                remoteShipment = shippingGateway.createOrGetShipment(
                        order.id(),
                        order.orderCode(),
                        new ShippingAddress(order.recipientName(), order.recipientPhone(), order.shippingAddress()),
                        fee
                );
            } catch (RuntimeException createErr) {
                Optional<Shipment> recovered = tryReconcileDanglingShipmentReservation(order);
                if (recovered.isPresent()) {
                    return recovered.get();
                }
                throw createErr;
            }
        }

        return persistVerifiedShipment(order, existingLocal, remoteShipment);
    }

    public OrderFulfillmentView reconcileShipment(String actorEmail, Long orderId, boolean adminActor) {
        Order order;
        if (adminActor) {
            requireActiveAdmin(actorEmail);
            order = orders.findById(orderId)
                    .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy đơn hàng: " + orderId));
        } else {
            User customer = requireActiveUser(actorEmail);
            order = requireOwnedOrder(customer.id(), orderId);
        }
        if (fulfillmentStore.findShipmentByOrderId(orderId).isEmpty()
                && fulfillmentStore.hasShipmentReservation(orderId)) {
            Optional<Shipment> verifiedAtCarrier = shippingGateway.fetchShipmentByOrderCode(order.id(), order.orderCode());
            if (verifiedAtCarrier.isPresent()) {
                persistVerifiedShipment(order, Optional.empty(), verifiedAtCarrier.get());
            } else {
                releaseReservationWithOrderLock(order.id());
            }
        }
        return buildFulfillmentView(order);
    }

    private Optional<Shipment> tryReconcileDanglingShipmentReservation(Order order) {
        try {
            Optional<Shipment> verifiedAtCarrier = shippingGateway.fetchShipmentByOrderCode(order.id(), order.orderCode());
            if (verifiedAtCarrier.isPresent()) {
                return Optional.of(persistVerifiedShipment(order, Optional.empty(), verifiedAtCarrier.get()));
            }
            // Explicit HTTP 404 from carrier is positive business proof that no waybill was created -> release reservation
            releaseReservationWithOrderLock(order.id());
            return Optional.empty();
        } catch (RuntimeException indeterminateLookup) {
            // Carrier status remains indeterminate (503 / timeout / circuit open): NEVER release reservation blindly!
            return Optional.empty();
        }
    }

    private void releaseReservationWithOrderLock(Long orderId) {
        transactions.execute(() -> {
            orders.findByIdForUpdate(orderId).orElseThrow();
            fulfillmentStore.releaseShipmentReservationIfUnconfirmed(orderId);
            return null;
        });
    }

    private Shipment persistVerifiedShipment(
            Order order,
            Optional<Shipment> existingLocal,
            Shipment remoteShipment
    ) {
        Instant now = Instant.now(clock);
        Shipment toPersist = new Shipment(
                existingLocal.map(Shipment::shipmentId).orElseGet(() -> UUID.randomUUID().toString()),
                order.id(),
                order.orderCode(),
                remoteShipment.waybillCode(),
                remoteShipment.shippingFee(),
                remoteShipment.currency(),
                remoteShipment.status(),
                new ShippingAddress(order.recipientName(), order.recipientPhone(), order.shippingAddress()),
                existingLocal.map(Shipment::createdAt).orElse(now),
                now
        );
        transactions.execute(() -> {
            orders.findByIdForUpdate(order.id()).orElseThrow();
            Optional<Shipment> current = fulfillmentStore.findShipmentByOrderId(order.id());
            if (current.isEmpty() || current.get().status().canAdvanceTo(toPersist.status())) {
                fulfillmentStore.upsertShipment(toPersist);
            }
            return null;
        });
        return fulfillmentStore.findShipmentByOrderId(order.id()).orElseThrow();
    }

    public LegacyOrderSnapshot importLegacyOrder(String actorEmail, String legacyOrderCode) {
        requireActiveAdmin(actorEmail);
        if (legacyOrderCode == null || legacyOrderCode.isBlank()) {
            throw new IllegalArgumentException("Mã đơn hệ thống cũ không được để trống");
        }
        String code = legacyOrderCode.trim();
        LegacyOrderSnapshot remote = legacyGateway.fetchLegacyOrder(code)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy đơn hàng trên hệ thống cũ: " + code));

        return transactions.execute(() -> {
            if (fulfillmentStore.existsLiveOrderWithCode(remote.orderReference())) {
                throw new BusinessConflictException(
                        "Xung đột mã đơn: '" + remote.orderReference()
                                + "' trùng với đơn hàng đang hoạt động của Store (khác source system). Từ chối tự động ghi đè."
                );
            }
            Optional<LegacyOrderSnapshot> already = fulfillmentStore.findImportedLegacyOrder(
                    remote.sourceSystem(), remote.orderReference()
            );
            if (already.isPresent()) {
                LegacyOrderSnapshot prev = already.get();
                boolean sameData = prev.customerName().equals(remote.customerName())
                        && prev.totalAmountVnd().compareTo(remote.totalAmountVnd()) == 0
                        && prev.mappedStatus() == remote.mappedStatus();
                if (!sameData) {
                    throw new BusinessConflictException(
                            "Xung đột dữ liệu đơn hệ thống cũ '" + remote.orderReference()
                                    + "': tổng tiền hoặc khách hàng không khớp bản ghi đã đối chiếu trước đó."
                    );
                }
                return prev;
            }
            LegacyOrderSnapshot toSave = new LegacyOrderSnapshot(
                    remote.sourceSystem(),
                    remote.orderReference(),
                    remote.customerName(),
                    remote.customerPhone(),
                    remote.totalAmountVnd(),
                    remote.mappedStatus(),
                    Instant.now(clock)
            );
            fulfillmentStore.insertLegacyOrder(toSave);
            return toSave;
        });
    }

    public ResilienceOverview getResilienceOverview(String actorEmail) {
        requireActiveAdmin(actorEmail);
        return new ResilienceOverview(
                resilienceTelemetry.resilienceMode(),
                resilienceTelemetry.snapshots()
        );
    }

    private OrderFulfillmentView buildFulfillmentView(Order order) {
        Optional<PaymentRecord> payment = fulfillmentStore.findLatestPaymentByOrderId(order.id());
        Optional<Shipment> shipment = fulfillmentStore.findShipmentByOrderId(order.id());
        return new OrderFulfillmentView(
                order.id(),
                order.orderCode(),
                order.status().name(),
                order.totalAmount(),
                payment.orElse(null),
                shipment.orElse(null),
                resilienceTelemetry.isProviderDegraded(SHIPPING_PROVIDER_KEY),
                resilienceTelemetry.isProviderDegraded(PAYMENT_PROVIDER_KEY)
        );
    }

    private static void validateApprovedAmountAndCurrency(
            BigDecimal expectedVnd,
            PaymentGatewayPort.ChargeOutcome outcome
    ) {
        if (!"VND".equalsIgnoreCase(outcome.currency())) {
            throw new BusinessConflictException("Đơn vị tiền tệ phản hồi từ cổng thanh toán không khớp VND: " + outcome.currency());
        }
        if (outcome.approvedAmountVnd() == null || outcome.approvedAmountVnd().compareTo(expectedVnd) != 0) {
            throw new BusinessConflictException("Số tiền xác nhận từ cổng thanh toán không khớp giá trị đơn hàng");
        }
    }

    private Order requireOwnedOrder(Long userId, Long orderId) {
        Order order = orders.findById(orderId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy đơn hàng: " + orderId));
        if (!order.userId().equals(userId)) {
            throw new ResourceNotFoundException("Không tìm thấy đơn hàng: " + orderId);
        }
        return order;
    }

    private User requireActiveUser(String email) {
        if (email == null || email.isBlank()) {
            throw new ForbiddenOperationException("Yêu cầu đăng nhập");
        }
        return users.findByEmail(email.toLowerCase(Locale.ROOT))
                .filter(u -> u.status() == UserStatus.ACTIVE)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy tài khoản đang hoạt động"));
    }

    private User requireActiveAdmin(String email) {
        User u = requireActiveUser(email);
        if (u.role() != Role.ADMIN) {
            throw new ForbiddenOperationException("Chỉ ADMIN được phép thực hiện thao tác này");
        }
        return u;
    }

    public record OrderFulfillmentView(
            Long orderId,
            String orderCode,
            String orderStatus,
            BigDecimal orderTotalAmount,
            PaymentRecord payment,
            Shipment shipment,
            boolean shippingProviderDegraded,
            boolean paymentProviderDegraded
    ) {}

    public record ResilienceOverview(
            String resilienceMode,
            Map<String, ResilienceTelemetryPort.ProviderResilienceSnapshot> providers
    ) {}
}
