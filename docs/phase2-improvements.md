# Tổng hợp các cải tiến & tối ưu hóa ở Phase 2

Tài liệu này gom các nâng cấp về kiến trúc, hiệu năng, đồng thời, bảo mật, chịu lỗi và giám sát được triển khai cho **Single Store Service** trong Phase 2. Số liệu đo thực nghiệm chi tiết xem tại [performance/kaggle_phase2/PHASE1_VS_PHASE2_COMPARISON.md](../performance/kaggle_phase2/PHASE1_VS_PHASE2_COMPARISON.md).

## 1. Tóm tắt thay đổi Phase 1 → Phase 2

| Hạng mục | Phase 1 | Phase 2 |
| :--- | :--- | :--- |
| Triển khai | 1 API instance trực tiếp | Hỗ trợ 3 API instance stateless sau Nginx LB/Gatekeeper ([compose.scale.yaml](../compose.scale.yaml)) |
| Cache | Không có | Redis Product Cache (`full`/`selective`), Auth User Cache, Search Count Cache |
| Truy vấn DB | Order search N+1, Product search `LIKE '%q%'` | `ORDER_SEARCH_MODE=batch`, `PRODUCT_SEARCH_MODE=fulltext`, Keyset pagination (`afterId`) |
| Tồn kho & Đơn hàng | Chỉ Pessimistic lock | 3 chiến lược trừ kho (`pessimistic`/`optimistic`/`atomic`), giữ chỗ có TTL, `Idempotency-Key` |
| Bảo mật & RBAC | 2 role (`CUSTOMER`, `ADMIN`), counter trong RAM | Thêm role `STAFF` (14 permission), Rate Limit & Login Limiter (Redis Lua), Redis Token Blacklist |
| Chịu lỗi | Không có Circuit Breaker | Resilience4j Circuit Breaker cho `productCache` và `database` |
| Giám sát | Log file + CSV Locust | Micrometer + Prometheus (9 alert rules, `redis-exporter`) + Grafana + ArchUnit |
| Kết quả đo Kaggle (4 vCPU) | Đỉnh `29.27 RPS` (60u, ~125 dòng) | Đỉnh **`198.27 RPS`** (200u, `166,615` dòng, `0%` lỗi; List Hit `98.92%`, giảm `72.1%` CPU MySQL) |

## 2. Mở rộng ngang, Nginx Load Balancer & Gatekeeper

- **Tách state khỏi JVM:** Toàn bộ trạng thái chia sẻ chuyển sang Redis (Product Cache, Auth User Cache, Rate Limit, LoginAttemptLimiter, Token Blacklist) và MySQL (Idempotency, Reservations, Inventory Locking).
- **Nginx LB + Gatekeeper** ([nginx/nginx.scale.conf](../nginx/nginx.scale.conf)):
  - Cân bằng tải Round-Robin sang `api-1`, `api-2`, `api-3` (`keepalive 64`, `max_fails=3 fail_timeout=10s`, chỉ `proxy_next_upstream` cho safe requests).
  - Bảo toàn `X-Forwarded-For`, `X-Request-Id` và trả `X-Upstream-Addr` để kiểm chứng phân tải.
  - Chặn `/actuator` và `/h2-console` từ bên ngoài (`403 Forbidden`), trong khi Prometheus scrape nội bộ qua mạng Docker; tắt `server_tokens` và thêm security headers.
- **Leader-only scheduling** ([SchedulingConfig.java](../src/main/java/vn/edu/sales/config/SchedulingConfig.java)): Chỉ bật `APP_SCHEDULING_ENABLED=true` trên `api-1` để `ReservationExpiryJob` và `IdempotencyCleanupJob` không chạy trùng giữa các node.
- Hướng dẫn triển khai & kịch bản demo: [docs/horizontal-scaling.md](horizontal-scaling.md), [performance/REPORT_TASK_1_3_NGINX_LB.md](../performance/REPORT_TASK_1_3_NGINX_LB.md).

## 3. Tối ưu Redis Caching

- **Product Catalog Cache-Aside** ([RedisProductCatalogCache.java](../src/main/java/vn/edu/sales/infrastructure/cache/RedisProductCatalogCache.java)):
  - Chi tiết: `store:product:{id}` (mặc định `PRODUCT_CACHE_DETAIL_TTL=PT10M`).
  - Danh sách/tìm kiếm: `store:list:{generation}:{page}:{size}:{q}` (mặc định `PRODUCT_CACHE_LIST_TTL=PT1M`).
  - Xóa cache ngay và đăng ký xóa lại sau `afterCommit` của transaction; Redis lỗi thì tự đọc DB.
- **Selective Cache Invalidation** ([CacheInvalidationMode.java](../src/main/java/vn/edu/sales/infrastructure/cache/CacheInvalidationMode.java)):
  - Chế độ `full` tăng `generation` ở mọi lần trừ kho (làm tụt hit rate danh sách xuống `4.91%` ở 60u).
  - Chế độ `selective` chỉ tăng `generation` khi metadata danh mục đổi hoặc tồn kho chạm/thoát ngưỡng hết hàng, giữ `product_list` hit rate đạt `97.0%–98.92%`.
- **Auth User Cache** ([RedisAuthUserCache.java](../src/main/java/vn/edu/sales/infrastructure/cache/RedisAuthUserCache.java), [CachedUserRepository.java](../src/main/java/vn/edu/sales/infrastructure/cache/CachedUserRepository.java)):
  - Khi bật `AUTH_USER_CACHE_ENABLED=true` (`TTL=30s`), cache định danh xác thực (`id`, `role`, `status`, `tokenVersion`) trên Redis để giảm `SELECT users` ở mỗi request JWT, evict ngay khi đổi mật khẩu/role/status/thu hồi token.

## 4. Tối ưu truy vấn cơ sở dữ liệu & phân trang

- **Khắc phục N+1 cho danh sách đơn hàng (`ORDER_SEARCH_MODE=batch`):** [CriteriaOrderSearchStore.java](../src/main/java/vn/edu/sales/infrastructure/persistence/order/CriteriaOrderSearchStore.java) tạo predicate động theo bộ lọc thực tế, lấy danh sách ID của trang rồi tải toàn bộ `orders` + `order_items` bằng 1 truy vấn `IN / LEFT JOIN FETCH`. Kịch bản kiểm chứng: [e5_explain_order_search.sql](../performance/sql/e5_explain_order_search.sql).
- **Tìm kiếm FULLTEXT & Keyset Pagination cho sản phẩm:**
  - `PRODUCT_SEARCH_MODE=fulltext` ([FullTextProductSearchStrategy.java](../src/main/java/vn/edu/sales/infrastructure/persistence/product/FullTextProductSearchStrategy.java)): dùng `MATCH(name, description) AGAINST (... IN BOOLEAN MODE)` kèm index [V6_product_search_indexes.sql](../performance/sql/V6_product_search_indexes.sql) thay cho `LIKE '%q%'`.
  - **Keyset pagination (`afterId`):** Hỗ trợ `?afterId=<id>` trên `GET /api/products` và `GET /api/products/search`, đi thẳng qua `idx_products_status_id (status, id)` để tránh deep `OFFSET`.
  - **Search Count Cache:** Cache tạm kết quả `COUNT(*)` qua `PRODUCT_SEARCH_COUNT_CACHE_TTL` ([SearchCountCache.java](../src/main/java/vn/edu/sales/infrastructure/persistence/product/SearchCountCache.java)).
  - Kịch bản kiểm chứng: [E8_explain_product_search.sql](../performance/sql/E8_explain_product_search.sql).

## 5. Đồng thời tồn kho, Giữ chỗ & Idempotency

- **3 chiến lược trừ kho (`INVENTORY_STRATEGY`):**
  - `pessimistic` *(mặc định)*: khóa dòng `FOR UPDATE` theo thứ tự `productId` tăng dần chống deadlock.
  - `optimistic` (Flyway `V4`): dùng `@Version`, đọc không khóa + retry tối đa `INVENTORY_OPTIMISTIC_MAX_ATTEMPTS=8` kèm exponential backoff + jitter ([OptimisticInventoryDeductionStrategy.java](../src/main/java/vn/edu/sales/infrastructure/inventory/OptimisticInventoryDeductionStrategy.java)).
  - `atomic`: câu lệnh JDBC `UPDATE products SET stock_quantity = stock_quantity - ?, version = version + 1 WHERE id = ? AND status = 'ACTIVE' AND stock_quantity >= ?` ([AtomicInventoryDeductionStrategy.java](../src/main/java/vn/edu/sales/infrastructure/inventory/AtomicInventoryDeductionStrategy.java)).
- **Giữ chỗ tồn kho có hết hạn (`RESERVATION_ENABLED`, Flyway `V5`):**
  - Bảng `inventory_reservations`, trạng thái `PENDING_PAYMENT` / `EXPIRED` trong [OrderState.java](../src/main/java/vn/edu/sales/domain/model/OrderState.java), endpoint thanh toán giả lập `POST /api/orders/{id}/mock-pay`.
  - Quá thời hạn `RESERVATION_TTL` (mặc định `15` phút), [ReservationExpiryJob.java](../src/main/java/vn/edu/sales/infrastructure/scheduling/ReservationExpiryJob.java) tự động hoàn kho và ghi sổ cái.
- **Chống trùng đơn (`IDEMPOTENCY_ENABLED`, Flyway `V6`):**
  - [IdempotencyFilter.java](../src/main/java/vn/edu/sales/api/system/idempotency/IdempotencyFilter.java) bảo vệ `POST /api/orders` và `POST /api/cart/checkout` khi có header `Idempotency-Key`, lưu cùng transaction với đơn hàng: trùng khóa + trùng payload (SHA-256) trả response cũ kèm `Idempotent-Replayed: true`; khác payload trả `422`; đang chạy song song trả `409`; request lỗi không lưu khóa. Khóa hết hạn được dọn bởi `IdempotencyCleanupJob`.

## 6. Bảo mật phân tán & RBAC

- **RBAC chi tiết (Flyway `V7`):** Tách vai trò `STAFF` khỏi `ADMIN` với 14 `Permission` trong [RolePermissions.java](../src/main/java/vn/edu/sales/domain/model/RolePermissions.java), kiểm soát bằng `@PreAuthorize("hasAuthority(...)")`.
- **Rate Limiter phân tán (`RATE_LIMIT_BACKEND=redis`):** Token Bucket nguyên tử bằng Lua ([token_bucket.lua](../src/main/resources/redis/token_bucket.lua)) trong [RateLimitFilter.java](../src/main/java/vn/edu/sales/infrastructure/ratelimit/RateLimitFilter.java), chạy trước JWT filter; tách hạn mức API chung (`100` / `50 req/s`) và login (`5` / `15m`), có fallback memory.
- **Login Attempt Limiter phân tán (`LOGIN_ATTEMPT_BACKEND=redis`):** Đếm số lần sai mật khẩu tập trung bằng Lua ([login_attempt_failure.lua](../src/main/resources/redis/login_attempt_failure.lua)), khóa tạm `429` + `Retry-After` đồng nhất trên toàn cụm.
- **Thu hồi JWT tức thì (Flyway `V3` + `TOKEN_BLACKLIST_BACKEND=redis`):** `POST /api/auth/logout` đưa `jti` vào Redis Blacklist; `POST /api/auth/revoke-all`, đổi mật khẩu và `POST /api/admin/users/{id}/revoke-tokens` tăng `token_version`; `ADMIN` có thêm `PATCH /api/admin/users/{id}/status` và `/role`.

## 7. Khả năng chịu lỗi (Resilience4j Circuit Breaker)

- **`productCache` CB:** Mở mạch `15s` khi lỗi ≥ `50%` hoặc lệnh chậm `> 200ms` ≥ `50%` (window `10`, min calls `5`), bỏ qua Redis và đọc thẳng DB ngay lập tức thay vì treo chờ timeout.
- **`database` CB (`DatabaseCircuitBreakerGuard`):** Chỉ tính lỗi hạ tầng DB (bỏ qua lỗi nghiệp vụ 4xx), khi mở trả fail-fast `503 SERVICE_UNAVAILABLE` + `Retry-After` bảo vệ Tomcat thread pool.
- Endpoint theo dõi: `GET /actuator/circuitbreakers` (`ADMIN`).

## 8. Giám sát, Kiến trúc & Bộ kiểm thử tải

- **Prometheus + Grafana:** `/actuator/prometheus` (hỗ trợ `PROMETHEUS_SCRAPE_TOKEN` xác thực trong RAM để vẫn scrape được khi DB sập), `redis-exporter`, 9 alert rules ([alert_rules.yml](../monitoring/prometheus/alert_rules.yml)) và dashboard 6 nhóm panel ([single-store-overview.json](../monitoring/grafana/dashboards/single-store-overview.json)).
- **Kiểm tra kiến trúc:** [ArchitectureTest.java](../src/test/java/vn/edu/sales/ArchitectureTest.java) (ArchUnit) khóa chặt ranh giới Clean/Hexagonal Architecture.
- **Bộ kiểm thử tải Phase 2:** [performance/kaggle_phase2/README.md](../performance/kaggle_phase2/README.md) hỗ trợ seed 166k–480k dòng, multi-process Locust, A/B Cache, đa instance qua Nginx, scrape Prometheus/Redis và kiểm toán 8 bảng cuối phiên.

## 9. Migration & biến môi trường điều khiển

- **Flyway (`src/main/resources/db/migration/`):** `V1` schema lõi → `V2` dữ liệu mẫu → `V3` `users.token_version` → `V4` `products.version` → `V5` `inventory_reservations` & `PENDING_PAYMENT`/`EXPIRED` → `V6` `idempotency_keys` → `V7` role `STAFF`.

| Biến môi trường | Giá trị | Mặc định (`application.yml` / `compose.scale.yaml`) |
| :--- | :--- | :--- |
| `PRODUCT_CACHE_ENABLED` / `PRODUCT_CACHE_INVALIDATION_MODE` | `true\|false` / `full\|selective` | `false`/`full` → `true`/`full` |
| `AUTH_USER_CACHE_ENABLED` / `AUTH_USER_CACHE_TTL` | `true\|false` / ISO-8601 | `false` / `PT30S` → `true` / `PT30S` |
| `ORDER_SEARCH_MODE` | `n_plus_one\|batch` | `n_plus_one` → `batch` |
| `PRODUCT_SEARCH_MODE` / `PRODUCT_SEARCH_COUNT_CACHE_TTL` | `like\|fulltext` / ISO-8601 | `like` / `PT0S` |
| `INVENTORY_STRATEGY` | `pessimistic\|optimistic\|atomic` | `pessimistic` |
| `RESERVATION_ENABLED` / `RESERVATION_TTL` | `true\|false` / ISO-8601 | `false` → `true` / `PT15M` |
| `IDEMPOTENCY_ENABLED` / `IDEMPOTENCY_TTL` | `true\|false` / ISO-8601 | `false` → `true` / `PT24H` |
| `RATE_LIMIT_BACKEND` / `RATE_LIMIT_TRUST_FORWARDED_FOR` | `memory\|redis` / `true\|false` | `memory`/`false` → `redis`/`true` |
| `LOGIN_ATTEMPT_BACKEND` / `TOKEN_BLACKLIST_BACKEND` | `memory\|redis` | `memory`/`memory` → `redis`/`redis` |
| `APP_SCHEDULING_ENABLED` | `true\|false` | `true` (chỉ `api-1` khi scale) |
| `PRODUCT_CACHE_CB_ENABLED` / `DB_CB_ENABLED` | `true\|false` | `true` / `true` |
| `PROMETHEUS_SCRAPE_TOKEN` | Chuỗi bí mật (tùy chọn) | *(rỗng)* |
