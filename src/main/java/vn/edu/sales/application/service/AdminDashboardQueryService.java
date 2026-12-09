package vn.edu.sales.application.service;

import vn.edu.sales.application.port.out.AdminDashboardReadStore;

public class AdminDashboardQueryService {
    private final AdminDashboardReadStore readStore;

    public AdminDashboardQueryService(AdminDashboardReadStore readStore) {
        this.readStore = readStore;
    }

    public AdminDashboardReadStore.Summary getSummary() {
        return readStore.loadSummary();
    }
}
