package vn.edu.sales.infrastructure.persistence.order;

import jakarta.persistence.EntityManager;
import jakarta.persistence.criteria.CriteriaBuilder;
import jakarta.persistence.criteria.CriteriaQuery;
import jakarta.persistence.criteria.Predicate;
import jakarta.persistence.criteria.Root;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Repository;
import vn.edu.sales.application.port.out.OrderSearchStore;
import vn.edu.sales.domain.model.OrderStatus;
import vn.edu.sales.infrastructure.persistence.DatabaseCircuitBreakerGuard;

import java.util.ArrayList;
import java.util.List;

/**
 * Task 3.2 (ORDER_SEARCH_MODE=batch). Unlike {@link JdbcOrderSearchStore}, the SQL contains only
 * the conditions for filters that are actually provided, instead of always using the fixed
 * {@code (? IS NULL OR column = ?)} pattern for every field.
 * This makes a customer lookup use a plain {@code WHERE user_id = ?}, matching
 * idx_orders_user_created_at (user_id, created_at) for both filtering and ORDER BY.
 *
 * <p>All values are bound parameters (no string concatenation into SQL).
 */
@Repository
@ConditionalOnProperty(name = "app.order.search-mode", havingValue = "batch")
public class CriteriaOrderSearchStore implements OrderSearchStore {
    private final EntityManager entityManager;
    private final DatabaseCircuitBreakerGuard dbGuard;

    public CriteriaOrderSearchStore(EntityManager entityManager) {
        this(entityManager, DatabaseCircuitBreakerGuard.noop());
    }

    @Autowired
    public CriteriaOrderSearchStore(EntityManager entityManager, DatabaseCircuitBreakerGuard dbGuard) {
        this.entityManager = entityManager;
        this.dbGuard = dbGuard == null ? DatabaseCircuitBreakerGuard.noop() : dbGuard;
    }

    @Override
    public Result search(Long customerUserId, OrderStatus status, String code, int page, int size) {
        if (page < 0 || size < 1 || size > 100) {
            throw new IllegalArgumentException("page phải >= 0, size từ 1 đến 100");
        }
        String query = code == null ? "" : code;
        return dbGuard.execute(() -> {
            CriteriaBuilder cb = entityManager.getCriteriaBuilder();

            CriteriaQuery<Long> countQuery = cb.createQuery(Long.class);
            Root<OrderJpaEntity> countRoot = countQuery.from(OrderJpaEntity.class);
            countQuery.select(cb.count(countRoot)).where(filters(cb, countRoot, customerUserId, status, query));
            Long counted = entityManager.createQuery(countQuery).getSingleResult();
            long total = counted == null ? 0 : counted;

            long offset = (long) page * size;
            if (offset >= total) return new Result(List.of(), total);

            CriteriaQuery<Long> idQuery = cb.createQuery(Long.class);
            Root<OrderJpaEntity> root = idQuery.from(OrderJpaEntity.class);
            idQuery.select(root.<Long>get("id"))
                    .where(filters(cb, root, customerUserId, status, query))
                    .orderBy(cb.desc(root.get("createdAt")), cb.desc(root.get("id")));
            List<Long> ids = entityManager.createQuery(idQuery)
                    .setFirstResult(Math.toIntExact(offset))
                    .setMaxResults(size)
                    .getResultList();
            return new Result(ids, total);
        });
    }

    private static Predicate[] filters(CriteriaBuilder cb, Root<OrderJpaEntity> root,
                                       Long customerUserId, OrderStatus status, String code) {
        List<Predicate> predicates = new ArrayList<>(3);
        if (customerUserId != null) predicates.add(cb.equal(root.<Long>get("userId"), customerUserId));
        if (status != null) predicates.add(cb.equal(root.<OrderStatus>get("status"), status));
        if (!code.isEmpty()) predicates.add(cb.like(root.<String>get("orderCode"), "%" + code + "%"));
        return predicates.toArray(Predicate[]::new);
    }
}