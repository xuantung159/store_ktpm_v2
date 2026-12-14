package vn.edu.sales.infrastructure.persistence.order;

import jakarta.persistence.EntityManager;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Repository;
import vn.edu.sales.application.port.out.OrderRepository;
import vn.edu.sales.domain.model.Order;
import vn.edu.sales.domain.model.OrderItem;
import vn.edu.sales.domain.model.OrderStatus;
import vn.edu.sales.infrastructure.persistence.DatabaseCircuitBreakerGuard;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

@Repository
public class OrderRepositoryAdapter implements OrderRepository {
    private final SpringDataOrderRepository repository;
    private final EntityManager entityManager;
    private final DatabaseCircuitBreakerGuard dbGuard;

    public OrderRepositoryAdapter(SpringDataOrderRepository repository, EntityManager entityManager) {
        this(repository, entityManager, DatabaseCircuitBreakerGuard.noop());
    }

    @Autowired
    public OrderRepositoryAdapter(SpringDataOrderRepository repository, EntityManager entityManager,
                                  DatabaseCircuitBreakerGuard dbGuard) {
        this.repository = repository;
        this.entityManager = entityManager;
        this.dbGuard = dbGuard == null ? DatabaseCircuitBreakerGuard.noop() : dbGuard;
    }

    @Override
    public Order save(Order order) {
        return dbGuard.execute(() -> {
            OrderJpaEntity saved = repository.saveAndFlush(toEntity(order));
            entityManager.refresh(saved);
            return toDomain(saved);
        });
    }

    @Override
    public Optional<Order> findById(Long id) {
        return dbGuard.execute(() -> repository.findWithItemsById(id).map(this::toDomain));
    }

    @Override
    public List<Order> findAllByIdsWithItems(List<Long> ids) {
        if (ids == null || ids.isEmpty()) return List.of();
        return dbGuard.execute(() -> {
            Map<Long, OrderJpaEntity> byId = new HashMap<>();
            for (OrderJpaEntity entity : repository.findAllWithItemsByIdIn(ids)) byId.put(entity.getId(), entity);
            // SQL IN không đảm bảo thứ tự: trả đúng thứ tự trang đã sắp xếp (created_at DESC, id DESC).
            return ids.stream().map(byId::get).filter(Objects::nonNull).map(this::toDomain).toList();
        });
    }

    @Override
    public Optional<Order> findByIdForUpdate(Long id) {
        return dbGuard.execute(() -> repository.findByIdForUpdate(id).map(this::toDomain));
    }

    @Override
    public List<Order> findAllByUserId(Long userId) {
        return dbGuard.execute(() -> repository.findAllByUserIdOrderByCreatedAtDesc(userId).stream()
                .map(this::toDomain).toList());
    }

    @Override
    public List<Order> findAll(OrderStatus status) {
        return dbGuard.execute(() -> {
            List<OrderJpaEntity> entities = status == null
                    ? repository.findAllByOrderByCreatedAtDesc()
                    : repository.findAllByStatusOrderByCreatedAtDesc(status);
            return entities.stream().map(this::toDomain).toList();
        });
    }

    private OrderJpaEntity toEntity(Order order) {
        OrderJpaEntity entity = new OrderJpaEntity(order.id(), order.orderCode(), order.userId(),
                order.recipientName(), order.recipientPhone(), order.shippingAddress(), order.status(),
                order.totalAmount(), order.createdAt(), order.updatedAt());
        order.items().forEach(item -> entity.addItem(new OrderItemJpaEntity(item.id(), item.productId(),
                item.productName(), item.unitPrice(), item.quantity())));
        return entity;
    }

    private Order toDomain(OrderJpaEntity entity) {
        List<OrderItem> items = entity.getItems().stream().map(item -> new OrderItem(item.getId(),
                item.getProductId(), item.getProductName(), item.getUnitPrice(), item.getQuantity(),
                item.getLineTotal())).toList();
        return new Order(entity.getId(), entity.getOrderCode(), entity.getUserId(), entity.getRecipientName(),
                entity.getRecipientPhone(), entity.getShippingAddress(), entity.getStatus(), entity.getTotalAmount(),
                entity.getCreatedAt(), entity.getUpdatedAt(), items);
    }
}