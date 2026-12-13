package vn.edu.sales.api.order;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import vn.edu.sales.application.service.OrderIntegrationService;
import vn.edu.sales.application.service.OrderIntegrationService.OrderFulfillmentView;
import vn.edu.sales.domain.model.PaymentRecord;
import vn.edu.sales.domain.model.Shipment;
import vn.edu.sales.domain.model.ShippingQuote;

@RestController
@RequestMapping("/api/orders")
public class CustomerOrderIntegrationController {
    private final OrderIntegrationService integrations;

    public CustomerOrderIntegrationController(OrderIntegrationService integrations) {
        this.integrations = integrations;
    }

    @PostMapping("/shipping-quotes")
    public ShippingQuote quoteShipping(@Valid @RequestBody ShippingQuoteRequest request) {
        return integrations.quoteShippingFee(request.destinationAddress(), request.itemCount());
    }

    @GetMapping("/{id}/fulfillment")
    public OrderFulfillmentView getOrderFulfillment(
            Authentication authentication,
            @PathVariable Long id
    ) {
        return integrations.getFulfillmentForCustomer(authentication.getName(), id);
    }

    @PostMapping("/{id}/payments")
    public PaymentRecord initiateOrderPayment(
            Authentication authentication,
            @PathVariable Long id,
            @Valid @RequestBody InitiatePaymentRequest request
    ) {
        return integrations.initiateTrialPayment(
                authentication.getName(),
                id,
                request != null ? request.paymentToken() : "tok_ok"
        );
    }

    @PostMapping("/{id}/payments/reconcile")
    public PaymentRecord reconcileOrderPayment(
            Authentication authentication,
            @PathVariable Long id
    ) {
        return integrations.reconcilePayment(authentication.getName(), id, false);
    }

    @PostMapping("/{id}/shipment")
    public Shipment createOrSyncOrderShipment(
            Authentication authentication,
            @PathVariable Long id
    ) {
        return integrations.createOrSyncShipment(authentication.getName(), id, false);
    }

    @PostMapping("/{id}/shipment/reconcile")
    public OrderFulfillmentView reconcileOrderShipment(
            Authentication authentication,
            @PathVariable Long id
    ) {
        return integrations.reconcileShipment(authentication.getName(), id, false);
    }

    public record ShippingQuoteRequest(
            @NotBlank @Size(max = 500) String destinationAddress,
            @Min(1) @Max(500) int itemCount
    ) {}

    public record InitiatePaymentRequest(
            @NotBlank @Size(max = 64) String paymentToken
    ) {}
}
