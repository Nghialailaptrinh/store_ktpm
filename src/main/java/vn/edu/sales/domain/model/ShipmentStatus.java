package vn.edu.sales.domain.model;

public enum ShipmentStatus {
    PENDING,
    SHIPPING,
    DELIVERED,
    RETURNED;

    public boolean canAdvanceTo(ShipmentStatus next) {
        return switch (this) {
            case PENDING -> true;
            case SHIPPING -> next != PENDING;
            case DELIVERED -> next == DELIVERED || next == RETURNED;
            case RETURNED -> next == RETURNED;
        };
    }
}
