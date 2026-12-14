# Horizontal Scaling, Load Balancing & Gatekeeper (`compose.scale.yaml`)

Tài liệu hướng dẫn triển khai và kiểm chứng mở rộng ngang (Horizontal Scaling) với **Nginx Load Balancer / Gatekeeper** đứng trước **3 instance API** (`api-1`, `api-2`, `api-3`), dùng chung **MySQL** và **Redis**, kèm **Prometheus + Grafana** giám sát phân bổ tải theo từng instance.

## Kiến trúc triển khai

```
Client
  │
  ▼  (127.0.0.1:18080 — chặn /actuator & /h2-console với 403)
Nginx Load Balancer + Gatekeeper (round-robin, X-Upstream-Addr)
  ├──▶ api-1:8080 (APP_SCHEDULING_ENABLED=true  — leader chạy background jobs)
  ├──▶ api-2:8080 (APP_SCHEDULING_ENABLED=false — worker stateless)
  └──▶ api-3:8080 (APP_SCHEDULING_ENABLED=false — worker stateless)
          │                    │
          ▼                    ▼
     Redis 7.4            MySQL 8.4
   - Product Cache       - Nguồn sự thật (Products, Orders, Users)
   - Auth User Cache     - Idempotency keys
   - Rate Limit (Lua)    - Inventory locking & Reservations
   - LoginAttemptLimiter (Lua)
   - Token Blacklist (JWT revocation)

Prometheus (nội bộ Docker) ──▶ scrape api-1:8080, api-2:8080, api-3:8080 (/actuator/prometheus)
       │
       ▼
    Grafana (http://localhost:3000) — Row 6: Horizontal Scaling & Load Balancing
```

## Những điểm xử lý để chạy đa instance an toàn

1. **JWT Stateless & Auth User Cache trên Redis**: Mọi instance đều xác thực cùng JWT secret và chia sẻ trạng thái user/tokenVersion qua Redis + MySQL.
2. **Distributed Product Cache (Redis)**: Khi `api-1` cập nhật sản phẩm và xóa/cập nhật cache trong Redis, `api-2` và `api-3` lập tức thấy dữ liệu mới.
3. **Distributed Rate Limiter & `LoginAttemptLimiter` (Redis)**:
   - `RATE_LIMIT_BACKEND=redis` + `RATE_LIMIT_TRUST_FORWARDED_FOR=true` chia sẻ token bucket qua Redis.
   - `LOGIN_ATTEMPT_BACKEND=redis` dùng Lua script (`redis/login_attempt_failure.lua`) đếm số lần đăng nhập sai tập trung trên Redis, có fallback tự động về in-memory nếu Redis tạm gián đoạn.
   - `TOKEN_BLACKLIST_BACKEND=redis` (kèm `TOKEN_BLACKLIST_KEY_PREFIX`, `TOKEN_BLACKLIST_REDIS_RETRY_AFTER`) chia sẻ danh sách JWT bị thu hồi/đăng xuất giữa cả 3 instance qua Redis thay vì rơi về `memory`.
4. **Scheduled Jobs chỉ chạy ở 1 instance**:
   - `SchedulingConfig` bật `@EnableScheduling` theo cờ `APP_SCHEDULING_ENABLED` (`app.scheduling.enabled`).
   - `compose.scale.yaml` đặt `APP_SCHEDULING_ENABLED=true` chỉ ở `api-1` (leader) và `false` ở `api-2`, `api-3` để `ReservationExpiryJob` và `IdempotencyCleanupJob` không chạy trùng lặp.
5. **Gatekeeper (Nginx)**:
   - Chặn hoàn toàn `/actuator` và `/h2-console` từ bên ngoài (`403 Forbidden`), trong khi Prometheus vẫn scrape `/actuator/prometheus` trực tiếp qua mạng nội bộ Docker.
   - Bổ sung các header bảo mật (`X-Content-Type-Options`, `X-Frame-Options`, `Referrer-Policy`, tắt `server_tokens`).

## Cách khởi chạy

Đảm bảo đã có file `.env` (sao chép từ `.env.example` và điền `MYSQL_PASSWORD`, `MYSQL_ROOT_PASSWORD`, `JWT_SECRET`):

```bash
docker compose -f compose.scale.yaml up -d --build
```

Kiểm tra trạng thái các container:

```bash
docker compose -f compose.scale.yaml ps
```

## Kịch bản kiểm chứng nhanh (Demo bảo vệ)

### 1. Chứng minh Round-Robin Load Balancing
Gọi liên tiếp 6 lần vào `/api/health` và xem header `X-Upstream-Addr` luân phiên qua IP của `api-1`, `api-2`, `api-3`:

```powershell
1..6 | ForEach-Object {
  $res = Invoke-WebRequest -Uri "http://127.0.0.1:18080/api/health" -UseBasicParsing
  "Req $_ -> HTTP $($res.StatusCode) | Upstream: $($res.Headers['X-Upstream-Addr'])"
}
```

### 2. Chứng minh Gatekeeper ẩn `/actuator` ra bên ngoài
```powershell
curl.exe -i http://127.0.0.1:18080/actuator/prometheus
# Kỳ vọng: HTTP/1.1 403 Forbidden
```
Trong khi đó, mở Prometheus tại `http://127.0.0.1:9090/targets` sẽ thấy cả 3 target `api-1:8080`, `api-2:8080`, `api-3:8080` đều ở trạng thái **UP**.

### 3. Chứng minh Redis Cache tập trung (Cross-instance Cache Consistency)
- Gọi `GET http://127.0.0.1:18080/api/products` để warm cache trên Redis.
- Admin cập nhật 1 sản phẩm (`PUT /api/products/{id}`) — request rơi vào 1 instance (ví dụ `api-1`).
- Gọi tiếp `GET /api/products/{id}` nhiều lần (rơi vào `api-2`, `api-3`) — mọi instance đều trả về dữ liệu mới ngay lập tức.

### 4. Chứng minh `LoginAttemptLimiter` dùng chung Redis
Gửi 5 lần đăng nhập sai mật khẩu cho cùng 1 email qua Nginx (các request phân bổ đều sang `api-1`, `api-2`, `api-3`). Đến lần thứ 6 (bất kể instance nào xử lý), hệ thống trả ngay `429 Too Many Requests` kèm header `Retry-After`.

### 5. Quan sát phân bổ tải trực quan trên Grafana
- Mở Grafana tại `http://127.0.0.1:3000` (mặc định `admin` / `admin123`).
- Kéo xuống mục **6. Mở rộng ngang & Phân tải (Horizontal Scaling & Load Balancing)** để xem:
  - **Active API Instances** = `3`
  - **Throughput (RPS) theo từng Instance** (`api-1:8080`, `api-2:8080`, `api-3:8080`) chia tải đồng đều.
  - **Latency p95 theo từng Instance (ms)**.

## Dừng stack

```bash
docker compose -f compose.scale.yaml down
```
