package vn.edu.sales.application.port.out;

public interface ReportDataReadPort {

    String buildRevenueReportCsv();

    String buildOrdersReportCsv(int maxRows);

    String buildInventoryReportCsv();

    String buildTopProductsReportCsv(int topLimit);

    String buildOrderInvoiceText(Long orderId);
}
