package vn.edu.sales.domain.model;

public enum OrderStatus {
    PENDING,
    PENDING_PAYMENT,
    CONFIRMED,
    SHIPPING,
    COMPLETED,
    CANCELLED,
    EXPIRED
}