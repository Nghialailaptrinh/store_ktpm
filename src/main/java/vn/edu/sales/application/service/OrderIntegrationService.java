package vn.edu.sales.application.service;

import vn.edu.sales.application.port.out.CustomerCommandLock;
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

    private final ShippingGatewayPort shippingGateway;
    private final PaymentGatewayPort paymentGateway;
    private final LegacyOrderGatewayPort legacyGateway;
    private final FulfillmentIntegrationStore fulfillmentStore;
    private final OrderRepository orders;
    private final UserRepository users;
    private final CustomerCommandLock customerLocks;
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
            CustomerCommandLock customerLocks,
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
                customerLocks,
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
            CustomerCommandLock customerLocks,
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
        this.customerLocks = customerLocks;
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
        record PreparedPayment(Order order, PaymentRecord pendingRecord, boolean alreadyConfirmed) {}
        PreparedPayment prepared = transactions.execute(() -> {
            customerLocks.lock(customer.id());
            Order order = requireOwnedOrder(customer.id(), orderId);
            if (order.status() == OrderStatus.CANCELLED) {
                throw new BusinessConflictException("Không thể thanh toán cho đơn hàng đã hủy");
            }
            Optional<PaymentRecord> latestOpt = fulfillmentStore.findLatestPaymentByOrderId(orderId);
            if (latestOpt.isPresent()) {
                PaymentRecord latest = latestOpt.get();
                if (latest.status() == PaymentStatus.CONFIRMED) {
                    return new PreparedPayment(order, latest, true);
                }
                if (latest.status() == PaymentStatus.UNKNOWN) {
                    throw new BusinessConflictException(
                            "Giao dịch trước đó đang ở trạng thái UNKNOWN (chưa xác định kết quả từ cổng thanh toán). "
                                    + "Vui lòng bấm Đối soát trạng thái trước để tránh thanh toán trùng."
                    );
                }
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
            return new PreparedPayment(order, pending, false);
        });

        if (prepared.alreadyConfirmed()) {
            return prepared.pendingRecord();
        }

        // Phase 2: Outbound HTTP call strictly OUTSIDE any DB transaction
        PaymentRecord pending = prepared.pendingRecord();
        Order order = prepared.order();
        try {
            PaymentGatewayPort.ChargeOutcome outcome = paymentGateway.charge(
                    new PaymentGatewayPort.ChargeCommand(
                            order.orderCode(),
                            order.totalAmount(),
                            "VND",
                            safeToken,
                            pending.idempotencyKey()
                    )
            );
            Instant now = Instant.now(clock);
            if (outcome.status() == PaymentStatus.CONFIRMED) {
                validateApprovedAmountAndCurrency(order.totalAmount(), outcome);
                transactions.execute(() -> {
                    fulfillmentStore.updatePaymentOutcome(
                            pending.paymentId(),
                            PaymentStatus.CONFIRMED,
                            outcome.providerTransactionId(),
                            null,
                            now
                    );
                    if (outbox != null) {
                        outbox.enqueue(
                                "PaymentConfirmed",
                                "payment.confirmed",
                                "ORDER",
                                String.valueOf(order.id()),
                                now.toEpochMilli(),
                                Map.of(
                                        "orderId", order.id(),
                                        "orderCode", order.orderCode(),
                                        "userId", order.userId(),
                                        "paymentId", pending.paymentId(),
                                        "providerTxId", outcome.providerTransactionId(),
                                        "amount", order.totalAmount()
                                )
                        );
                    }
                    return null;
                });
            } else {
                String declineMsg = outcome.declineReason() != null ? outcome.declineReason() : "PAYMENT_DECLINED";
                transactions.execute(() -> {
                    fulfillmentStore.updatePaymentOutcome(
                            pending.paymentId(),
                            PaymentStatus.FAILED,
                            outcome.providerTransactionId(),
                            declineMsg,
                            now
                    );
                    return null;
                });
            }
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
                        PaymentStatus.FAILED,
                        null,
                        unavailable.getReasonCode() + ": " + unavailable.getMessage(),
                        now
                );
                return null;
            });
            throw unavailable;
        }

        return fulfillmentStore.findLatestPaymentByOrderId(orderId).orElseThrow();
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
        Instant now = Instant.now(clock);

        transactions.execute(() -> {
            if (remoteOpt.isEmpty()) {
                fulfillmentStore.updatePaymentOutcome(
                        latest.paymentId(),
                        PaymentStatus.FAILED,
                        null,
                        "Đối soát xác nhận cổng thanh toán chưa ghi nhận giao dịch; có thể thực hiện thanh toán lại.",
                        now
                );
            } else {
                PaymentGatewayPort.ChargeOutcome remote = remoteOpt.get();
                if (remote.status() == PaymentStatus.CONFIRMED) {
                    validateApprovedAmountAndCurrency(order.totalAmount(), remote);
                    fulfillmentStore.updatePaymentOutcome(
                            latest.paymentId(),
                            PaymentStatus.CONFIRMED,
                            remote.providerTransactionId(),
                            null,
                            now
                    );
                } else {
                    fulfillmentStore.updatePaymentOutcome(
                            latest.paymentId(),
                            PaymentStatus.FAILED,
                            remote.providerTransactionId(),
                            remote.declineReason() != null ? remote.declineReason() : "DECLINED_AT_PROVIDER",
                            now
                    );
                }
            }
            return null;
        });

        return fulfillmentStore.findLatestPaymentByOrderId(orderId).orElseThrow();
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
            ShippingQuote quote = shippingGateway.requestFeeQuote(
                    order.shippingAddress(),
                    Math.max(1, order.items().size())
            );
            remoteShipment = shippingGateway.createOrGetShipment(
                    order.id(),
                    order.orderCode(),
                    new ShippingAddress(order.recipientName(), order.recipientPhone(), order.shippingAddress()),
                    quote.feeVnd()
            );
        }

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
            fulfillmentStore.upsertShipment(toPersist);
            return null;
        });
        return fulfillmentStore.findShipmentByOrderId(orderId).orElseThrow();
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
