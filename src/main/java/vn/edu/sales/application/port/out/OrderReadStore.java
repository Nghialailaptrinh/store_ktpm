package vn.edu.sales.application.port.out;

import vn.edu.sales.application.service.OrderService;
import vn.edu.sales.domain.model.Order;
import vn.edu.sales.domain.model.OrderStatus;

import java.util.List;

public interface OrderReadStore {
    OrderService.OrderPage findPage(Long userId, OrderStatus status, String code, int page, int size);

    List<Order> findByIds(List<Long> ids);
}
