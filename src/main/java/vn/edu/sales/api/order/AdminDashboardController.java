package vn.edu.sales.api.order;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import vn.edu.sales.application.port.out.AdminDashboardReadStore;
import vn.edu.sales.application.service.AdminDashboardQueryService;

import java.math.BigDecimal;

@RestController
@RequestMapping("/api/admin/dashboard")
public class AdminDashboardController {
    private final AdminDashboardQueryService service;

    public AdminDashboardController(AdminDashboardQueryService service) {
        this.service = service;
    }

    @GetMapping("/summary")
    public SummaryResponse summary() {
        AdminDashboardReadStore.Summary summary = service.getSummary();
        return new SummaryResponse(
                summary.totalActiveProducts(),
                summary.totalOrders(),
                summary.pendingOrders(),
                summary.completedRevenue()
        );
    }

    public record SummaryResponse(
            long totalActiveProducts,
            long totalOrders,
            long pendingOrders,
            BigDecimal completedRevenue
    ) {}
}
