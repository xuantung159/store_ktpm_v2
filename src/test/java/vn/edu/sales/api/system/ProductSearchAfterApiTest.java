package vn.edu.sales.api.system;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestExecutionListeners;
import org.springframework.test.context.support.DependencyInjectionTestExecutionListener;
import org.springframework.test.web.servlet.MockMvc;
import vn.edu.sales.application.port.out.ProductRepository;
import vn.edu.sales.domain.model.Product;
import vn.edu.sales.domain.model.ProductStatus;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:p33-search-after-api;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "app.seed.enabled=false"
})
@AutoConfigureMockMvc
@TestExecutionListeners(DependencyInjectionTestExecutionListener.class)
class ProductSearchAfterApiTest {
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired ProductRepository products;

    private final List<Product> active = new ArrayList<>();

    @BeforeEach
    void prepare() {
        for (String table : List.of("inventory_movements", "cart_items", "order_items", "orders", "products", "users")) {
            jdbc.update("DELETE FROM " + table);
        }
        active.clear();
        for (int i = 1; i <= 5; i++) {
            active.add(products.save(new Product(null, "AFT-0" + i, "Laptop số " + i, "", new BigDecimal("1000"), 3,
                    ProductStatus.ACTIVE, null)));
        }
        products.save(new Product(null, "AFT-OLD", "Laptop cũ", "", new BigDecimal("1000"), 0,
                ProductStatus.INACTIVE, null));
    }

    private long id(int number) {
        return active.get(number - 1).id();
    }

    @Test
    void followingTheLastIdWalksThroughEveryPageWithoutOffset() throws Exception {
        mvc.perform(get("/api/products/search").param("q", "laptop").param("size", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].id").value(id(5)))
                .andExpect(jsonPath("$.items[1].id").value(id(4)))
                .andExpect(jsonPath("$.totalElements").value(5));

        mvc.perform(get("/api/products/search").param("q", "laptop").param("size", "2").param("afterId", String.valueOf(id(4))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[0].id").value(id(3)))
                .andExpect(jsonPath("$.items[1].id").value(id(2)))
                .andExpect(jsonPath("$.page").value(0))
                .andExpect(jsonPath("$.size").value(2))
                .andExpect(jsonPath("$.totalElements").value(5))
                .andExpect(jsonPath("$.totalPages").value(3));

        mvc.perform(get("/api/products/search").param("q", "laptop").param("size", "2").param("afterId", String.valueOf(id(2))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].id").value(id(1)));

        mvc.perform(get("/api/products/search").param("q", "laptop").param("size", "2").param("afterId", String.valueOf(id(1))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isEmpty())
                .andExpect(jsonPath("$.totalElements").value(5));
    }

    @Test
    void listEndpointAlsoAcceptsAfterIdAndNeverExposesInactiveProducts() throws Exception {
        mvc.perform(get("/api/products").param("size", "10").param("afterId", String.valueOf(id(3))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[0].id").value(id(2)))
                .andExpect(jsonPath("$.totalElements").value(5));
    }

    @Test
    void withoutAfterIdTheOffsetBehaviourIsUnchanged() throws Exception {
        mvc.perform(get("/api/products/search").param("q", "laptop").param("page", "1").param("size", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(1))
                .andExpect(jsonPath("$.items[0].id").value(id(3)))
                .andExpect(jsonPath("$.items[1].id").value(id(2)))
                .andExpect(jsonPath("$.totalPages").value(3));
    }

    @Test
    void invalidKeysetParametersReturn400WithTheStandardErrorCode() throws Exception {
        for (String afterId : new String[]{"0", "-5"}) {
            mvc.perform(get("/api/products/search").param("afterId", afterId))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        }
        mvc.perform(get("/api/products/search").param("afterId", "abc"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        for (String size : new String[]{"0", "101"}) {
            mvc.perform(get("/api/products/search").param("afterId", String.valueOf(id(5))).param("size", size))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        }
        mvc.perform(get("/api/products/search").param("afterId", String.valueOf(id(5))).param("q", "x".repeat(101)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
    }
}