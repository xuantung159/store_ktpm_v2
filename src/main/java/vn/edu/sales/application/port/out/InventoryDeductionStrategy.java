package vn.edu.sales.application.port.out;

import vn.edu.sales.domain.model.Product;

import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/** Chiến lược trừ tồn kho khi đặt đơn; chọn bằng cờ INVENTORY_STRATEGY. */
public interface InventoryDeductionStrategy {

    /**
     * Trừ kho trong transaction hiện tại. quantities: productId -> số lượng.
     * Xử lý theo productId tăng dần (chống deadlock). Ném ResourceNotFoundException nếu sản phẩm
     * không có/không ACTIVE, BusinessConflictException nếu thiếu tồn kho.
     * Trả về sản phẩm ở trạng thái TRƯỚC khi trừ, theo productId tăng dần.
     */
    List<Product> deduct(Map<Long, Integer> quantities);

    /** Bọc toàn bộ transaction; optimistic override để thử lại cả transaction khi xung đột. */
    default <T> T execute(TransactionRunner transactions, Supplier<T> work) {
        return transactions.execute(work);
    }
}