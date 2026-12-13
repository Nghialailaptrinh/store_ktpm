package vn.edu.sales.api.system;

import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import vn.edu.sales.application.service.OrderIntegrationService;
import vn.edu.sales.application.service.OrderIntegrationService.OrderFulfillmentView;
import vn.edu.sales.application.service.OrderIntegrationService.ResilienceOverview;
import vn.edu.sales.domain.model.LegacyOrderSnapshot;
import vn.edu.sales.domain.model.PaymentRecord;
import vn.edu.sales.domain.model.Shipment;

@RestController
@RequestMapping("/api/admin/integrations")
public class AdminIntegrationController {
    private final OrderIntegrationService integrations;

    public AdminIntegrationController(OrderIntegrationService integrations) {
        this.integrations = integrations;
    }

    @GetMapping("/resilience")
    public ResilienceOverview getResilienceOverview(Authentication authentication) {
        return integrations.getResilienceOverview(authentication.getName());
    }

    @GetMapping("/orders/{id}/fulfillment")
    public OrderFulfillmentView getAdminOrderFulfillment(
            Authentication authentication,
            @PathVariable Long id
    ) {
        return integrations.getFulfillmentForAdmin(authentication.getName(), id);
    }

    @PostMapping("/orders/{id}/payments/reconcile")
    public PaymentRecord reconcilePaymentAsAdmin(
            Authentication authentication,
            @PathVariable Long id
    ) {
        return integrations.reconcilePayment(authentication.getName(), id, true);
    }

    @PostMapping("/orders/{id}/shipment")
    public Shipment createOrSyncShipmentAsAdmin(
            Authentication authentication,
            @PathVariable Long id
    ) {
        return integrations.createOrSyncShipment(authentication.getName(), id, true);
    }

    @PostMapping("/orders/{id}/shipment/reconcile")
    public OrderFulfillmentView reconcileShipmentAsAdmin(
            Authentication authentication,
            @PathVariable Long id
    ) {
        return integrations.reconcileShipment(authentication.getName(), id, true);
    }

    @PostMapping("/legacy-orders/{legacyCode}/import")
    public LegacyOrderSnapshot importLegacyOrder(
            Authentication authentication,
            @PathVariable String legacyCode
    ) {
        return integrations.importLegacyOrder(authentication.getName(), legacyCode);
    }
}
