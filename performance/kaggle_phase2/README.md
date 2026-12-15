# Kaggle Load Test — Phase 2 Optimized Suite (`performance/kaggle_phase2`)

Bộ công cụ chạy kiểm thử tải tối ưu cho **Phase 2** trên Kaggle CPU (giữ nguyên bộ file cũ ở `performance/` để đảm bảo tương thích ngược với Phase 1).

## Cấu trúc thư mục

- `config.py`: Chuẩn hóa & validate toàn bộ feature flags Phase 2, tuning MySQL/JVM/Hikari, render cấu hình MySQL (`skip-log-bin`, `innodb_flush_log_at_trx_commit=2`, `innodb_ft_min_token_size=3`) và Nginx LB (chặn `/actuator`, giữ `X-Forwarded-For` & `X-Request-Id`).
- `locustfile.py`: Workload Phase 2 & Phase 1 tối ưu — hỗ trợ `Idempotency-Key`, luồng `mock-pay` khi bật `RESERVATION_ENABLED`, synthetic `X-Forwarded-For` per-user, và an toàn khi chạy multi-process (`--processes N`).
- `runner.py`: Orchestrator Kaggle CPU:
  1. Bật mặc định các tối ưu Phase 2 (`ORDER_SEARCH_MODE=batch`, `AUTH_USER_CACHE_ENABLED=true`, `PRODUCT_CACHE_INVALIDATION_MODE=selective`, `PRODUCT_SEARCH_MODE=fulltext` kèm tự động tạo FULLTEXT + keyset index, `IDEMPOTENCY_ENABLED=true`).
  2. Đồng bộ cụm đa instance với `compose.scale.yaml` (`APP_SCHEDULING_ENABLED` chỉ bật trên `api-1`, tự động dùng Redis cho `RATE_LIMIT_BACKEND` / `LOGIN_ATTEMPT_BACKEND` / `TOKEN_BLACKLIST_BACKEND` khi `--instances > 1`, boot song song `api-2..N`, tắt rate-limit mặc định khi đo tải để tránh 429 giả từ `127.0.0.1` và bật lại khi chạy `--verify-rate-limit`).
  3. Tối ưu tốc độ Kaggle: bỏ qua cài lại gói/JAR nếu đã có (`--reuse-jar`), tự động bật Locust multi-process ở mức tải `>= 100` users, đo CPU/RAM cho cả tiến trình Locust client, và kiểm toán đủ 8 bảng Phase 2 (`inventory_reservations`, `idempotency_keys`).
- `report.py`: Tạo `REPORT.md`, `summary.csv`, `endpoints_summary.csv` — bổ sung bảng cấu hình Phase 2, bộ đếm HTTP `429`/`503`, Redis `INFO stats` (global hit rate + memory), cảnh báo client bottleneck từ Locust, và kết quả kiểm toán 8 bảng.
- `kaggle_load_test.ipynb`: Notebook Kaggle sẵn sàng chạy, expose đầy đủ các cờ cấu hình Phase 2.
- `test_kaggle_phase2.py`: Bộ unit test kiểm chứng config, env builder, MySQL/Nginx renderer, Prometheus/Redis parser, report builder và cấu trúc notebook.

## Chạy nhanh trên Kaggle

Mở `performance/kaggle_phase2/kaggle_load_test.ipynb` trên Kaggle CPU (`Accelerator = None`, `Internet = On`) hoặc chạy trực tiếp từ CLI trong phiên Kaggle:

```bash
python performance/kaggle_phase2/runner.py --instances 1
# So sánh E9 (1 vs 2 instance sau Nginx) + kiểm chứng Stateless Rate Limit:
python performance/kaggle_phase2/runner.py --instances 2 --compare-instances --verify-rate-limit
```

## Chạy unit test ở máy local

```bash
python3 -m unittest performance/kaggle_phase2/test_kaggle_phase2.py -v
```
