package vn.edu.sales.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import vn.edu.sales.application.port.out.*;
import vn.edu.sales.application.services.InventoryService;
import vn.edu.sales.application.services.ProductService;
import vn.edu.sales.application.services.AuthService;
import vn.edu.sales.application.services.CurrentUserService;
import vn.edu.sales.application.services.CartService;
import vn.edu.sales.application.services.LoginAttemptLimiter;
import vn.edu.sales.application.services.OrderSearchMode;
import vn.edu.sales.application.services.OrderService;
import vn.edu.sales.application.services.PasswordChangeService;
import vn.edu.sales.application.services.ReservationService;
import vn.edu.sales.application.services.UserAdminService;

import java.time.Clock;
import java.time.Duration;

@Configuration
public class ApplicationBeanConfig {
    @Bean
    CurrentUserService currentUserService(UserRepository users) {
        return new CurrentUserService(users);
    }

    @Bean
    CartService cartService(CartStore carts, UserRepository users, ProductRepository products,
                            OrderService orders, TransactionRunner transactions) {
        return new CartService(carts, users, products, orders, transactions);
    }

    @Bean
    ProductService productService(ProductRepository products, InventoryStore inventory,
                                  TransactionRunner transactions, UserRepository users,
                                  ProductCatalogCache productCache, ProductSearchStrategy searchStrategy) {
        return new ProductService(products, inventory, transactions, users, productCache, searchStrategy);
    }

    @Bean
    OrderService orderService(OrderRepository orderRepository, ProductRepository productRepository,
                              UserRepository userRepository, TransactionRunner transactionRunner,
                              InventoryStore inventoryStore, OrderSearchStore orderSearchStore,
                              InventoryDeductionStrategy inventoryStrategy, ReservationStore reservationStore,
                              @Value("${app.reservation.enabled:false}") boolean reservationEnabled,
                              @Value("${app.reservation.ttl:PT15M}") Duration reservationTtl,
                              StoreMetricsRecorder metrics,
                              @Value("${app.order.search-mode:n_plus_one}") String orderSearchMode) {
        return new OrderService(orderRepository, productRepository, userRepository, transactionRunner,
                inventoryStore, orderSearchStore, inventoryStrategy,
                reservationEnabled ? reservationStore : null, reservationTtl, Clock.systemUTC(), metrics,
                OrderSearchMode.parse(orderSearchMode));
    }

    @Bean
    ReservationService reservationService(@Value("${app.reservation.enabled:false}") boolean reservationEnabled,
                                          @Value("${app.reservation.batch-size:100}") int batchSize,
                                          ReservationStore reservationStore, OrderRepository orderRepository,
                                          UserRepository userRepository, OrderService orderService,
                                          TransactionRunner transactionRunner) {
        return new ReservationService(reservationEnabled, batchSize, reservationStore, orderRepository,
                userRepository, orderService, transactionRunner, Clock.systemUTC());
    }

    @Bean
    LoginAttemptLimiter loginAttemptLimiter(
            @Value("${app.security.login.max-failures:5}") int maxFailures,
            @Value("${app.security.login.lock-duration:PT15M}") Duration lockDuration) {
        return new LoginAttemptLimiter(maxFailures, lockDuration, Clock.systemUTC());
    }

    @Bean
    AuthService authService(UserRepository users, PasswordHasher passwords, TokenProvider tokens,
                            LoginAttemptLimiter loginAttempts, StoreMetricsRecorder metrics,
                            TokenBlacklistStore tokenBlacklist, TransactionRunner transactions) {
        return new AuthService(users, passwords, tokens, loginAttempts, metrics, tokenBlacklist, transactions);
    }

    @Bean
    InventoryService inventoryService(InventoryStore inventory, ProductRepository products,
                                      UserRepository users, TransactionRunner transactions) {
        return new InventoryService(inventory, products, users, transactions);
    }

    @Bean
    PasswordChangeService passwordChangeService(UserRepository users, PasswordHasher passwords,
                                                TransactionRunner transactions, TokenProvider tokens,
                                                TokenBlacklistStore tokenBlacklist) {
        return new PasswordChangeService(users, passwords, transactions, tokens, tokenBlacklist);
    }

    @Bean
    UserAdminService userAdminService(UserRepository users, TransactionRunner transactions) {
        return new UserAdminService(users, transactions);
    }
}