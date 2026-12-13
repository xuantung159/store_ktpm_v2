package vn.edu.sales.application.services;

import vn.edu.sales.application.port.out.InventoryDeductionStrategy;
import vn.edu.sales.application.port.out.ProductRepository;
import vn.edu.sales.domain.exception.BusinessConflictException;
import vn.edu.sales.domain.exception.ResourceNotFoundException;
import vn.edu.sales.domain.model.Product;
import vn.edu.sales.domain.model.ProductStatus;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.stream.Collectors;

/** Mốc Pha 1: SELECT ... FOR UPDATE theo productId tăng dần. Optimistic kế thừa, chỉ đổi cách đọc. */
public class PessimisticInventoryDeductionStrategy implements InventoryDeductionStrategy {
    protected final ProductRepository products;

    public PessimisticInventoryDeductionStrategy(ProductRepository products) {
        this.products = products;
    }

    protected List<Product> load(List<Long> sortedIds) {
        return products.findAllByIdsForUpdate(sortedIds);
    }

    @Override
    public List<Product> deduct(Map<Long, Integer> quantities) {
        Map<Long, Integer> sorted = new TreeMap<>(quantities);
        Map<Long, Product> found = load(new ArrayList<>(sorted.keySet())).stream()
                .collect(Collectors.toMap(Product::id, Function.identity()));
        List<Product> before = new ArrayList<>();
        List<Product> after = new ArrayList<>();
        for (Map.Entry<Long, Integer> entry : sorted.entrySet()) {
            Product product = found.get(entry.getKey());
            if (product == null || product.status() != ProductStatus.ACTIVE) {
                throw new ResourceNotFoundException("Không tìm thấy sản phẩm: " + entry.getKey());
            }
            if (product.stockQuantity() < entry.getValue()) {
                throw new BusinessConflictException("Không đủ tồn kho cho sản phẩm: " + product.name());
            }
            before.add(product);
            after.add(product.withStock(product.stockQuantity() - entry.getValue()));
        }
        products.saveAll(after);
        return before;
    }
}