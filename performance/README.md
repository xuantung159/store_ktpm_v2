# Kaggle CPU — baseline của repository nhóm

Đã có [báo cáo nghiệm thu](REPORT.md) và [minh chứng Kaggle 21/10/2026](results/20261021T023505Z)
cho commit `941ec24`. Đã đối chiếu ZIP/metadata/CSV/HTML/log. Không copy CSV/report
của sales-service hay single-store-service rồi đổi tên: kết quả phải đúng commit store_ktpm.
Bộ runner/workload/report được tái sử dụng và điều chỉnh từ performance của
sales-service: database single_store_team, sáu bảng lõi, Flyway V1–V3 (V4–V6 when present), JAR single-store,
API sản phẩm/đơn và admin bootstrap của repository nhóm.

## Thực hiện

1. Chạy Maven verify và CI trước. Commit/push hoặc merge phiên bản cần đo, kiểm
   tra commit đó có performance/kaggle_run.py. Không benchmark code chưa commit.
2. Tạo Kaggle Python Notebook, Accelerator=None (CPU), bật Internet. Import
   `kaggle_load_test.ipynb`. Nhập SHA commit của phiên bản cần đo ở cell đầu.
3. Chạy clone/checkout, rồi runner. Để chạy đủ bốn pha, không đặt LOAD_SMOKE_ONLY.
   Nếu chỉ thử khả thi, đặt LOAD_SMOKE_ONLY=1; sau đó dùng session Kaggle mới cho
   lượt đo đầy đủ. Không chạy lại runner trên schema đã có dữ liệu.
4. Cài MySQL 8, Java 21 và Locust có thể mất vài phút. Nếu apt/pip/Internet bị
   chặn, giữ log lỗi; không đổi sang H2 rồi tuyên bố đã đo MySQL.
5. Tải ZIP ở `/kaggle/working/single_store_load_results.zip` từ Output.
   Review metadata, REPORT.md, summary.csv, *_stats.csv, *_failures.csv,
   *_exceptions.csv, *_stats_history.csv, *_report.html và api.log.

Runner chỉ cho chạy Linux/root trong /kaggle/working; MySQL/API nằm trong chính
session đó, không kết nối MySQL trên máy cá nhân. Không cần Docker trong Kaggle.
MySQL dùng schema mới; Flyway tạo tối thiểu V1–V3 và Hibernate validate. Credential ngẫu
nhiên chỉ dùng trong phiên; không xuất fixture có JWT/password vào minh chứng.
Runner cài và khởi động Redis trong mọi lượt đo, kể cả khi các tính năng Redis đang tắt.
Runner build JAR với test skip để không trộn thời gian JUnit vào phép đo;
đây KHÔNG phải bằng chứng các test Java đã pass.

## Kịch bản

| Pha | Người dùng ảo | Thời gian |
|---|---:|---:|
| smoke | 5 | 60 giây |
| baseline | 10 | 120 giây |
| main | 30 | 300 giây |
| high | 60 | 300 giây, không tiếp tục khi main lỗi |

Mỗi user đợi ngẫu nhiên 1–3 giây giữa tác vụ, tăng tải 5 user/giây.
Trọng số: 60% danh sách sản phẩm, 15% detail, 10% login, 10% đơn của tôi, 5% tạo đơn.
Chuẩn bị tài khoản/sản phẩm riêng trước từng pha, không tính request chuẩn bị.
Không dùng tải ghi liên tục không nghỉ để suy ra kết quả tương đương kịch bản này.

## Giới hạn và tiêu chí nghiệm thu

- API, MySQL và Locust chia sẻ CPU/RAM Kaggle, gọi localhost, không đo mạng WAN.
- Mỗi user có sản phẩm riêng: đây là workload tổng hợp, không đo hotspot nhiều
  người tranh cùng SKU; kiểm thử cạnh tranh riêng không thay cho bài tải này.
- Dữ liệu tăng giữa các pha; so sánh RPS/p95/p99 chịu ảnh hưởng warm-up và DB lớn dần.
- Chưa có SLO chính thức; không suy ra đáp ứng production chỉ từ 0 failed request.
- Báo cáo sinh kết luận số học từ CSV và quét mẫu log. Đọc log/HTML thực tế trước
  nghiệm thu; 0 dòng ERROR theo regex không chứng minh tuyệt đối không có lỗi.
- Muốn tuyên bố chạy đủ bốn pha, phải có đủ bốn dòng và log/CSV tương ứng.

## Kiểm tra offline

```powershell
python -m unittest performance.test_report
```

Đây chỉ là test converter với fixture, không phát sinh số liệu hiệu năng thật.
Locust CSV: https://docs.locust.io/en/2.32.1/retrieving-stats.html.
Kaggle notebook: https://www.kaggle.com/docs/notebooks.

## Task 3.6 workloads and experiment runs

The Kaggle notebook accepts optional runner arguments after checkout. For each case, use a fresh Kaggle session because the runner intentionally refuses a database that already has tables. The benchmark commit must be pushed and the Git checkout clean.

Workloads available in `performance/locustfile.py`:

| Scenario | Workload |
|---|---|
| `mixed` | Product list/detail, successful login, own-order list, and order writes. `--order-write-percent` sets order writes to 0%, 5%, or 20%. |
| `saturation` | Mixed workload with 0-0.2 second waits; increases by 10 users every 60 seconds through 200 by default. |
| `orders_heavy` | Each virtual user is seeded with 50-200 orders and repeatedly requests their order list. |
| `search` | Seeds 50,000-100,000 products; requests first page, a deep OFFSET page, and a keyset page after the deep cursor. |
| `login_attack` | Repeats wrong-password logins and records the response-code counts for 401, 423, and 429. |

Examples to enter in the notebook's runner-arguments prompt:

```text
--experiment-id E4 --scenario mixed --order-write-percent 5 --product-cache-enabled true --product-cache-invalidation-mode full
--experiment-id E4b --scenario saturation --order-write-percent 20 --product-cache-enabled true --product-cache-invalidation-mode selective
--experiment-id E5 --scenario orders_heavy --orders-per-user 100 --order-search-mode batch
--experiment-id E6 --scenario mixed --auth-user-cache-enabled true
--experiment-id E7 --scenario login_attack --rate-limit-enabled true --rate-limit-backend redis
--experiment-id E8 --scenario search --product-count 100000 --product-search-mode fulltext
```

For the full matrix, repeat E4/E4b with order-write shares 0%, 5%, and 20%; compare cache disabled, `full` invalidation, and `selective` invalidation using both `mixed` and `saturation`. For E5 compare `n_plus_one` and `batch`; for E6 compare auth cache off/on; for E7 compare memory/Redis with rate limiting explicitly enabled; for E8 compare `like`/`fulltext` at 50,000 and 100,000 products. Label each run with its E number. The order-list and auth-cache runs use the prepared user fixtures, so setup traffic is outside the Locust measurement.

Run each configuration three times in fresh Kaggle sessions, then combine the run directories. For example:

```text
python performance/compare_runs.py --runs /kaggle/working/single_store_load/<run-1> /kaggle/working/single_store_load/<run-2> /kaggle/working/single_store_load/<run-3> --output /kaggle/working/E4-E8-comparison.md
```

The comparison keeps individual results and adds median plus min-max for RPS, p95, and p99 when matching runs are supplied. Each scenario run also records MySQL `Com_select` and `Questions` deltas per Locust request. Use `performance/sql/e5_explain_order_search.sql` and `performance/sql/E8_explain_product_search.sql` against the matching Kaggle database to capture EXPLAIN output. `fulltext` requires migration V6 in the checked-out commit. The login workload measures one API process; proving the two-instance memory-versus-Redis behavior still requires the Nginx runner from Task 1.3. These scripts prepare and record experiments but do not claim Kaggle measurements until the notebook has actually run.
