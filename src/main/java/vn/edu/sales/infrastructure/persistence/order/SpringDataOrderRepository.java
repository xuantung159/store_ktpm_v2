package vn.edu.sales.infrastructure.persistence.order;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import vn.edu.sales.domain.model.OrderStatus;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface SpringDataOrderRepository extends JpaRepository<OrderJpaEntity, Long> {
    @EntityGraph(attributePaths = "items")
    Optional<OrderJpaEntity> findWithItemsById(Long id);

    @EntityGraph(attributePaths = "items")
    List<OrderJpaEntity> findAllByUserIdOrderByCreatedAtDesc(Long userId);

    @EntityGraph(attributePaths = "items")
    List<OrderJpaEntity> findAllByOrderByCreatedAtDesc();

    @EntityGraph(attributePaths = "items")
    List<OrderJpaEntity> findAllByStatusOrderByCreatedAtDesc(OrderStatus status);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select distinct o from OrderJpaEntity o left join fetch o.items where o.id = :id")
    Optional<OrderJpaEntity> findByIdForUpdate(@Param("id") Long id);

    /**
     * Fetch the page of orders together with line items in a single query (Task 3.2, ORDER_SEARCH_MODE=batch).
     * Do not use distinct: Hibernate 6 automatically removes duplicate orders when join-fetching a collection, and
     * distinct would add an extra deduplication step in MySQL. The adapter reorders the orders by id.
     */
    @Query("select o from OrderJpaEntity o left join fetch o.items where o.id in :ids")
    List<OrderJpaEntity> findAllWithItemsByIdIn(@Param("ids") Collection<Long> ids);
}