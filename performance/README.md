# Kaggle CPU Load Test — Phase 2 (Large Dataset + Redis + Circuit Breaker + Prometheus)

Thư mục này chứa bộ kiểm thử tải tái lập trên Kaggle CPU cho `store_ktpm_v2` (đã cập nhật đầy đủ cho Phase 2: Flyway V1–V3, Redis Product Cache, Resilience4j Circuit Breaker, Micrometer/Prometheus metrics và dữ liệu quy mô lớn).

- Minh chứng Phase 1 (baseline commit `941ec24`): [REPORT.md](REPORT.md) và [results/20261021T023505Z](results/20261021T023505Z).
- Báo cáo cập nhật & tối ưu Phase 2 (kèm đo thực nghiệm cục bộ trên dữ liệu lớn): [KAGGLE_LOAD_TEST_V2_REPORT.md](KAGGLE_LOAD_TEST_V2_REPORT.md).
- Báo cáo Task 1.3 (2 instances API sau Nginx Load Balancer, đối chiếu E9 & stateless rate-limit): [REPORT_TASK_1_3_NGINX_LB.md](REPORT_TASK_1_3_NGINX_LB.md).
- Task 2.5 (thí nghiệm E1/E2/E3: hotspot, giữ chỗ, idempotency): [REPORT_TASK_2_5.md](REPORT_TASK_2_5.md) và mục [Task 2.5](#task-25--thí-nghiệm-e1-e2-e3) bên dưới.

## Những cải tiến chính ở Phase 2

1. **Tương thích hoàn toàn với kiến trúc Phase 2**:
   - Tự động kiểm tra toàn bộ migration Flyway từ `src/main/resources/db/migration/V*__*.sql` (`V1`, `V2`, `V3` thay vì hardcode `1,2`).
   - Tự động cài đặt & khởi chạy **Redis Server** (`maxmemory 512mb`, `allkeys-lru`, tắt RDB snapshot) song song với **MySQL 8** (tinh chỉnh `innodb_buffer_pool_size=2G`, `max_connections=300`) và **JVM G1GC + HikariCP** (`max=40`, Tomcat `200` threads).
   - Cập nhật repo URL notebook sang `https://github.com/xuantung159/store_ktpm_v2.git`.
2. **Dữ liệu quy mô lớn (Bulk SQL Seeding — `kaggle_dataset.py`)**:
   - Sinh dữ liệu thương mại điện tử tiếng Việt xác định (deterministic) và nạp theo batch 1.000 dòng trong 1 transaction — toàn vẹn sổ cái tồn kho (`products.stock_quantity == SUM(inventory_movements.quantity_change)`).
   - Các mức quy mô (`LOAD_DATASET_SCALE`):

| Preset | Sản phẩm (`ACTIVE`/`INACTIVE`) | Users lịch sử | Đơn hàng lịch sử | Tổng số dòng (ước tính) |
|---|---:|---:|---:|---:|
| `small` | 1,000 | 200 | 2,000 | ~11,000 |
| `medium` | 10,000 | 1,000 | 15,000 | ~96,000 |
| `large` *(mặc định)* | **20,000** | **2,000** | **30,000** | **~192,000** |
| `xlarge` | **50,000** | **5,000** | **75,000** | **~480,000** |

3. **Workload thực tế hơn & tối ưu tốc độ sinh tải (`locustfile.py`)**:
   - Dùng `FastHttpUser` (giảm ~5x chi phí CPU so với `HttpUser`), kết hợp khởi động song song JWT (`ThreadPoolExecutor`) và pha **warm-up 15 giây** để loại nhiễu JIT/cold-start.
   - Hỗ trợ đồng thời `LOAD_WORKLOAD=phase2` (mặc định) và `LOAD_WORKLOAD=phase1` (đối chiếu ngang với Phase 1):
     - `38%` `GET /api/products` (đa trang: 80% trang đầu 0–4, 20% trang sâu 5–25)
     - `22%` `GET /api/products/{id}` (phân phối Pareto 80/20: 80% top-30 hot catalog, 20% long-tail)
     - `15%` `GET /api/products/search?q=...` (Pareto 80/20 từ khóa tiếng Việt, thương hiệu, SKU, zero-hit)
     - `10%` `GET /api/orders/me` (xác thực JWT + kiểm tra `token_version`)
     - `7%` `POST /api/auth/login` (BCrypt)
     - `3%` `POST /api/orders` (gồm tỉ lệ `LOAD_HOTSPOT_RATIO=0.15` tranh chấp trên nhóm SKU bán chạy)
     - `3%` `PUT /api/cart/items/{id}` → `POST /api/cart/checkout`
     - `2%` `GET /api/orders/me/search?status=PENDING`
4. **Hồ sơ tải đa mức & đối chiếu A/B Redis Cache**:

| Profile (`LOAD_PROFILE`) | Các pha (Users × Giây) | Mục đích |
|---|---|---|
| `phase2` *(mặc định)* | `smoke` 10×60s → `baseline` 30×120s → `main` 60×240s → `high` 120×240s → `stress` 200×180s | Đo đầy đủ tới vùng tải cao/bão hòa |
| `quick` | `smoke` 10×30s → `baseline` 30×60s → `main` 60×120s → `high` 120×120s | Chạy nhanh trong 6 phút |
| `phase1` | `smoke` 5×60s → `baseline` 10×120s → `main` 30×300s → `high` 60×300s | Tái lập đúng lịch Phase 1 |
| `soak` | `smoke` 10×60s → `soak` 60×900s | Kiểm thử ổn định dài hạn (memory/pool leak) |

   - Đặt `LOAD_COMPARE_CACHE=1` để tự động chạy thêm pha `cache_off_main` (`PRODUCT_CACHE_ENABLED=false`) trên **cùng tập dữ liệu lớn** và xuất bảng đối chiếu A/B ngay trong `REPORT.md`.
5. **Thu thập Prometheus, Tài nguyên & Kiểm toán toàn vẹn DB**:
   - Scrape `/actuator/prometheus` trước và sau mỗi pha để tính Redis Cache Hit%, số lượt Eviction, trạng thái Circuit Breaker (`productCache`, `database`), HikariCP và JVM Heap.
   - Ghi nhận Peak RSS MB và CPU% của tiến trình Java API, MySQL, Redis qua `/proc`.
   - Cuối bài đo tự động kiểm toán SQL: không sản phẩm âm kho, 100% `inventory_movements` khớp `stock_after = stock_before + quantity_change`, và khớp tổng sổ cái `products.stock_quantity`.

## Cách chạy trên Kaggle

1. Tạo Kaggle Python Notebook mới (`Accelerator = None`, `Internet = On`).
2. Import `performance/kaggle_load_test.ipynb`.
3. Ở cell 1 nhập commit SHA (hoặc tên nhánh) cần đo.
4. Ở cell 2 chỉnh `LOAD_PROFILE`, `LOAD_DATASET_SCALE`, `LOAD_COMPARE_CACHE` nếu muốn rồi chạy tuần tự 3 cell.
5. Tải file nén `/kaggle/working/single_store_load_results.zip` từ tab Output.

## Kiểm tra offline & benchmark cục bộ

```bash
# Chạy bộ unit test cho dataset seeder, Prometheus parser, Nginx LB và report generator
python3 -m unittest performance.test_report

# Chạy Task 1.3 trên Kaggle (2 instances sau Nginx + so sánh E9 + kiểm chứng rate-limit memory vs redis)
LOAD_PROFILE=quick LOAD_DATASET_SCALE=large \
  python3 performance/kaggle_run.py --instances 2 --compare-instances --verify-rate-limit

# So sánh 2 thư mục kết quả đo riêng biệt (1 instance vs 2 instances) thành file Markdown
python3 performance/report.py \
  --compare-runs performance/results/<run_1_inst> performance/results/<run_2_inst> \
  --output performance/results/E9_COMPARISON.md

# Chạy benchmark cục bộ trên file JAR thật với dữ liệu lớn (không cần Kaggle/Docker)
bash mvnw -B -o -DskipTests package
python3 performance/kaggle_local_benchmark.py \
  --jar target/single-store-service-0.0.1-SNAPSHOT.jar \
  --scale medium \
  --output-json performance/results/kaggle_v2_benchmark.json
```


## Task 2.5 — Thí nghiệm E1, E2, E3

Kịch bản one-shot nằm trong `locustfile.py` (chọn bằng `LOAD_SCENARIO`), runner là `kaggle_run.py --experiment`, logic kế hoạch/SQL bất biến/phân tích nằm trong `experiments.py`.

| Thí nghiệm | Cấu hình API | Tải | Bất biến chính |
|---|---|---|---|
| **E1** hotspot | `INVENTORY_STRATEGY` = pessimistic / optimistic / atomic | N = 50/100/200 user mua 1 SP (S = 100) cùng lúc | không âm kho, không bán vượt, bảo toàn `S - tồn = Σ đơn còn hiệu lực`, sổ cái khớp |
| **E2** giữ chỗ | `RESERVATION_ENABLED=true`, TTL 20s, job 1s | như E1; 100% hoặc 50% user gọi `mock-pay`, còn lại bỏ thanh toán | hoàn kho đúng 1 lần, giữ chỗ ↔ trạng thái đơn, không còn giữ chỗ quá hạn |
| **E3** idempotency | `IDEMPOTENCY_ENABLED=true` | N = 50/100/200 user, mỗi đơn gửi 2–5 lần cùng `Idempotency-Key` (50% tuần tự, 50% song song) + 1 lượt control không khóa | mỗi đơn logic ≤ 1 đơn thật, khóa trỏ đúng đơn, không còn khóa PROCESSING |

Biến môi trường của scenario (xem docstring `locustfile.py`): `LOAD_SCENARIO=hotspot|duplicate`, `LOAD_SCENARIO_USERS`, `LOAD_HOTSPOT_PAY_RATIO`, `LOAD_DUP_MIN/MAX`, `LOAD_DUP_PARALLEL_RATIO`, `LOAD_DUP_USE_KEY`, `LOAD_SCENARIO_OUTPUT` (JSONL từng lần gửi).

Chạy trên Kaggle (session mới, Internet On): import `performance/kaggle_experiments.ipynb`, nhập tên nhánh, chạy tuần tự các cell; hoặc

```bash
python3 performance/kaggle_run.py --experiment all      # hoặc e1 / e2 / e3 / e1,e3
```

Mỗi lượt tạo sản phẩm mới có đúng S = 100 + dòng `OPENING_BALANCE`, chạy Locust, (E2) chờ job giải phóng giữ chỗ, rồi chạy toàn bộ SQL bất biến. Kết quả ghi vào `/kaggle/working/single_store_load/experiments-<timestamp>/`: `REPORT_TASK_2_5.md` (bảng + phân tích sinh tự động từ số đo), `experiments_results.json`, `*_attempts.jsonl`, CSV/HTML của Locust, `api.log`. Runner thoát với mã 1 nếu có bất biến nào không đạt.

```bash
python3 -m unittest performance.test_experiments   # kiểm thử offline SQL bất biến + phân tích (SQLite)
```
