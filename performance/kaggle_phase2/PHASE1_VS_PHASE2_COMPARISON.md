# Báo cáo so sánh chi tiết Hiệu năng, Khả năng chịu lỗi & Kiến trúc: Pha 1 vs Pha 2 — Single Store Team

> **Nguyên tắc số liệu:** Toàn bộ số liệu định lượng trong tài liệu này được trích trực tiếp từ các tệp minh chứng đã chạy và lưu trong repository (CSV/JSON/Markdown/log). Những hạng mục mới chỉ có kịch bản & kiểm thử logic (chưa có lượt chạy Kaggle thực nghiệm riêng) được đánh dấu minh bạch ở Mục 8.

---

## 1. Tổng quan nguồn minh chứng & Kiến trúc hai Pha

```mermaid
flowchart LR
    subgraph P1["Pha 1 — Baseline (commit 941ec24)"]
        L1["Locust (HttpUser)\n5 endpoints, 60u max"] --> A1["1x Spring Boot\n(N+1 orders, LIKE search,\nno cache, no CB)"]
        A1 --> M1["MySQL 8\n~125 rows (V1–V2)"]
    end

    subgraph P2["Pha 2 — Optimized & Resilient (commit 53f31b6 / main)"]
        L2["Locust (FastHttpUser)\n9 endpoints, 200u, multi-proc"] --> N2["Direct / Nginx LB + Gatekeeper\n(1–3x Stateless API)"]
        N2 --> A2["Spring Boot Phase 2\n(Batch orders, FULLTEXT, Idempotency,\nSelective Cache, Resilience4j CB)"]
        A2 --> R2["Redis 7\n(Product Cache + AuthUserCache\n+ RateLimit/Blacklist)"]
        A2 --> M2["MySQL 8 Tuned\n166,615 rows (V1–V7 + FT index)"]
        A2 -.-> O2["Prometheus + Grafana\n(24 metrics, 9 alerts, 20+ panels)"]
    end
```

### Bảng đối chiếu tổng thể môi trường & năng lực hệ thống

| Khía cạnh | Pha 1 (Baseline) | Pha 2 (Optimized & Resilient) | Bước nhảy / Ý nghĩa |
|---|---|---|---|
| **Commit / Run minh chứng** | `941ec24` — Kaggle `20261021T023505Z` | `53f31b6` — Kaggle `20261215T025953Z` (+ CB `7c675bf`, Monitoring `7c675bf`) | Cả 2 đều đo trên Kaggle CPU **4 vCPU, 31.35 GiB RAM**, JDK 21, MySQL 8.0.46, Locust 2.32.1 |
| **Schema & Migrations** | Flyway `V1–V2` (6 bảng) | Flyway `V1–V7` (8 bảng: thêm `token_version`, `@Version`, `inventory_reservations`, `idempotency_keys`, RBAC `STAFF`) + FULLTEXT & keyset index | Hỗ trợ đầy đủ bảo mật, chống trùng đơn, giữ chỗ tồn kho và tìm kiếm toàn văn |
| **Quy mô dữ liệu seed** | ~62 sản phẩm, ~60 users, 0 đơn lịch sử (**~125 dòng**) | **20,200** sản phẩm, **2,200** users, **30,000** đơn, **46,368** `order_items`, **67,847** `inventory_movements` (**166,615 dòng**) | **Lớn hơn >1,300 lần** (seed chỉ mất `22.18s`) |
| **Độ phức tạp workload** | 5 endpoint, 100% trang 0, mỗi user ghi SKU riêng, think time `1–3s` | 9 endpoint (thêm Search, Cart Checkout, Search Orders), Pareto 80/20, phân trang sâu, 15% hotspot SKU, `Idempotency-Key`, think time `0.5–1.5s` | Sát tải thương mại điện tử thực tế hơn nhiều |
| **Mức tải tối đa đo thành công** | **60 users** (`29.27 RPS`, `13,943` req, `0` lỗi) | **200 users** (**`198.27 RPS`**, **`97,910`** req, `0` lỗi) | Thông lượng đỉnh **tăng 6.77x**, tổng request **tăng 7.02x**, giữ **0.00% lỗi** |
| **Caching** | Không có | Redis Product Cache (`selective` invalidation) + Redis Auth User Cache (`30s`) + Search Count Cache (`30s`) | List Hit đạt **98.92%**, Detail Hit đạt **92.34%**, giảm **72.1%** CPU MySQL |
| **Truy vấn DB** | `ORDER_SEARCH_MODE=n_plus_one`, `PRODUCT_SEARCH_MODE=like` | `ORDER_SEARCH_MODE=batch`, `PRODUCT_SEARCH_MODE=fulltext` | Giữ `GET /api/orders/me` ở `p95 = 10ms` trên 30k đơn; `search` `p50 = 2ms` trên 20k SP |
| **Chịu lỗi (Resilience)** | Không có Circuit Breaker (lỗi Redis/DB làm treo thread & trả `500`/timeout) | Resilience4j CB cho `productCache` + `database` | Lỗi timeout khi Redis treo giảm **100% → 13.33%**, RPS tăng **3.58x–4.98x**; DB sập fail-fast `503` giảm **90%** `500` |
| **Giám sát (Observability)** | Chỉ có `api.log` tĩnh + CSV Locust sau chạy | Micrometer + `/actuator/prometheus` + Prometheus + Grafana + `/proc` CPU/RAM + Redis `INFO` | Scrape `38.93ms`, **24/24** metric khớp **9 alert rules** & **20+ panels**, vẫn scrape `200 OK` khi DB sập |
| **Toàn vẹn & Mở rộng ngang** | Single instance, state trong JVM, không kiểm toán SQL sau tải | Kiểm toán SQL **8 bảng PASS 100%**; hỗ trợ Nginx LB + 3 API stateless (`compose.scale.yaml`) | Sẵn sàng scale ngang & rolling restart |

---

## 2. So sánh Kaggle CPU Load Test: Pha 1 vs Pha 2

Nguồn dữ liệu gốc:
- **Pha 1:** [performance/REPORT.md](../REPORT.md) và [20261021T023505Z/high_stats.csv](../results/20261021T023505Z/high_stats.csv)
- **Pha 2:** [20261215T025953Z/REPORT.md](results/20261215T025953Z/REPORT.md) và [20261215T025953Z/endpoints_summary.csv](results/20261215T025953Z/endpoints_summary.csv)

### 2.1. Bảng so sánh tổng hợp theo từng mức tải

| Mức tải | Pha 1 — Pha / Users | Pha 1 RPS | Pha 1 p50 / p95 / p99 (ms) | Pha 2 — Pha / Users | Pha 2 RPS | Pha 2 p50 / p95 / p99 (ms) | Tỉ lệ RPS (P2/P1) | Lỗi (%) |
|---|---|---:|---|---|---:|---|---:|---:|
| Khởi động | `smoke` (5u, 60s) | 2.46 | 8 / 87 / 100 | `smoke` (10u, 60s) | 10.29 | 5 / 130 / 130 | 4.18x | 0% vs 0% |
| Cơ sở | `baseline` (10u, 120s) | 5.01 | 5 / 85 / 90 | `baseline` (30u, 120s) | 30.36 | 3 / 130 / 130 | 6.06x | 0% vs 0% |
| Tải trung bình | `main` (30u, 300s) | 14.82 | 3 / 82 / 88 | `main` (60u, 240s) | **61.04** | **2** / 130 / 140 | 4.12x | 0% vs 0% |
| **Cùng mốc 60 users** | **`high` (60u, 300s)** | **29.27** | **3 / 82 / 91** | **`main` (60u, 240s)** | **61.04** | **2 / 130 / 140** | **2.09x** | **0% vs 0%** |
| Tải cao (mới ở P2) | *Chưa đo* | — | — | `high` (120u, 240s) | **120.44** | **2** / 130 / 160 | — | 0.0% |
| **Stress đỉnh (mới ở P2)** | *Chưa đo* | — | — | **`stress` (200u, 180s)** | **198.27** | **3** / 140 / 260 | **6.77x vs đỉnh P1** | **0.0%** |

> **Giải thích vì sao `p95` tổng hợp ở Pha 2 là `130–140 ms` so với `82 ms` của Pha 1 dù hầu hết endpoint nhanh hơn:**
> - Nhìn vào bảng phân rã theo endpoint bên dưới (Mục 2.2), **toàn bộ 8/9 endpoint nghiệp vụ ở Pha 2 (60u) đều có `p95` chỉ `4–23 ms`** (và kể cả ở **200u `stress`** cũng chỉ `8–35 ms`!).
> - Riêng `POST /api/auth/login` (chiếm `7%` tổng lưu lượng, nên nằm đúng vùng phân vị `p93–p100`) dùng **BCrypt** cố ý tốn CPU để chống brute-force. Ở Pha 2, tải tăng từ 30 → 198 RPS khiến CPU chia sẻ cho BCrypt tăng từ `82–95 ms` (Pha 1, 3 login/s) lên `130–150 ms` (Pha 2 60u, 4.3 login/s) và `160–410 ms` (Pha 2 200u, 13.2 login/s). Do đó **`p95` tổng hợp phản ánh trực tiếp chi phí BCrypt của endpoint đăng nhập**, không phải sự suy giảm của tầng đọc/ghi dữ liệu.

### 2.2. So sánh chi tiết theo từng Endpoint (Cùng 60 Users & Đỉnh 200 Users)

| Endpoint | Pha 1 `high` (60u, ~62 SP) `p50` / `p95` / `p99` | Pha 2 `main` (60u, 20,200 SP) `p50` / `p95` / `p99` | Pha 2 `stress` (200u, 20,200 SP) `p50` / `p95` / `p99` | Nhận xét kỹ thuật |
|---|---|---|---|---|
| `GET /api/products` | 2 / 3 / 5 ms | **2 / 4 / 7 ms** | 2 / 9 / 21 ms | Dữ liệu lớn hơn **325x**, phân trang sâu 0–25, vẫn giữ `p50 = 2ms` (`List Hit = 97.0%–98.9%`) |
| `GET /api/products/{id}` | 3 / 4 / 6 ms | **2 / 4 / 8 ms** | 2 / 8 / 20 ms | Nhanh hơn Pha 1 ở `p50` (`3 → 2ms`) trên 20,200 SKU (`Detail Hit = 83.8%–92.3%`) |
| `GET /api/orders/me` | 6 / 10 / 13 ms | **6 / 10 / 21 ms** | 6 / 18 / 33 ms | Giữ nguyên `p50/p95 = 6/10ms` dù DB có **30,000 đơn lịch sử** (nhờ `ORDER_SEARCH_MODE=batch` + `AuthUserCache`) |
| `POST /api/orders` | 17 / 25 / 37 ms | **12 / 21 / 36 ms** | 12 / 35 / 54 ms | **Nhanh hơn Pha 1** (`p50 -29.4%`, `p95 -16.0%`) dù thêm `Idempotency-Key` + 15% hotspot SKU |
| `POST /api/auth/login` | 82 / 95 / 110 ms | 130 / 150 / 170 ms | 160 / 410 / 550 ms | Bị chi phối bởi BCrypt CPU khi RPS đăng nhập tăng gấp `4.4x` (3.0 → 13.2 login/s) |
| `GET /api/products/search` *(mới P2)* | *Chưa đo* | **2 / 13 / 37 ms** | **2 / 12 / 47 ms** | `FULLTEXT` index + `COUNT_CACHE_TTL=30s` + Redis cho `p50 = 2ms` trên 20,200 SKU tiếng Việt |
| `GET /api/orders/me/search` *(mới P2)* | *Chưa đo* | **6 / 9 / 22 ms** | 7 / 20 / 27 ms | Truy vấn theo lô (`batch`), không bị N+1 |
| `PUT /api/cart/items/{id}` *(mới P2)* | *Chưa đo* | **5 / 9 / 16 ms** | 5 / 18 / 31 ms | Atomic upsert ổn định, `0` lỗi tranh chấp |
| `POST /api/cart/checkout` *(mới P2)* | *Chưa đo* | **12 / 23 / 34 ms** | 12 / 33 / 47 ms | Giao dịch đầy đủ (giỏ hàng → trừ kho → sổ cái → idempotency) chỉ `12ms` trung vị |

---

## 3. Phân tích tác động của Redis Cache, Selective Invalidation & FULLTEXT (A/B)

### 3.1. Đối chiếu A/B trực tiếp trên Kaggle MySQL 8 (`main` vs `cache_off_main`, 60 Users, 166,615 dòng)

Trong lượt chạy `20261215T025953Z`, cả 2 pha chạy trên cùng database lớn ở `60` users (`think time 0.5–1.5s` nên lưu lượng đầu vào đều ~60–61 RPS). Sự khác biệt thể hiện cực kỳ rõ ở **độ trễ từng endpoint** và **CPU MySQL**:

| Chỉ số / Endpoint | Tắt Cache (`cache_off_main`) | Bật Redis Cache + AuthCache (`main`) | Cải thiện |
|---|---:|---:|---|
| **CPU MySQL (trung bình)** | **21.9%** | **6.1%** | **Giảm 3.59x (-72.1% tải DB)** |
| **CPU Java API (trung bình)** | **95.6%** | **79.8%** | **Giảm 16.5%** |
| **Độ trễ tổng hợp `p50`** | 4.0 ms | **2.0 ms** | **Giảm 50.0%** |
| `GET /api/products/search` (`p50` / `p95` / `p99`) | 14 / 46 / 100 ms | **2 / 13 / 37 ms** | **Nhanh hơn 7.0x (`p50`), giảm 71.7% (`p95`), giảm 63.0% (`p99`)** |
| `GET /api/orders/me` (`p50` / `p95` / `p99`) | 7 / 19 / 46 ms | **6 / 10 / 21 ms** | **Giảm 47.4% (`p95`), giảm 54.3% (`p99`)** *(tác động `AuthUserCache` + giảm tải DB)* |
| `GET /api/orders/me/search` (`p50` / `p95` / `p99`) | 8 / 19 / 54 ms | **6 / 9 / 22 ms** | **Giảm 52.6% (`p95`), giảm 59.3% (`p99`)** |
| `GET /api/products/{id}` (`p50` / `p95` / `p99`) | 3 / 8 / 19 ms | **2 / 4 / 8 ms** | **Giảm 50.0% (`p95`), giảm 57.9% (`p99`)** |
| `GET /api/products` (`p50` / `p95` / `p99`) | 3 / 6 / 15 ms | **2 / 4 / 7 ms** | **Giảm 33.3% (`p95`), giảm 53.3% (`p99`)** |
| `POST /api/cart/checkout` (`p50` / `p95` / `p99`) | 15 / 36 / 160 ms | **12 / 23 / 34 ms** | **Giảm 36.1% (`p95`), giảm 78.8% (`p99`)** |
| `POST /api/orders` (`p50` / `p95` / `p99`) | 14 / 30 / 59 ms | **12 / 21 / 36 ms** | **Giảm 30.0% (`p95`), giảm 39.0% (`p99`)** |
| `PUT /api/cart/items/{id}` (`p50` / `p95` / `p99`) | 7 / 17 / 97 ms | **5 / 9 / 16 ms** | **Giảm 47.1% (`p95`), giảm 83.5% (`p99`)** |

### 3.2. Tiến hóa trong chính Pha 2: `FULL` Invalidation + `LIKE` vs `SELECTIVE` Invalidation + `FULLTEXT`

Đối chiếu giữa bản benchmark trung gian Pha 2 (`KAGGLE_LOAD_TEST_V2_REPORT.md` ở commit `7c675bf`, dùng `FULL` invalidation + `LIKE`) và bản tối ưu mới nhất (`20261215T025953Z`, dùng `SELECTIVE` invalidation + `FULLTEXT`):

| Chỉ số | Pha 2 ban đầu (`FULL` invalidation + `LIKE`, H2 166k dòng) | Pha 2 tối ưu (`SELECTIVE` + `FULLTEXT`, Kaggle MySQL 166k dòng) | Ý nghĩa kiến trúc |
|---|---|---|---|
| `product_list` Cache Hit Rate ở 10u | 40.44% | **88.72%** | Không còn bị xóa trắng toàn bộ list cache mỗi khi có đơn hàng mới |
| `product_list` Cache Hit Rate ở 30u | 7.25% | **94.82%** | Tăng **+87.57 điểm %** |
| `product_list` Cache Hit Rate ở 60u | **4.91%** *(sụp đổ cache khi ghi đồng thời)* | **97.00%** *(và **98.92%** ở 200u)* | **Khắc phục triệt để bài toán cache thrashing (E4 → E4b)** |
| `product_detail` Cache Hit Rate (60u → 200u) | 75.00% (60u) | **83.84% (60u) → 92.34% (200u)** | Ổn định ở tải cao, Redis chỉ tốn **2.04 MB** bộ nhớ keyspace |
| Bão hòa thuần đọc 20 luồng không think time *(A/B tại `7c675bf`)* | Tắt cache: `8.90 RPS`, `p95 = 4,769 ms`, **18.09% lỗi** | Bật cache: **`48.42 RPS` (5.44x)**, `p95 = 502 ms` (**-89.5%**), **0% lỗi** | Chứng minh trực tiếp lợi ích tối đa của cache khi không bị think time chặn trần |

### 3.3. Giám sát tài nguyên tiến trình (Mới có ở Pha 2)

| Pha (`20261215T025953Z`) | Users | RPS | Java API (RSS / CPU) | MySQL (RSS / CPU) | Redis (RSS / CPU) | Locust Client (RSS / CPU) |
|---|---:|---:|---|---|---|---|
| `smoke` | 10 | 10.29 | 1,014 MB / 22.8% | 455 MB / 2.3% | 7.6 MB / 0.3% | 70 MB / 5.1% |
| `baseline` | 30 | 30.36 | 1,053 MB / 52.4% | 461 MB / 4.2% | 7.7 MB / 0.5% | 67 MB / 5.1% |
| `main` | 60 | 61.04 | 1,118 MB / 79.8% | 468 MB / 6.1% | 7.9 MB / 0.8% | 59 MB / 6.7% |
| `high` | 120 | 120.44 | 1,133 MB / 131.0% | 515 MB / 9.5% | 8.2 MB / 1.2% | 162 MB / 13.2% |
| **`stress`** | **200** | **198.27** | **1,135 MB / 214.1%** | **523 MB / 13.9%** | **8.3 MB / 1.6%** | **164 MB / 20.0%** |
| `cache_off_main` | 60 | 60.41 | 1,147 MB / 95.6% | 537 MB / **21.9%** | 8.1 MB / 0.1% | 60 MB / 6.7% |

- **Điểm nổi bật:** Ngay ở đỉnh **200 users (198.27 RPS)**, MySQL chỉ dùng **13.9% CPU** và Redis dùng **1.6% CPU** (`8.3 MB` RAM); Locust Client chỉ dùng **20.0% CPU** (nhờ `FastHttpUser` + `--processes auto` 2 workers), chứng minh **không có nghẽn phía client** và toàn bộ hệ thống còn biên độ rất rộng ở tầng DB/Cache.

---

## 4. So sánh Khả năng chịu lỗi — Resilience4j Circuit Breaker

Nguồn minh chứng: `7c675bf:performance/CIRCUIT_BREAKER_REPORT.md` và `performance/results/circuit_breaker_comparison.json` (đo trên 2 JAR độc lập: bản `main` chưa có CB vs bản Pha 2 có Resilience4j CB).

### 4.1. Khi Redis treo / phản hồi chậm (`1200ms` delay, timeout Redis `500ms`)

| Kịch bản | Chỉ số | Pha 1 / Không có CB | Pha 2 / Có Circuit Breaker | Cải thiện |
|---|---|---:|---:|---|
| **KB1: Client SLA `450ms`** (`150` req, 10 luồng) | Thành công `HTTP 200` | **0 / 150** | **130 / 150** | **+130 req sống sót** |
| | Tỉ lệ lỗi timeout | **100.00%** | **13.33%** *(chỉ lúc dò lỗi đầu)* | **Giảm 86.67 điểm %** |
| | Thông lượng (RPS) | 21.93 req/s | **78.51 req/s** | **Tăng 3.58x** |
| | Độ trễ trung vị `p50` | 452.09 ms | **76.21 ms** | **Nhanh hơn 5.93x** |
| | Log `WARN` lỗi Redis | 220 dòng | **24 dòng** (`201` lệnh bị CB chặn) | **Giảm 89.1% bão log** |
| **KB2: Client timeout `3000ms`** (`100` req, 10 luồng) | Yêu cầu chậm `>500ms` | **100.00%** | **12.00%** | **Giảm 88.00 điểm %** |
| | Thông lượng (RPS) | 11.91 req/s | **59.30 req/s** | **Tăng 4.98x** |
| | `p50` / `p95` | 800.11 / 1,056.89 ms | **86.38 / 596.92 ms** | **Nhanh hơn 9.26x (`p50`), giảm 43.5% (`p95`)** |
| **KB3: Tự phục hồi** (`40 → 60 → 40` req) | Pha Redis khỏe | 0% lỗi / 67.63 RPS | **0% lỗi / 75.73 RPS** | Không giảm tốc khi bình thường |
| | Pha Redis treo | 100% lỗi / 13.21 RPS | **20% lỗi / 41.40 RPS** (`OPEN`) | **Tăng 3.13x RPS** |
| | Pha Redis hồi phục | 0% lỗi / 94.08 RPS | **0% lỗi / 74.31 RPS** (`CLOSED`) | Tự chuyển `OPEN → HALF_OPEN → CLOSED`, không cần restart |

### 4.2. Khi Database mất kết nối hoàn toàn (`50` req, 5 luồng, tắt Redis cache)

| Chỉ số | Pha 1 / Không có CB | Pha 2 / Có `database` CB | Cải thiện |
|---|---:|---:|---|
| Lỗi `HTTP 500` đâm thẳng vào DB lỗi | **100.00% (50/50)** | **10.00% (5/50)** | **Giảm 90.00 điểm %** |
| Fail-fast `HTTP 503` + `Retry-After` | **0.00% (0/50)** | **90.00% (45/50)** | Mã HTTP chuẩn + bảo vệ thread/connection pool |
| Độ trễ trung bình / `p50` | 75.14 / 58.09 ms | **47.53 / 34.95 ms** | **Giảm 36.7% (`avg`) / 39.8% (`p50`)** |
| Thông lượng xử lý fail-fast (RPS) | 64.54 req/s | **103.25 req/s** | **Tăng 1.60x** |
| Log lỗi `Database operation failed` | 50 lần | **5 lần** | **Giảm 90.0% áp lực & log lỗi DB** |

---

## 5. So sánh Giám sát & Quan sát hệ thống (Observability)

Nguồn minh chứng: `7c675bf:performance/MONITORING_REPORT.md` và `performance/results/monitoring_verification.json`.

| Tiêu chí | Pha 1 | Pha 2 (Prometheus + Grafana) |
|---|---|---|
| Thu thập metric realtime | Không có (chỉ đọc file CSV/log sau khi dừng test) | `/actuator/prometheus` chuẩn Micrometer, độ trễ scrape **38.93 ms** avg (`85.41 ms` max) |
| Độ phủ chỉ số | Chỉ có RPS & latency phía client Locust | **24 / 24** metric ứng dụng (HTTP histogram SLO `5ms→5s`, Redis cache hit/miss/evict, Resilience4j CB state/failure rate, Business orders/revenue/auth, HikariCP, JVM heap/GC) |
| Cảnh báo & Dashboard | Không có | **9 Prometheus alert rules** (3 nhóm) + **Grafana dashboard** (5–6 nhóm, 20+ panel, có Row 6 Horizontal Scaling) |
| **Chịu lỗi khi Database sập** | Mất khả năng quan sát | `PrometheusScrapeTokenFilter` xác thực trong RAM (không truy vấn DB): khi DB chết hoàn toàn (`database` CB = `OPEN`, `/actuator/health` = `503 DOWN`), `/actuator/prometheus` **vẫn trả `200 OK` trong `46.2 ms`** để phát cảnh báo tức thì |

---

## 6. Toàn vẹn dữ liệu & An toàn giao dịch

| Bất biến kiểm toán SQL sau bài tải | Pha 1 (`20261021T023505Z`) | Pha 2 (`20261215T025953Z` — 97,910 req, 5,768 đơn mới) |
|---|---|---|
| Tồn kho âm (`products.stock_quantity < 0`) | *Không kiểm toán tự động sau tải* | **`0` / 20,202** (**PASS**) |
| Lệch phương trình sổ cái `inventory_movements` | *Không kiểm toán* | **`0` / 73,617** (**PASS**) |
| Lệch `products.stock_quantity` vs `SUM(quantity_change)` | *Không kiểm toán* | **`0` / 20,202** (**PASS**) |
| Đơn hàng thiếu `order_items` | *Không kiểm toán* | **`0` / 35,768** (**PASS**) |
| `inventory_reservations` còn `ACTIVE` nhưng đơn khác `PENDING_PAYMENT` | *Chưa có tính năng* | **`0`** (**PASS**) |
| `idempotency_keys` bị kẹt ở `PROCESSING` | *Chưa có tính năng* | **`0` / 5,768** (**PASS**) |
| Quét `api.log` mẫu `ERROR` / `Exception` | `0` dòng | **`0` dòng** (**PASS**) |

---

## 7. Mở rộng ngang & Bảo mật phân tán (Horizontal Scaling)

Nguồn thiết kế & hướng dẫn: [performance/REPORT_TASK_1_3_NGINX_LB.md](../REPORT_TASK_1_3_NGINX_LB.md), [docs/horizontal-scaling.md](../../docs/horizontal-scaling.md), [compose.scale.yaml](../../compose.scale.yaml).

| Hạng mục | Pha 1 | Pha 2 (`compose.scale.yaml` + `kaggle_phase2`) |
|---|---|---|
| Topology triển khai | 1 instance API trực tiếp | Nginx LB + Gatekeeper (`403` cho `/actuator`, `/h2-console`) → `api-1`, `api-2`, `api-3` |
| Trạng thái bảo mật (Rate Limit, Login Attempt, Token Blacklist) | Lưu trong RAM từng JVM (nếu nhân đôi node, ngưỡng login sai bị nhân đôi ~10 lần thay vì 5) | Đồng bộ tập trung qua **Redis** (`RATE_LIMIT_BACKEND=redis`, `LOGIN_ATTEMPT_BACKEND=redis`, `TOKEN_BLACKLIST_BACKEND=redis`, `RATE_LIMIT_TRUST_FORWARDED_FOR=true`) |
| Scheduled Jobs (`ReservationExpiryJob`, `IdempotencyCleanupJob`) | Chưa có | Chỉ bật trên leader `api-1` (`APP_SCHEDULING_ENABLED=true`), tắt trên `api-2..N` để chống chạy trùng |
| Kiểm thử tự động (Unit + Integration + ArchUnit) | ~129 test (Pha 1) | Mở rộng phủ Circuit Breaker, Monitoring, Cache Invalidation, Idempotency, Reservation, RBAC, Token Blacklist, AuthUserCache, ArchUnit 4/4 |

---

## 8. Kết luận & Các hạng mục có thể bổ sung số đo thực nghiệm tiếp theo

### Điểm mạnh đã chứng minh bằng số đo thực tế
1. **Nhảy vọt năng lực tải ở quy mô dữ liệu lớn:** Trên cùng máy Kaggle 4 vCPU, Pha 2 phục vụ dữ liệu lớn hơn **>1,300x** (`166,615` dòng) nhưng vẫn đạt **`198.27 RPS` ở 200 users** (**gấp 6.77x** đỉnh Pha 1) với **`0.00%` lỗi** và **100% pass kiểm toán 8 bảng SQL**.
2. **Tối ưu đọc/tìm kiếm/cache hiệu quả rõ rệt:** Kết hợp `PRODUCT_CACHE_INVALIDATION_MODE=selective` + `FULLTEXT` + `ORDER_SEARCH_MODE=batch` + `AUTH_USER_CACHE_ENABLED=true` nâng `List Hit Rate` từ `4.91%` lên **`97.00%–98.92%`**, giảm **72.1% CPU MySQL**, giảm `p50` tìm kiếm **7.0x** (`14ms → 2ms`) và giữ `p95` mọi endpoint nghiệp vụ ở mức **`4–23 ms`** (60u).
3. **Chịu lỗi và quan sát đạt chuẩn production-ready:** Circuit Breaker giảm lỗi timeout khi Redis treo từ **100% → 13.33%** (RPS tăng **3.58x–4.98x**), cắt **90%** lỗi `500` đâm vào DB khi DB sập; Prometheus vẫn scrape `200 OK` (`46.2ms`) ngay cả khi DB ngừng hoạt động.

### Hạng mục minh bạch chưa có số đo Kaggle trực tiếp (có thể chạy bổ sung nếu cần cho bảo vệ)
- **E9 (1 Instance vs 2 Instances sau Nginx trên Kaggle):** Đã có đầy đủ hạ tầng trong [runner.py](runner.py) (`--instances 2 --compare-instances --verify-rate-limit`), chưa có thư mục kết quả chạy thực tế trên Kaggle.
- **E1–E3 (Hotspot Locking `pessimistic`/`optimistic`/`atomic`, Reservation expiry, Duplicate Idempotency):** Đã có kịch bản và unit test SQLite trên nhánh `origin/feature/task-2-5-locust-experiments`, chưa có số đo thực nghiệm từ Kaggle MySQL.
- **Nút thắt còn lại ở tải rất cao (`>= 200u`):** `POST /api/auth/login` (BCrypt) chiếm phần lớn CPU Java (`214.1%` tại `stress`) và kéo `p95` tổng lên `140ms` (`p95` riêng login `410ms`). Trên production đa node, nút thắt CPU BCrypt này sẽ được giải tỏa trực tiếp bằng việc scale ngang nhiều instance API sau Nginx LB.
