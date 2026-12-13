package vn.edu.sales.infrastructure.persistence;

import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.AopProxyUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.InvalidDataAccessApiUsageException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestExecutionListeners;
import org.springframework.test.context.support.DependencyInjectionTestExecutionListener;
import vn.edu.sales.application.port.out.InventoryStore;
import vn.edu.sales.application.port.out.OrderRepository;
import vn.edu.sales.application.port.out.OrderSearchStore;
import vn.edu.sales.application.port.out.ProductRepository;
import vn.edu.sales.application.port.out.TransactionRunner;
import vn.edu.sales.application.port.out.UserRepository;
import vn.edu.sales.application.services.OrderService;
import vn.edu.sales.domain.model.OrderStatus;
import vn.edu.sales.domain.model.Product;
import vn.edu.sales.domain.model.ProductStatus;
import vn.edu.sales.domain.model.Role;
import vn.edu.sales.domain.model.User;
import vn.edu.sales.domain.model.UserStatus;
import vn.edu.sales.infrastructure.persistence.order.CriteriaOrderSearchStore;
import vn.edu.sales.infrastructure.persistence.order.JdbcOrderSearchStore;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Task 3.2 (E5), batch mode on H2. The Phase 1 version (JdbcOrderSearchStore + N+1) is built manually
 * from the same beans to compare each page's results and count the SQL statements prepared by Hibernate.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:p32-order-search;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.jpa.properties.hibernate.generate_statistics=true",
        "app.seed.enabled=false",
        "app.order.search-mode=batch"
})
@TestExecutionListeners(DependencyInjectionTestExecutionListener.class)
class OrderSearchBatchModeTest {
    private static final String ALICE = "alice-p32@example.test";
    private static final String BOB = "bob-p32@example.test";

    @Autowired JdbcTemplate jdbc;
    @Autowired UserRepository users;
    @Autowired ProductRepository products;
    @Autowired OrderRepository orderRepository;
    @Autowired OrderSearchStore store;
    @Autowired OrderService batchService;
    @Autowired TransactionRunner transactions;
    @Autowired InventoryStore inventory;
    @Autowired EntityManagerFactory entityManagerFactory;

    private OrderService legacyService;
    private OrderSearchStore legacyStore;
    private Long aliceId;
    private Long bobId;
    private Product keyboard;
    private Product mouse;

    @BeforeEach
    void prepare() {
        for (String table : List.of("inventory_movements", "cart_items", "order_items", "orders", "products", "users")) {
            jdbc.update("DELETE FROM " + table);
        }
        legacyStore = new JdbcOrderSearchStore(jdbc);
        legacyService = new OrderService(orderRepository, products, users, transactions, inventory, legacyStore);
        aliceId = user(ALICE);
        bobId = user(BOB);
        keyboard = product("P32-KB");
        mouse = product("P32-MS");
        for (int i = 1; i <= 12; i++) {
            order(aliceId, String.format("ORD-ALPHA-%02d", i), i % 3 == 0 ? "CONFIRMED" : "PENDING",
                    LocalDateTime.of(2026, 10, 1, 10, i), i % 2 == 0);
        }
        for (int i = 1; i <= 3; i++) {
            order(bobId, "ORD-BETA-" + i, "PENDING", LocalDateTime.of(2026, 10, 2, 9, 0), false);
        }
    }

    @Test
    void batchStoreIsSelectedWhenTheFlagIsBatch() {
        assertThat(AopProxyUtils.ultimateTargetClass(store)).isEqualTo(CriteriaOrderSearchStore.class);
    }

    @Test
    void storesReturnTheSameIdsAndTotalsForEveryFilterAndPage() {
        for (Long owner : new Long[]{aliceId, bobId, null}) {
            for (OrderStatus status : new OrderStatus[]{null, OrderStatus.PENDING, OrderStatus.CONFIRMED}) {
                for (String code : new String[]{"", "ALPHA", "BETA-1", "ORD-ALPHA-07", "NOPE", "' OR 1=1 --"}) {
                    for (int[] paging : new int[][]{{0, 5}, {1, 5}, {2, 5}, {0, 100}, {9, 5}}) {
                        String label = owner + "/" + status + "/" + code + "/" + paging[0] + "x" + paging[1];
                        assertThat(store.search(owner, status, code, paging[0], paging[1]))
                                .as(label).isEqualTo(legacyStore.search(owner, status, code, paging[0], paging[1]));
                    }
                }
            }
        }
    }

    @Test
    void servicesReturnTheSamePagesWithTheSameOrderAndLines() {
        for (String email : new String[]{ALICE, BOB}) {
            for (OrderStatus status : new OrderStatus[]{null, OrderStatus.PENDING}) {
                for (String code : new String[]{"", "alpha", "beta"}) {
                    for (int[] paging : new int[][]{{0, 5}, {1, 5}, {0, 100}, {7, 5}}) {
                        assertThat(batchService.searchMine(email, status, code, paging[0], paging[1]))
                                .isEqualTo(legacyService.searchMine(email, status, code, paging[0], paging[1]));
                    }
                }
            }
        }
        for (int[] paging : new int[][]{{0, 10}, {1, 10}, {5, 10}}) {
            assertThat(batchService.searchAll(null, "", paging[0], paging[1]))
                    .isEqualTo(legacyService.searchAll(null, "", paging[0], paging[1]));
        }
    }

    @Test
    void pageKeepsCreatedAtDescThenIdDescAndLoadsEveryLine() {
        var page = batchService.searchAll(null, "", 0, 20);

        assertThat(page.totalElements()).isEqualTo(15);
        assertThat(page.items()).extracting(o -> o.orderCode()).containsExactly(
                "ORD-BETA-3", "ORD-BETA-2", "ORD-BETA-1",
                "ORD-ALPHA-12", "ORD-ALPHA-11", "ORD-ALPHA-10", "ORD-ALPHA-09", "ORD-ALPHA-08",
                "ORD-ALPHA-07", "ORD-ALPHA-06", "ORD-ALPHA-05", "ORD-ALPHA-04", "ORD-ALPHA-03",
                "ORD-ALPHA-02", "ORD-ALPHA-01");
        assertThat(page.items()).allSatisfy(order -> assertThat(order.items()).isNotEmpty());
        assertThat(page.items().stream().filter(o -> o.orderCode().equals("ORD-ALPHA-12")).findFirst().orElseThrow()
                .items()).hasSize(2);
    }

    @Test
    void batchModeNeedsAFixedNumberOfStatementsWhilePhase1GrowsWithThePageSize() {
        Statistics statistics = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();

        statistics.clear();
        var batchPage = batchService.searchAll(null, "", 0, 10);
        long batchStatements = statistics.getPrepareStatementCount();

        statistics.clear();
        var legacyPage = legacyService.searchAll(null, "", 0, 10);
        long legacyHibernateStatements = statistics.getPrepareStatementCount();

        assertThat(batchPage).isEqualTo(legacyPage);
        assertThat(batchPage.items()).hasSize(10);
        // Count + IDs + one IN ... JOIN FETCH query, regardless of the number of orders on the page.
        assertThat(batchStatements).isEqualTo(3);
        // Phase 1: one findById per order (excluding the 2 JDBC queries not counted by Hibernate).
        assertThat(legacyHibernateStatements).isEqualTo(10);

        statistics.clear();
        batchService.searchAll(null, "", 0, 100);
        assertThat(statistics.getPrepareStatementCount()).as("15-order page still uses 3 statements").isEqualTo(3);
    }

    @Test
    void pageBeyondTheDataOnlyRunsTheCountQuery() {
        Statistics statistics = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        statistics.clear();

        var page = batchService.searchAll(null, "", 50, 10);

        assertThat(page.items()).isEmpty();
        assertThat(page.totalElements()).isEqualTo(15);
        assertThat(statistics.getPrepareStatementCount()).isEqualTo(1);
    }

    @Test
    void invalidPaginationIsRejectedBeforeQueryingAndFilterValuesAreBoundAsData() {
        for (int[] pagination : new int[][]{{-1, 20}, {0, 0}, {0, 101}}) {
            assertThatThrownBy(() -> store.search(null, null, "", pagination[0], pagination[1]))
                    .isInstanceOf(InvalidDataAccessApiUsageException.class)
                    .hasCauseInstanceOf(IllegalArgumentException.class);
        }
        var injected = store.search(aliceId, null, "' OR 1=1 --", 0, 20);
        assertThat(injected.orderIds()).isEmpty();
        assertThat(injected.totalElements()).isZero();
    }

    private Long user(String email) {
        return users.save(new User(null, email, "test-only-hash", "P32 test", Role.CUSTOMER,
                UserStatus.ACTIVE, null)).id();
    }

    private Product product(String sku) {
        return products.save(new Product(null, sku, sku, "", new BigDecimal("1000"), 100,
                ProductStatus.ACTIVE, null));
    }

    private void order(Long owner, String code, String status, LocalDateTime created, boolean twoLines) {
        Timestamp time = Timestamp.valueOf(created);
        jdbc.update("INSERT INTO orders(order_code,user_id,recipient_name,recipient_phone,shipping_address," +
                        "status,total_amount,created_at,updated_at) VALUES(?,?, 'Test','0900000000','Test',?,100000,?,?)",
                code, owner, status, time, time);
        Long orderId = jdbc.queryForObject("SELECT id FROM orders WHERE order_code=?", Long.class, code);
        line(orderId, keyboard);
        if (twoLines) line(orderId, mouse);
    }

    private void line(Long orderId, Product product) {
        jdbc.update("INSERT INTO order_items(order_id,product_id,product_name,unit_price,quantity) VALUES(?,?,?,?,?)",
                orderId, product.id(), product.name(), product.price(), 1);
    }
}