# Single Store Service

Backend RESTful cho một cửa hàng: công bố sản phẩm, giỏ hàng, đặt đơn và quản lý tồn kho.

- Đặc tả bài toán: [Đặc tả chi tiết](https://docs.google.com/document/d/1xJSMMyIZH-bQcznc303Pgg2bISfpnnQMS04c3AmLzeQ/edit?tab=t.0#heading=h.bu5gafmtg044)
- Các cải tiến & tối ưu ở Phase 2: [docs/phase2-improvements.md](docs/phase2-improvements.md)
- Mở rộng ngang (3 API instances + Nginx Gatekeeper): [docs/horizontal-scaling.md](docs/horizontal-scaling.md)
- Báo cáo so sánh hiệu năng Phase 1 vs Phase 2: [performance/kaggle_phase2/PHASE1_VS_PHASE2_COMPARISON.md](performance/kaggle_phase2/PHASE1_VS_PHASE2_COMPARISON.md)

## 1. Bài toán và phạm vi

- Cung cấp backend cho website bán hàng một cửa hàng gồm các phân hệ: xác thực & phân quyền RBAC, quản lý sản phẩm & sổ cái tồn kho, giỏ hàng, đặt hàng & vòng đời đơn hàng, giám sát vận hành.
- Phạm vi chỉ một cửa hàng và một nguồn tồn kho duy nhất cho mỗi sản phẩm. Đơn hàng lưu snapshot tên/đơn giá sản phẩm và thông tin người nhận tại thời điểm đặt.

| Tác nhân | Chức năng |
| :--- | :--- |
| Public | Xem/tìm sản phẩm `ACTIVE` (offset hoặc keyset `afterId`), đăng ký, đăng nhập, kiểm tra `/api/health` |
| CUSTOMER | Xem tài khoản, đổi mật khẩu, đăng xuất / thu hồi phiên, giỏ hàng, đặt/xem/tìm/hủy đơn của mình, thanh toán giả lập khi bật giữ chỗ |
| STAFF | Xem tài khoản, đổi mật khẩu, quản lý sản phẩm & tồn kho, xem/tìm và cập nhật trạng thái đơn toàn hệ thống |
| ADMIN | Toàn bộ quyền của `STAFF`, cộng thêm quản trị người dùng (khóa/mở khóa, đổi role, thu hồi token) và xem `/actuator/**` |

## 2. Nghiệp vụ chính

- **Tài khoản & RBAC:** Đăng ký, đăng nhập nhận JWT, đổi mật khẩu (12–72 ký tự, đủ chữ hoa, chữ thường, số, ký tự đặc biệt), đăng xuất phiên hiện tại (`/api/auth/logout`) hoặc thu hồi toàn bộ phiên (`/api/auth/revoke-all`). Phân quyền 3 vai trò (`CUSTOMER`, `STAFF`, `ADMIN`) ánh xạ sang 14 `Permission` trong [RolePermissions.java](src/main/java/vn/edu/sales/domain/model/RolePermissions.java).
- **Sản phẩm & kho:** Tra cứu/tìm kiếm sản phẩm (`LIKE` hoặc `FULLTEXT`, phân trang `page` hoặc keyset `afterId`); xóa mềm chuyển `INACTIVE`; mọi biến động tồn kho (`OPENING_BALANCE`, `SALE`, `SALE_REVERSAL`, `ADJUSTMENT_IN/OUT`) đều ghi sổ cái `inventory_movements` trong cùng transaction.
- **Giỏ hàng & đặt đơn:** Giỏ hàng gắn theo từng `CUSTOMER` (thêm giỏ chưa giữ kho). Đặt đơn trực tiếp hoặc checkout từ giỏ hàng, hỗ trợ chống trùng đơn qua header `Idempotency-Key`.
- **Vòng đời đơn hàng:** Chế độ mặc định đi theo `PENDING → CONFIRMED → SHIPPING → COMPLETED` (hủy → `CANCELLED`). Khi bật giữ chỗ tồn kho (`RESERVATION_ENABLED=true`), đơn bắt đầu ở `PENDING_PAYMENT`, xác nhận qua `POST /api/orders/{id}/mock-pay` hoặc tự hoàn kho về `EXPIRED` khi quá TTL.

## 3. Công nghệ sử dụng

| Thành phần | Lựa chọn |
| :--- | :--- |
| Ngôn ngữ | Java 21 |
| Framework | Spring Boot 3.5, Spring Security (JWT + RBAC `@PreAuthorize`) |
| Truy cập dữ liệu | Spring Data JPA / Hibernate kết hợp Spring JDBC (`JdbcTemplate`) |
| Cơ sở dữ liệu | MySQL 8.4 + Flyway (`V1`–`V7`) khi chạy Docker; H2 in-memory khi chạy local |
| Cache & State phân tán | Redis 7.4 (Lettuce + Lua) cho Product Cache, Auth User Cache, Rate Limit, Login Limiter, Token Blacklist |
| Load Balancer & Gatekeeper | Nginx 1.27 (`compose.scale.yaml`, [nginx/nginx.scale.conf](nginx/nginx.scale.conf)) |
| Chịu lỗi & Giám sát | Resilience4j 2.3 Circuit Breaker, Spring Boot Actuator, Micrometer + Prometheus + Grafana |
| Kiểm thử & Build | JUnit 5, ArchUnit, Locust 2.32, Maven Wrapper (`mvnw`), Docker Compose |

## 4. Kiến trúc

`Nginx LB/Gatekeeper → RateLimitFilter → JwtAuthenticationFilter → IdempotencyFilter → Controller → Service → Port → JPA/JDBC/Redis Adapter`

- Phân lớp Clean/Hexagonal được kiểm tra tự động bằng ArchUnit ([ArchitectureTest.java](src/test/java/vn/edu/sales/ArchitectureTest.java)).
- Đơn hàng, trừ/hoàn kho, sổ cái kiểm toán và xóa giỏ (khi checkout) luôn chạy trong cùng một transaction; tồn kho không bao giờ âm.
- Profile `mysql` bắt buộc cung cấp `JWT_SECRET` (Base64 ≥ 32 byte); CORS mặc định same-origin, mở thêm qua `CORS_ALLOWED_ORIGINS` (không chấp nhận `*`).
- Chi tiết toàn bộ các tối ưu Phase 2 (Redis cache + selective invalidation, `ORDER_SEARCH_MODE=batch`, `PRODUCT_SEARCH_MODE=fulltext`, 3 chiến lược tồn kho `pessimistic`/`optimistic`/`atomic`, reservation, idempotency, rate limit/blacklist trên Redis, Circuit Breaker `productCache`/`database` và bảng biến môi trường) được tách riêng tại **[docs/phase2-improvements.md](docs/phase2-improvements.md)**.
- Giám sát: Prometheus scrape `/actuator/prometheus` (hỗ trợ `PROMETHEUS_SCRAPE_TOKEN` chạy trong RAM nên vẫn scrape được khi DB sập) kèm 9 alert rules tại [monitoring/prometheus/alert_rules.yml](monitoring/prometheus/alert_rules.yml) và dashboard Grafana nạp sẵn tại [monitoring/grafana/dashboards/single-store-overview.json](monitoring/grafana/dashboards/single-store-overview.json).

## 5. Sơ đồ ER

![Sơ đồ ER](images/ER.png)

## 6. Danh mục API

Chi tiết schema request/response, validation và mã lỗi xem tại [docs/openapi.json](docs/openapi.json) hoặc mở [docs/api-preview.html](docs/api-preview.html).

### 6.1. Xác thực, tài khoản & quản trị người dùng

| Method | Đường dẫn | Quyền | Mục đích |
| :--- | :--- | :--- | :--- |
| `POST` | `/api/auth/register` | Public | Đăng ký tài khoản `CUSTOMER` mới |
| `POST` | `/api/auth/login` | Public | Đăng nhập, trả về JWT `accessToken` |
| `POST` | `/api/auth/logout` | Authenticated | Đăng xuất phiên hiện tại (đưa JWT vào blacklist) |
| `POST` | `/api/auth/revoke-all` | Authenticated | Tăng `token_version`, thu hồi toàn bộ phiên của mình |
| `GET` | `/api/users/me` | Authenticated | Xem thông tin tài khoản đang đăng nhập |
| `POST` | `/api/users/me/password` | Authenticated | Đổi mật khẩu (tự vô hiệu hóa các token cũ) |
| `PATCH` | `/api/admin/users/{id}/status` | `ADMIN` | Khóa / mở khóa tài khoản |
| `PATCH` | `/api/admin/users/{id}/role` | `ADMIN` | Đổi vai trò người dùng (`CUSTOMER`/`STAFF`/`ADMIN`) |
| `POST` | `/api/admin/users/{id}/revoke-tokens` | `ADMIN` | Cưỡng bức thu hồi toàn bộ JWT của user |

### 6.2. Sản phẩm & kho

| Method | Đường dẫn | Quyền | Mục đích |
| :--- | :--- | :--- | :--- |
| `GET` | `/api/products` | Public | Danh sách sản phẩm `ACTIVE` (`page`/`size` hoặc keyset `afterId`) |
| `GET` | `/api/products/search` | Public | Tìm sản phẩm theo từ khóa `q` (hỗ trợ `afterId`) |
| `GET` | `/api/products/{id}` | Public | Xem chi tiết sản phẩm theo ID |
| `POST` | `/api/products` | `STAFF`, `ADMIN` | Tạo sản phẩm mới |
| `PUT` | `/api/products/{id}` | `STAFF`, `ADMIN` | Cập nhật toàn bộ thông tin sản phẩm |
| `PATCH` | `/api/products/{id}/stock` | `STAFF`, `ADMIN` | Cập nhật nhanh số lượng tồn kho |
| `DELETE` | `/api/products/{id}` | `STAFF`, `ADMIN` | Xóa mềm sản phẩm (`INACTIVE`) |
| `GET` | `/api/admin/products/{productId}/inventory` | `STAFF`, `ADMIN` | Xem lịch sử biến động tồn kho |
| `POST` | `/api/admin/products/{productId}/inventory/adjustments` | `STAFF`, `ADMIN` | Tạo phiếu điều chỉnh tăng/giảm tồn kho |

### 6.3. Giỏ hàng, đơn hàng & hệ thống

| Method | Đường dẫn | Quyền | Mục đích |
| :--- | :--- | :--- | :--- |
| `GET` | `/api/cart` | `CUSTOMER` | Xem giỏ hàng hiện tại |
| `PUT` | `/api/cart/items/{productId}` | `CUSTOMER` | Thêm hoặc cập nhật số lượng trong giỏ |
| `DELETE` | `/api/cart/items/{productId}` | `CUSTOMER` | Xóa một sản phẩm khỏi giỏ |
| `DELETE` | `/api/cart` | `CUSTOMER` | Xóa sạch giỏ hàng |
| `POST` | `/api/cart/checkout` | `CUSTOMER` | Checkout giỏ hàng thành đơn (hỗ trợ `Idempotency-Key`) |
| `POST` | `/api/orders` | `CUSTOMER` | Đặt đơn hàng trực tiếp (hỗ trợ `Idempotency-Key`) |
| `GET` | `/api/orders/me` | `CUSTOMER` | Danh sách đơn hàng của chính mình |
| `GET` | `/api/orders/me/search` | `CUSTOMER` | Tìm/lọc đơn của mình theo mã đơn hoặc trạng thái |
| `GET` | `/api/orders/{id}` | `CUSTOMER` | Chi tiết đơn hàng của chính mình |
| `PATCH` | `/api/orders/{id}/cancel` | `CUSTOMER` | Hủy đơn `PENDING` / `PENDING_PAYMENT` |
| `POST` | `/api/orders/{id}/mock-pay` | `CUSTOMER` | Thanh toán giả lập đơn `PENDING_PAYMENT` (khi bật giữ chỗ) |
| `GET` | `/api/admin/orders` | `STAFF`, `ADMIN` | Danh sách đơn hàng toàn hệ thống |
| `GET` | `/api/admin/orders/search` | `STAFF`, `ADMIN` | Tìm kiếm đơn hàng toàn hệ thống |
| `GET` | `/api/admin/orders/{id}` | `STAFF`, `ADMIN` | Chi tiết bất kỳ đơn hàng nào |
| `PATCH` | `/api/admin/orders/{id}/status` | `STAFF`, `ADMIN` | Cập nhật trạng thái (`CONFIRMED`, `SHIPPING`, `COMPLETED`, `CANCELLED`) |
| `GET` | `/api/health` · `/actuator/health` | Public | Kiểm tra tình trạng dịch vụ |
| `GET` | `/actuator/prometheus` · `/actuator/circuitbreakers` | Nội bộ / `ADMIN` | Metrics Prometheus & trạng thái Circuit Breaker |

## 7. Cài đặt và chạy

Yêu cầu: Git, JDK 21 (chạy Maven local), Docker / Docker Desktop (chạy MySQL + Redis + Monitoring + Nginx), Python 3 (script kiểm thử/hiệu năng).

```bash
git clone https://github.com/xuantung159/store_ktpm_v2.git
cd store_ktpm_v2
```

### Cách 1: H2 local

```bash
bash mvnw clean verify
bash mvnw spring-boot:run
```

> Windows PowerShell dùng `.\mvnw.cmd`. Chờ log `Started`, mở [Swagger H2](http://localhost:18080/swagger-ui.html). Tài khoản ADMIN seed sẵn trên H2: `admin@example.com` / `Admin@123`. H2 RAM mất dữ liệu khi dừng JVM.

### Cách 2: Docker Compose 1 instance (`compose.yaml`)

Sao chép `.env.example` sang `.env`, điền `MYSQL_PASSWORD`, `MYSQL_ROOT_PASSWORD`, `JWT_SECRET` (Base64 ≥ 32 byte ngẫu nhiên, vd `openssl rand -base64 48`) và tùy chọn `BOOTSTRAP_ADMIN_EMAIL` / `BOOTSTRAP_ADMIN_PASSWORD`:

```bash
cp .env.example .env
docker compose config --quiet
docker compose up --build -d --wait --wait-timeout 240
docker compose ps
```

Mặc định: API `http://localhost:18081` ([Swagger](http://localhost:18081/swagger-ui.html)), MySQL `127.0.0.1:3309` (schema `single_store_team`), Redis `127.0.0.1:6380`, Prometheus `http://localhost:9090`, Grafana `http://localhost:3000` (`admin` / `admin123`). Tài khoản bootstrap chỉ tạo khi bảng `users` còn trống.

### Cách 3: Docker Compose Horizontal Scaling (`compose.scale.yaml`)

Chạy 3 instance API (`api-1` leader + `api-2` + `api-3`) sau Nginx Load Balancer / Gatekeeper (`http://127.0.0.1:18080`) dùng chung MySQL, Redis và Prometheus/Grafana:

```bash
docker compose -f compose.scale.yaml up -d --build
docker compose -f compose.scale.yaml ps
```

Chi tiết kịch bản kiểm chứng Round-Robin, Gatekeeper (`403` cho `/actuator`), Redis cache/rate-limit dùng chung và Grafana Row 6 xem tại [docs/horizontal-scaling.md](docs/horizontal-scaling.md). Khi chạy production có thể ghép thêm [compose.prod.yaml](compose.prod.yaml).

## 8. Dùng thử tính năng

- Mở Swagger UI (`http://localhost:18080/swagger-ui.html` hoặc `:18081/swagger-ui.html`), login qua `POST /api/auth/login` rồi dán `accessToken` vào nút **Authorize** (không thêm `Bearer `).
- Luồng kiểm thử nhanh (hoặc chạy trực tiếp bằng IntelliJ HTTP Client với [docs/order-demo.http](docs/order-demo.http) và [docs/checkout-demo.http](docs/checkout-demo.http)):
  1. `ADMIN` / `STAFF` gọi `POST /api/products` tạo `DEMO-001` với `price=120000`, `stockQuantity=10`.
  2. Public gọi `POST /api/auth/register` → đổi sang token `CUSTOMER`, kiểm tra `GET /api/users/me`.
  3. `CUSTOMER` gọi `POST /api/orders` đặt 2 sản phẩm → kỳ vọng `201`, kho `10 → 8`; hủy bằng `PATCH /api/orders/{id}/cancel` → `200/CANCELLED`, kho hoàn về `10`.
  4. Thử giỏ hàng: `PUT /api/cart/items/{productId}` (`quantity=2`) → `POST /api/cart/checkout` → tạo đơn và `GET /api/cart` rỗng.

## 9. Kiểm thử và đánh giá hiệu năng

```bash
# Unit test, integration test & ArchUnit
bash mvnw clean verify

# Python test cho scripts và bộ benchmark
python3 -m unittest discover -s scripts -p "test_*.py"
python3 -m unittest performance.test_report
python3 -m unittest performance/kaggle_phase2/test_kaggle_phase2.py

# Kiểm chứng end-to-end trên Docker MySQL đang chạy (chỉ dùng DB demo)
python3 scripts/verify_mysql.py --base-url http://localhost:18081
```

> Trên Windows dùng `.\mvnw.cmd` và `python`. `verify_mysql.py` hỗ trợ thêm `--exercise-orders`, `--exercise-cart`, `--exercise-cart-concurrently`.

Tài liệu & minh chứng hiệu năng trong repo:
- So sánh chi tiết Phase 1 vs Phase 2 (Kaggle CPU, A/B Redis Cache, Selective Invalidation, Circuit Breaker): [performance/kaggle_phase2/PHASE1_VS_PHASE2_COMPARISON.md](performance/kaggle_phase2/PHASE1_VS_PHASE2_COMPARISON.md)
- Bộ benchmark Kaggle Phase 2 tối ưu: [performance/kaggle_phase2/README.md](performance/kaggle_phase2/README.md) (bản gốc: [performance/README.md](performance/README.md))
- Minh chứng Phase 1 baseline: [performance/REPORT.md](performance/REPORT.md)
- Báo cáo mở rộng ngang đa instance sau Nginx (E9): [performance/REPORT_TASK_1_3_NGINX_LB.md](performance/REPORT_TASK_1_3_NGINX_LB.md)
- Kịch bản SQL `EXPLAIN` (E5 Order Search, E8 Product Search): [performance/sql/e5_explain_order_search.sql](performance/sql/e5_explain_order_search.sql), [performance/sql/E8_explain_product_search.sql](performance/sql/E8_explain_product_search.sql)
