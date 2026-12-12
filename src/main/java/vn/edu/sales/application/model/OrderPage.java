package vn.edu.sales.application.model;

import vn.edu.sales.domain.model.Order;

import java.util.List;

public record OrderPage(List<Order> items, int page, int size, long totalElements, int totalPages) {}
