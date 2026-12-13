package vn.edu.sales.api;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestExecutionListeners;
import org.springframework.test.context.support.DependencyInjectionTestExecutionListener;
import org.springframework.test.web.servlet.MockMvc;
import vn.edu.sales.application.port.out.ProductRepository;
import vn.edu.sales.application.port.out.TokenProvider;
import vn.edu.sales.application.port.out.UserRepository;
import vn.edu.sales.domain.model.Product;
import vn.edu.sales.domain.model.ProductStatus;
import vn.edu.sales.domain.model.Role;
import vn.edu.sales.domain.model.User;
import vn.edu.sales.domain.model.UserStatus;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/** Bắn song song nhiều request thêm cùng một sản phẩm vào giỏ: không được có lỗi 5xx nào. */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:d7-cart-concurrent;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE;LOCK_TIMEOUT=15000",
        "spring.jpa.hibernate.ddl-auto=create-drop", "app.seed.enabled=false"
})
@AutoConfigureMockMvc
@TestExecutionListeners(DependencyInjectionTestExecutionListener.class)
class CartConcurrentPutTest {
    private static final int THREADS = 16;
    private static final int ROUNDS = 8;

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserRepository users;
    @Autowired ProductRepository products;
    @Autowired TokenProvider tokens;
    private Product product;
    private String alice;

    @BeforeEach
    void prepare() {
        for (String table : List.of("inventory_movements", "cart_items", "order_items", "orders", "products", "users")) {
            jdbc.update("DELETE FROM " + table);
        }
        users.save(new User(null, "alice@example.test", "test-only-hash", "Alice", Role.CUSTOMER,
                UserStatus.ACTIVE, null));
        alice = "Bearer " + tokens.generate("alice@example.test", Role.CUSTOMER);
        product = products.save(new Product(null, "D7-KB", "Keyboard", "", new BigDecimal("120000"),
                100, ProductStatus.ACTIVE, null));
    }

    @Test
    void parallelAddsOfTheSameProductNeverReturnServerErrors() throws Exception {
        List<Integer> statuses = Collections.synchronizedList(new ArrayList<>());

        for (int round = 0; round < ROUNDS; round++) {
            // Giỏ trống ở đầu mỗi vòng để mọi luồng cùng tranh nhau INSERT dòng đầu tiên.
            jdbc.update("DELETE FROM cart_items");
            statuses.addAll(putInParallel());

            assertThat(count("SELECT COUNT(*) FROM cart_items")).isEqualTo(1);
            int quantity = count("SELECT quantity FROM cart_items");
            assertThat(quantity).isBetween(1, 5);
        }

        long serverErrors = statuses.stream().filter(status -> status >= 500).count();
        assertThat(serverErrors).as("số response 5xx").isZero();
        assertThat(statuses).hasSize(THREADS * ROUNDS).allMatch(status -> status == 200);
    }

    private List<Integer> putInParallel() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(THREADS);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Integer>> futures = new ArrayList<>();
            for (int i = 0; i < THREADS; i++) {
                int quantity = (i % 5) + 1;
                Callable<Integer> request = () -> {
                    start.await();
                    return mvc.perform(put("/api/cart/items/{id}", product.id())
                                    .header("Authorization", alice)
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"quantity\":" + quantity + "}"))
                            .andReturn().getResponse().getStatus();
                };
                futures.add(executor.submit(request));
            }
            start.countDown();
            List<Integer> statuses = new ArrayList<>();
            for (Future<Integer> future : futures) statuses.add(future.get(60, TimeUnit.SECONDS));
            return statuses;
        } finally {
            start.countDown();
            executor.shutdownNow();
        }
    }

    private int count(String sql) {
        return jdbc.queryForObject(sql, Integer.class);
    }
}