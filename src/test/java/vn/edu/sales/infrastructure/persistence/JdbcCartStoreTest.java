package vn.edu.sales.infrastructure.persistence;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import vn.edu.sales.infrastructure.persistence.order.JdbcCartStore;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** SQL upsert thật trên H2 (chế độ MySQL), không cần Spring context. */
class JdbcCartStoreTest {
    private JdbcTemplate jdbc;
    private JdbcCartStore store;

    @BeforeEach
    void setUp() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource("jdbc:h2:mem:cart-store-" + UUID.randomUUID()
                + ";MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE;LOCK_TIMEOUT=15000", "sa", "");
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE cart_items (user_id BIGINT NOT NULL, product_id BIGINT NOT NULL, "
                + "quantity INT NOT NULL CHECK (quantity > 0), created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP, "
                + "updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP, PRIMARY KEY (user_id, product_id))");
        store = new JdbcCartStore(jdbc);
    }

    private int quantityOf(long userId, long productId) {
        return jdbc.queryForObject("SELECT quantity FROM cart_items WHERE user_id=? AND product_id=?",
                Integer.class, userId, productId);
    }

    @Test
    void firstPutInsertsAndLaterPutsReplaceTheQuantityInPlace() {
        store.put(1L, 10L, 2);
        store.put(1L, 10L, 5);
        store.put(1L, 10L, 3);

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM cart_items", Integer.class)).isEqualTo(1);
        assertThat(quantityOf(1L, 10L)).isEqualTo(3);
    }

    @Test
    void differentProductsAndUsersGetSeparateRows() {
        store.put(1L, 10L, 1);
        store.put(1L, 11L, 2);
        store.put(2L, 10L, 3);

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM cart_items", Integer.class)).isEqualTo(3);
        assertThat(quantityOf(2L, 10L)).isEqualTo(3);
    }

    @Test
    void parallelPutsForTheSameKeyAllSucceedAndLeaveExactlyOneRow() throws Exception {
        int threads = 16;
        for (int round = 0; round < 10; round++) {
            jdbc.update("DELETE FROM cart_items");
            ExecutorService executor = Executors.newFixedThreadPool(threads);
            CountDownLatch start = new CountDownLatch(1);
            try {
                List<Future<Void>> futures = new ArrayList<>();
                for (int i = 0; i < threads; i++) {
                    int quantity = (i % 5) + 1;
                    Callable<Void> put = () -> {
                        start.await();
                        store.put(1L, 10L, quantity);
                        return null;
                    };
                    futures.add(executor.submit(put));
                }
                start.countDown();
                for (Future<Void> future : futures) future.get(60, TimeUnit.SECONDS);   // ném lỗi nếu có luồng thất bại
            } finally {
                start.countDown();
                executor.shutdownNow();
            }
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM cart_items", Integer.class)).isEqualTo(1);
            assertThat(quantityOf(1L, 10L)).isBetween(1, 5);
        }
    }
}