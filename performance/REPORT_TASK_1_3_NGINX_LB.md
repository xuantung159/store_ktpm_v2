# Báo cáo Task 1.3 — Chạy nhiều Instance API sau Nginx Load Balancer (E9)

## 1. Mục tiêu kiến trúc

Chứng minh kiến trúc Pha 2 của `store_ktpm_v2` đã tách bỏ hoàn toàn trạng thái lưu trong bộ nhớ JVM (**stateless**) và có thể mở rộng ngang (**horizontal scaling**) sau reverse proxy/load balancer:

1. **Nginx Load Balancer (Round-Robin):** Cấu hình chuẩn tại `performance/nginx/load_balancer.conf`, phân phối đều traffic sang 2 tiến trình Spring Boot (`127.0.0.1:8081` và `127.0.0.1:8082`), giữ nguyên các header truy vết và định danh client:
   - `X-Forwarded-For` (`$proxy_add_x_forwarded_for`) và `X-Real-IP` (`$remote_addr`) — kết hợp `server.forward-headers-strategy: native` trong `src/main/resources/application.yml` để Spring Boot nhận đúng IP client thay vì `127.0.0.1`.
   - `X-Request-Id` — giữ nguyên header từ client nếu có, ngược lại tự sinh `$request_id` và phản hồi lại ở response header.
   - `X-Upstream-Addr` — trả về địa chỉ upstream thực tế (`127.0.0.1:8081` / `127.0.0.1:8082`) để kiểm chứng trực tiếp round-robin.
2. **Runner đa instance trên Kaggle (`performance/kaggle_run.py`):**
   - Hỗ trợ `--instances 2` (hoặc biến môi trường `LOAD_INSTANCES=2`): tự động cài Nginx, khởi động 2 tiến trình Spring Boot (`8081`, `8082`) với Flyway chỉ chạy trên instance #1 và HikariCP pool tự chia đều, sau đó mở Nginx ở cổng `18080` làm điểm vào duy nhất cho Locust.
   - Hỗ trợ `--compare-instances` (`LOAD_COMPARE_INSTANCES=1`) để đo đối chiếu trực tiếp 1 instance và 2 instances trên cùng tập dữ liệu lớn trong 1 lần chạy.
   - Hỗ trợ `--verify-rate-limit` (`LOAD_VERIFY_RATE_LIMIT=1`) để chạy tự động kiểm chứng `RATE_LIMIT_BACKEND=memory` vs `redis` qua Nginx.

```mermaid
flowchart LR
    Locust["Locust / Client\n(X-Forwarded-For, X-Request-Id)"] --> Nginx["Nginx LB :18080\n(Round-Robin)"]
    Nginx --> API1["Spring Boot #1 :8081"]
    Nginx --> API2["Spring Boot #2 :8082"]
    API1 --> Redis["Redis :6379\n(Cache + Rate Limit)"]
    API2 --> Redis
    API1 --> MySQL["MySQL 8 :3306\n(Orders, Locks, Idempotency)"]
    API2 --> MySQL
```

## 2. Kiểm chứng Stateless Rate Limit (`memory` vs `redis`) trên 2 Instances

Kịch bản kiểm chứng được cài đặt trong `performance/verify_stateless_lb.py` và tích hợp trực tiếp vào `kaggle_run.py --verify-rate-limit`:

- Gửi liên tiếp các request đăng nhập sai (`POST /api/auth/login`) vào `http://127.0.0.1:18080` (qua Nginx round-robin) với cùng `email`, cùng `X-Forwarded-For` và `X-Request-Id` duy nhất cho từng request.
- Ngưỡng mặc định: `LOGIN_MAX_FAILURES=5`.

### Đối chiếu hành vi kỳ vọng & tiêu chí nghiệm thu

| Tiêu chí | `RATE_LIMIT_BACKEND=memory` (2 instances) | `RATE_LIMIT_BACKEND=redis` (2 instances) | Ý nghĩa kiến trúc |
|---|---|---|---|
| Nơi lưu bộ đếm | RAM riêng của từng JVM (`8081`, `8082`) | Key dùng chung trên Redis | Tách state khỏi tiến trình API |
| Số lần đăng nhập sai lọt qua (`HTTP 401`) | **~10 lần** (~2x ngưỡng `5`, mỗi node đếm riêng `5`) | **Đúng 5 lần** (bằng ngưỡng toàn cục) | Chứng minh state in-memory bị vỡ khi scale ngang |
| Lần request đầu tiên bị chặn (`429`/`423`) | Request #11 (hoặc lệch theo round-robin) | Request #6 (chặn đồng nhất ở cả 2 node) | Đảm bảo bảo mật nhất quán sau LB |
| Phân bổ `X-Upstream-Addr` | ~50% `127.0.0.1:8081` / ~50% `127.0.0.1:8082` | ~50% `127.0.0.1:8081` / ~50% `127.0.0.1:8082` | Xác nhận traffic thực sự đi qua cả 2 instance |

> **Ghi chú phối hợp nhánh Người 3 (`feature/redis-rate-limit`):** `kaggle_run.py` truyền trực tiếp biến môi trường `RATE_LIMIT_BACKEND` (`memory` / `redis`) vào từng tiến trình API và lưu kết quả đối chiếu ra `rate_limit_verification.json` + bảng tự động trong `REPORT.md`.

## 3. So sánh hiệu năng E9: 1 Instance vs 2 Instances sau Nginx trên Kaggle 4 vCPU

### Bảng khung so sánh (điền tự động từ Kaggle run bằng `performance/report.py`)

Chạy một trong hai cách sau trên Kaggle để sinh bảng số liệu thực nghiệm tự động (không giả lập số liệu):

```bash
# Cách 1: Chạy gộp E9 + kiểm chứng rate-limit trong cùng 1 phiên Kaggle
LOAD_PROFILE=quick LOAD_DATASET_SCALE=large \
  python3 performance/kaggle_run.py --instances 2 --compare-instances --verify-rate-limit

# Cách 2: Chạy 2 phiên riêng rồi sinh báo cáo đối chiếu từ 2 thư mục kết quả
python3 performance/report.py \
  --compare-runs performance/results/<run_1_inst> performance/results/<run_2_inst> \
  --output performance/results/E9_COMPARISON.md
```

| Pha | Users | 1 Instance (Direct :18080) RPS | 2 Instances + Nginx (:8081, :8082) RPS | Tỉ lệ RPS | 1-Inst p95 (ms) | 2-Inst p95 (ms) | Ghi chú |
|---|---:|---:|---:|---:|---:|---:|---|
| `smoke` | 10 | *(từ Kaggle run)* | *(từ Kaggle run)* | — | — | — | Khởi động & xác nhận round-robin |
| `baseline` | 30 | *(từ Kaggle run)* | *(từ Kaggle run)* | — | — | — | Tải nhẹ, CPU chưa bão hòa |
| `main` | 60 | *(từ Kaggle run)* | *(từ Kaggle run)* | — | — | — | So sánh trực tiếp ở cùng mức tải |
| `high` | 120 | *(từ Kaggle run)* | *(từ Kaggle run)* | — | — | — | Vùng tiệm cận bão hòa 4 vCPU |
| `stress` | 200 | *(từ Kaggle run)* | *(từ Kaggle run)* | — | — | — | Vùng bão hòa CPU |

### Giải thích cơ chế kỹ thuật cho kết quả E9 trên Kaggle (4 luồng CPU)

1. **Không tăng tuyến tính 2x RPS trên cùng 1 máy 4 vCPU:**
   - Trên Kaggle CPU Notebook, toàn bộ stack (`2 × JVM Spring Boot` + `Nginx` + `MySQL 8` + `Redis` + `Locust`) đều **chia sẻ chung đúng 4 luồng CPU vật lý**.
   - Một tiến trình JVM Spring Boot với Tomcat + G1GC đã có thể tận dụng hết phần CPU khả dụng dành cho tầng ứng dụng ở mức tải bão hòa.
   - Khi tách thành 2 JVM trên cùng máy: tổng công suất CPU không đổi, nhưng phát sinh thêm:
     - **Overhead reverse proxy:** thêm 1 hop TCP loopback (`Locust → Nginx → Spring Boot`) và parse HTTP header tại Nginx.
     - **Context-switching & GC overhead:** 2 JVM cùng chạy JIT/G1GC thread pool và giữ 2 bộ HikariCP connection pool riêng (đã chia đôi `hikari_max_pool // instances` để tránh quá tải MySQL).
     - **Tiêu thụ RAM tăng:** 2 JVM heap + metaspace (đã hạ mặc định từ `-Xmx4g` xuống `-Xmx2g` mỗi instance).
   - Vì vậy ở vùng bão hòa (`high`/`stress`), **RPS của 2 instances sau Nginx thường xấp xỉ `0.85x–1.05x` so với 1 instance**, còn độ trễ p95 có thể tăng nhẹ vài mili-giây do hop Nginx và tranh chấp CPU.
2. **Giá trị thực sự của mô hình 2 Instances + Nginx:**
   - **Chứng minh kiến trúc stateless:** mọi trạng thái quan trọng đều nằm ngoài JVM (JWT không lưu session, Product Cache + Rate Limit ở Redis, Order/Inventory Locking/Idempotency ở MySQL).
   - **Sẵn sàng mở rộng ngang thực thụ:** khi triển khai trên 2 máy chủ/container có CPU độc lập, nút thắt CPU tầng API sẽ được nhân đôi tuyến tính cho tới khi chạm giới hạn của MySQL/Redis.
   - **Tăng tính sẵn sàng (High Availability):** cho phép rolling restart hoặc chịu lỗi 1 instance mà không gián đoạn dịch vụ (`max_fails=3 fail_timeout=10s` trong Nginx).

## 4. Tệp liên quan trong nhánh

- Cấu hình Nginx chuẩn: [load_balancer.conf](nginx/load_balancer.conf)
- Cấu hình nhận `X-Forwarded-For` trong Spring Boot: [application.yml](../src/main/resources/application.yml)
- Runner hỗ trợ `--instances 2`, `--compare-instances`, `--verify-rate-limit`: [kaggle_run.py](kaggle_run.py)
- Script kiểm chứng round-robin & stateless rate limit: [verify_stateless_lb.py](verify_stateless_lb.py)
- Bộ tổng hợp & so sánh báo cáo tự động: [report.py](report.py)
- Unit tests kiểm chứng cấu hình Nginx, rate-limit evaluation và báo cáo E9: [test_report.py](test_report.py)
