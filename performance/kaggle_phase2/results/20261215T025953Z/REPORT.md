# Báo cáo kiểm thử tải Single Store Team (Kaggle Phase 2 Optimized)

- Thời điểm UTC: 2026-12-15T03:02:19.333625+00:00
- Git commit: `53f31b6900709d99e859b4188197b8b50fc4b670`
- Nơi chạy: Kaggle CPU Notebook (Phase 2 Optimized)
- CPU: 4 luồng; RAM: 31.35 GiB
- Java: openjdk version "21.0.12.1" 2026-08-18
- MySQL: 8.0.46-0ubuntu0.24.04.6
- Locust: locust 2.32.1 from /usr/local/lib/python3.13/dist-packages/locust (Python 3.13.18)
- Redis: Redis server v=7.0.15 sha=00000000:0 malloc=jemalloc-5.3.0 bits=64 build=9d5b9ad0902a17d6 (product cache: `True`, auth user cache: `True`)
- Topology API: `1` instance(s) (ports: `18080`, load balancer: `none-direct`, scheduler leader: `api-1`)
- Profile tải: `phase2` | Workload: `phase2` | HTTP client: `fast` | Locust processes: `auto`
- Tuning: JVM `-Xms1g -Xmx4g -XX:+UseG1GC`, HikariCP max `40`, Tomcat threads `200`, MySQL buffer pool `2G` (flush=2, binlog_off=True)

## Cấu hình tối ưu Phase 2 đang bật

| Tham số | Giá trị |
|---|---|
| `PRODUCT_CACHE_ENABLED` / `INVALIDATION_MODE` | `True` / `selective` |
| `AUTH_USER_CACHE_ENABLED` / `TTL` | `True` / `PT30S` |
| `ORDER_SEARCH_MODE` | `batch` |
| `PRODUCT_SEARCH_MODE` / `COUNT_CACHE_TTL` | `fulltext` / `PT30S` |
| `INVENTORY_STRATEGY` | `pessimistic` |
| `RESERVATION_ENABLED` / `IDEMPOTENCY_ENABLED` | `False` / `True` |
| `RATE_LIMIT_BACKEND` / `ENABLED` / `TRUST_XFF` | `memory` / `False` / `False` |
| `LOGIN_ATTEMPT_BACKEND` / `TOKEN_BLACKLIST_BACKEND` | `memory` / `memory` |

## Quy mô dữ liệu lớn (Pre-seeded Dataset)

- Preset: `large` (thời gian seed: `22.18s`, FULLTEXT index applied: `True`)

| Bảng / Thành phần | Số bản ghi ban đầu |
|---|---:|
| `users` (lịch sử + tài khoản ảo) | 2,200 |
| `products` (`ACTIVE` / `INACTIVE`) | 20,200 (19,127 / 1,073) |
| `orders` (đơn hàng lịch sử) | 30,000 |
| `order_items` | 46,368 |
| `inventory_movements` | 67,847 |
| **Tổng bản ghi seed** | **166,615** |

## Kết quả tổng hợp theo pha

| Pha | Users | Giây | Requests | Lỗi | Lỗi % | RPS | p50 ms | p95 ms | p99 ms |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| smoke | 10 | 60 | 608 | 0 | 0.0 | 10.29 | 5.0 | 130.0 | 130.0 |
| baseline | 30 | 120 | 3622 | 0 | 0.0 | 30.36 | 3.0 | 130.0 | 130.0 |
| main | 60 | 240 | 14629 | 0 | 0.0 | 61.04 | 2.0 | 130.0 | 140.0 |
| high | 120 | 240 | 28910 | 0 | 0.0 | 120.44 | 2.0 | 130.0 | 160.0 |
| stress | 200 | 180 | 35702 | 0 | 0.0 | 198.27 | 3.0 | 140.0 | 260.0 |
| cache_off_main | 60 | 240 | 14439 | 0 | 0.0 | 60.41 | 4.0 | 130.0 | 150.0 |

## Chi tiết theo endpoint (pha `stress`)

| Endpoint | Requests | Lỗi | Lỗi % | RPS | p50 ms | p95 ms | p99 ms |
|---|---:|---:|---:|---:|---:|---:|---:|
| GET /api/orders/me | 3497 | 0 | 0.0 | 19.42 | 6.0 | 18.0 | 33.0 |
| GET /api/orders/me/search | 714 | 0 | 0.0 | 3.97 | 7.0 | 20.0 | 27.0 |
| GET /api/products | 13071 | 0 | 0.0 | 72.59 | 2.0 | 9.0 | 21.0 |
| GET /api/products/search | 5131 | 0 | 0.0 | 28.49 | 2.0 | 12.0 | 47.0 |
| GET /api/products/{id} | 7688 | 0 | 0.0 | 42.69 | 2.0 | 8.0 | 20.0 |
| POST /api/auth/login | 2378 | 0 | 0.0 | 13.21 | 160.0 | 410.0 | 550.0 |
| POST /api/cart/checkout | 1096 | 0 | 0.0 | 6.09 | 12.0 | 33.0 | 47.0 |
| POST /api/orders | 1031 | 0 | 0.0 | 5.73 | 12.0 | 35.0 | 54.0 |
| PUT /api/cart/items/{id} | 1096 | 0 | 0.0 | 6.09 | 5.0 | 18.0 | 31.0 |

## Đối chiếu A/B Redis Cache trên dữ liệu lớn

| Chỉ số | Tắt Cache (`cache_off_main`) | Bật Redis Cache (`main`) | Thay đổi |
|---|---:|---:|---|
| Thông lượng (RPS) | 60.41 | 61.04 | 1.01x |
| Độ trễ p50 (ms) | 4.0 | 2.0 | — |
| Độ trễ p95 (ms) | 130.0 | 130.0 | Giảm 0.0% |
| Độ trễ p99 (ms) | 150.0 | 140.0 | — |
| Tỉ lệ lỗi (%) | 0.0% | 0.0% | — |

## Giám sát Prometheus, Redis & Circuit Breaker theo pha

| Pha | List Hit% | Detail Hit% | Redis Global Hit% | Evict | HTTP 429 / 503 | CB `productCache` | CB `database` | Orders | Hikari (act/pend/max) | Heap MB |
|---|---:|---:|---:|---:|---:|---|---|---:|---|---:|
| smoke | 88.72% (291/328) | 66.92% (87/130) | 52.56% (1.3MB) | 27 | 0 / 0 | CLOSED (blk:0) | CLOSED (blk:0) | 27 | 0.0/0.0/40.0 | 431.0 |
| baseline | 94.82% (1829/1929) | 80.4% (599/745) | 57.13% (1.47MB) | 201 | 0 / 0 | CLOSED (blk:0) | CLOSED (blk:0) | 201 | 0.0/0.0/40.0 | 591.83 |
| main | 97.0% (7240/7464) | 83.84% (2599/3100) | 59.1% (1.66MB) | 891 | 0 / 0 | CLOSED (blk:0) | CLOSED (blk:0) | 891 | 0.0/0.0/40.0 | 106.1 |
| high | 98.29% (14621/14876) | 88.75% (5520/6220) | 61.08% (1.96MB) | 1689 | 0 / 0 | CLOSED (blk:0) | CLOSED (blk:0) | 1689 | 0.0/0.0/40.0 | 216.2 |
| stress | 98.92% (18009/18205) | 92.34% (7104/7693) | 62.03% (2.04MB) | 2129 | 0 / 0 | CLOSED (blk:0) | CLOSED (blk:0) | 2129 | 0.0/0.0/40.0 | 215.07 |
| cache_off_main | 0.0% (0/0) | 0.0% (0/0) | 0.0% (1.04MB) | 0 | 0 / 0 | CLOSED (blk:0) | CLOSED (blk:0) | 820 | 0.0/0.0/40.0 | 87.76 |

## Tài nguyên tiến trình (Peak RSS MB / CPU %)

| Pha | Java API | MySQL | Redis | Locust Client |
|---|---|---|---|---|
| smoke | 1014.0 MB / 22.8% | 454.6 MB / 2.3% | 7.6 MB / 0.3% | 69.9 MB / 5.1% |
| baseline | 1053.4 MB / 52.4% | 460.5 MB / 4.2% | 7.7 MB / 0.5% | 67.4 MB / 5.1% |
| main | 1118.0 MB / 79.8% | 467.8 MB / 6.1% | 7.9 MB / 0.8% | 59.2 MB / 6.7% |
| high | 1132.7 MB / 131.0% | 514.9 MB / 9.5% | 8.2 MB / 1.2% | 161.7 MB / 13.2% |
| stress | 1134.9 MB / 214.1% | 523.1 MB / 13.9% | 8.3 MB / 1.6% | 163.9 MB / 20.0% |
| cache_off_main | 1146.7 MB / 95.6% | 536.8 MB / 21.9% | 8.1 MB / 0.1% | 59.5 MB / 6.7% |

## Kiểm toán toàn vẹn dữ liệu sau tải (PASS)

- Sản phẩm âm tồn kho (`stock_quantity < 0`): `0`
- Bản ghi `inventory_movements` lệch công thức kho: `0`
- Sản phẩm lệch giữa `products.stock_quantity` và tổng sổ cái kho: `0`
- Đơn hàng thiếu `order_items`: `0`
- Giữ chỗ `inventory_reservations` còn `ACTIVE` nhưng đơn không phải `PENDING_PAYMENT`: `0`
- Khóa `idempotency_keys` bị kẹt ở trạng thái `PROCESSING`: `0`
- Tổng bản ghi sau bài đo: `users`=2,202, `products`=20,202, `orders`=35,768, `order_items`=52,136, `cart_items`=1, `inventory_movements`=73,617, `inventory_reservations`=0, `idempotency_keys`=5,768.

## Đối chiếu tự động

- Tổng request trong các pha có CSV: 97910; tổng request thất bại: 0.
- RPS từ pha đầu đến pha cuối có số liệu: 10.29 → 60.41; p95 trong khoảng 130.0–140.0 ms.
- Các pha chạy tuần tự trên cùng database; API/MySQL/Redis/Locust chia sẻ CPU/RAM Kaggle và gọi qua localhost.

- Quét `api.log`: 0 dòng có mẫu ERROR/Exception.
