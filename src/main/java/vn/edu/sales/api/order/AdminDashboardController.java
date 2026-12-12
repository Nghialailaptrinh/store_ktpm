package vn.edu.sales.api.order;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import vn.edu.sales.api.product.ProductController.PagedProducts;
import vn.edu.sales.api.product.ProductController.ProductResponse;
import vn.edu.sales.application.port.out.AdminDashboardReadStore;
import vn.edu.sales.application.port.out.ProductPage;
import vn.edu.sales.application.port.out.SalesProjectionPort;
import vn.edu.sales.application.service.AdminDashboardQueryService;
import vn.edu.sales.application.service.ProductImageService;
import vn.edu.sales.application.service.ProductQueryService;
import vn.edu.sales.domain.model.Product;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/admin")
public class AdminDashboardController {
    private final AdminDashboardQueryService dashboardService;
    private final ProductQueryService productQueryService;
    private final ProductImageService productImageService;

    public AdminDashboardController(
            AdminDashboardQueryService dashboardService,
            ProductQueryService productQueryService
    ) {
        this(dashboardService, productQueryService, null);
    }

    @Autowired
    public AdminDashboardController(
            AdminDashboardQueryService dashboardService,
            ProductQueryService productQueryService,
            @Autowired(required = false) ProductImageService productImageService
    ) {
        this.dashboardService = dashboardService;
        this.productQueryService = productQueryService;
        this.productImageService = productImageService;
    }

    @GetMapping("/dashboard/summary")
    public SummaryResponse summary() {
        AdminDashboardReadStore.Summary summary = dashboardService.getSummary();
        return new SummaryResponse(
                summary.totalActiveProducts(),
                summary.totalOrders(),
                summary.pendingOrders(),
                summary.completedRevenue()
        );
    }

    @GetMapping("/dashboard/projection-summary")
    public SalesProjectionPort.DashboardAnalyticsView projectionSummary(
            @RequestParam(defaultValue = "14") int days,
            @RequestParam(defaultValue = "5") int topProducts
    ) {
        return dashboardService.getProjectedAnalytics(days, topProducts);
    }

    @GetMapping("/dashboard/analytics-live")
    public SalesProjectionPort.DashboardAnalyticsView liveTransactionalAnalytics(
            @RequestParam(defaultValue = "14") int days,
            @RequestParam(defaultValue = "5") int topProducts
    ) {
        return dashboardService.getLiveTransactionalAnalytics(days, topProducts);
    }

    @PostMapping("/dashboard/projections/rebuild")
    public SalesProjectionPort.RebuildReport rebuildProjections() {
        return dashboardService.rebuildProjections();
    }

    @GetMapping("/products")
    public PagedProducts adminProducts(
            @RequestParam(defaultValue = "") String q,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "10") int size
    ) {
        ProductPage result = productQueryService.searchStrong(q, page, size);
        Map<Long, String> imageUrls = productImageService == null
                ? Map.of()
                : productImageService.resolvePrimaryImageUrls(result.items().stream().map(Product::id).toList());
        return new PagedProducts(
                result.items().stream().map(p -> ProductResponse.from(p, imageUrls.get(p.id()))).toList(),
                result.page(),
                result.size(),
                result.totalElements(),
                result.totalPages()
        );
    }

    @GetMapping("/products/low-stock")
    public List<ProductResponse> lowStockProducts(
            @RequestParam(defaultValue = "5") int threshold,
            @RequestParam(defaultValue = "5") int limit
    ) {
        return productQueryService.findLowStock(threshold, limit)
                .stream()
                .map(ProductResponse::from)
                .toList();
    }

    public record SummaryResponse(
            long totalActiveProducts,
            long totalOrders,
            long pendingOrders,
            BigDecimal completedRevenue
    ) {}
}
