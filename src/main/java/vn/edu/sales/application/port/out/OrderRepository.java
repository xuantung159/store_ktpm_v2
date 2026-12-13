package vn.edu.sales.application.port.out;

import vn.edu.sales.domain.model.Order;
import vn.edu.sales.domain.model.OrderStatus;

import java.util.List;
import java.util.Optional;

public interface OrderRepository {
    Order save(Order order);
    Optional<Order> findById(Long id);
    Optional<Order> findByIdForUpdate(Long id);
    List<Order> findAllByUserId(Long userId);
    List<Order> findAll(OrderStatus status);

    /**
     * Loads multiple orders together with their line items using ONE query (IN + JOIN FETCH),
     * instead of calling findById for each order. The result follows the order of {@code ids};
     * missing IDs are ignored.
     */
    List<Order> findAllByIdsWithItems(List<Long> ids);
}