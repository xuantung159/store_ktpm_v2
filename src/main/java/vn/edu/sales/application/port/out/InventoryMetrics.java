package vn.edu.sales.application.port.out;

/** Điểm nối số liệu cho E1 (Người 1 có thể thay bằng adapter Micrometer). */
public interface InventoryMetrics {
    void optimisticRetry();
}