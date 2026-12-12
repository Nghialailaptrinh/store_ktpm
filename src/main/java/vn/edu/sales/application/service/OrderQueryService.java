package vn.edu.sales.application.service;

import vn.edu.sales.application.model.OrderPage;

import vn.edu.sales.application.port.out.OrderReadStore;
import vn.edu.sales.domain.model.OrderStatus;

public class OrderQueryService {
    private final OrderReadStore orders;

    public OrderQueryService(OrderReadStore orders) {
        this.orders = orders;
    }

    public OrderPage findMine(Long userId, int page, int size) {
        return orders.findPage(userId, null, "", page, size);
    }

    public OrderPage findMine(Long userId, OrderStatus status, String code, int page, int size) {
        return orders.findPage(userId, status, code, page, size);
    }

    public OrderPage findAll(OrderStatus status, int page, int size) {
        return orders.findPage(null, status, "", page, size);
    }

    public OrderPage findAll(OrderStatus status, String code, int page, int size) {
        return orders.findPage(null, status, code, page, size);
    }
}
