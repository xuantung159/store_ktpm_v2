# Task 2.5 — Kịch bản Locust và thí nghiệm E1, E2, E3

> **Trạng thái số liệu:** các bảng kết quả đo thật (Kaggle CPU) được `kaggle_run.py --experiment all` sinh tự động vào
> `REPORT_TASK_2_5.md` trong thư mục bằng chứng. File này mô tả thiết kế, bất biến và **kỳ vọng theo thiết kế mã nguồn**;
> mục 6 để dán số đo thật sau khi chạy. Chưa có số đo Kaggle nào trong file này.

## 1. Mục tiêu và giả định

Repo không mô tả E1/E2/E3 riêng, nên các thí nghiệm được suy ra từ yêu cầu Task 2.5 và các tính năng Pha 2:

| Thí nghiệm | Tính năng được kiểm chứng | Task |
|---|---|---|
| E1 | Chiến lược trừ kho `pessimistic` / `optimistic` / `atomic` dưới tranh chấp hotspot | 2.1 |
| E2 | Giữ chỗ tồn kho có hạn (`PENDING_PAYMENT`, `mock-pay`, job hết hạn) khi một phần user bỏ thanh toán | 2.2 |
| E3 | `Idempotency-Key` cho `POST /api/orders` khi gửi lặp tuần tự và song song | 2.3 |

Nếu nhóm định nghĩa E1–E3 khác, chỉ cần sửa `plan_runs()` trong `performance/experiments.py`.

## 2. Kịch bản Locust (`performance/locustfile.py`)

Chọn bằng `LOAD_SCENARIO`; kịch bản one-shot thay cho workload có trọng số. Mọi user chờ ở một barrier (gevent) rồi bắn
đồng thời, mỗi user chỉ chạy đúng một lần; Locust tự dừng khi user cuối xong. Mỗi lần gửi được ghi vào JSONL
(`LOAD_SCENARIO_OUTPUT`) gồm status, `order_id`, cờ `Idempotent-Replayed`, mã lỗi, độ trễ.

- **hotspot**: N = 50/100/200 user cùng `POST /api/orders` qty 1 cho một sản phẩm tồn S = 100. Với E2, sau khi tạo đơn
  thành công, một tỉ lệ `LOAD_HOTSPOT_PAY_RATIO` user gọi `POST /api/orders/{id}/mock-pay`, phần còn lại bỏ thanh toán.
- **duplicate**: mỗi user gửi cùng một đơn k ∈ [2, 5] lần với **một** `Idempotency-Key`; 50% user gửi tuần tự, 50% gửi
  song song (k greenlet cùng lúc). `LOAD_DUP_USE_KEY=0` là lượt control (không gửi khóa).
- Hành vi nghiệp vụ hợp lệ (`201`, `409` hết hàng / đang xử lý) không bị tính là lỗi của Locust; `422`, `429`, `5xx`,
  timeout vẫn là lỗi.

## 3. Quy trình mỗi lượt chạy

1. Khởi động API với cấu hình của lượt (các lượt cùng cấu hình dùng chung một tiến trình API; 5 cấu hình tổng cộng).
   Tắt rate limit và DB circuit breaker cho thí nghiệm: 200 user chung một IP, và breaker đếm "slow call" > 2 s có thể
   biến thí nghiệm khóa dòng thành thí nghiệm 503.
2. Tạo sản phẩm mới có đúng S = 100 cùng dòng sổ cái `OPENING_BALANCE` (sổ cái bắt đầu nhất quán).
3. Chạy Locust (`-u N -r N`, 19 lượt: E1 9, E2 6, E3 4).
4. E2: chờ job giải phóng mọi giữ chỗ ACTIVE quá hạn (TTL 20 s, job 1 s).
5. Chạy toàn bộ truy vấn bất biến SQL và đối chiếu client↔DB.

## 4. Bất biến SQL (mỗi truy vấn đếm số vi phạm, pass khi = 0)

| ID | Nội dung | Áp dụng |
|---|---|---|
| S1 | tồn kho không âm | mọi lượt |
| S2 | tổng SL các đơn còn hiệu lực ≤ S (không bán vượt) | mọi lượt |
| S3 | bảo toàn: `S − tồn hiện tại = Σ SL đơn không CANCELLED/EXPIRED` | mọi lượt |
| L1 | sổ cái: `tồn = Σ quantity_change` | mọi lượt |
| L2 | mỗi dòng sổ cái: `after = before + change`, không âm | mọi lượt |
| L3 | mỗi đơn có đúng 1 dòng `SALE` | mọi lượt |
| L4 | `SALE_REVERSAL` đúng 1 lần cho đơn CANCELLED/EXPIRED, 0 lần cho đơn khác (hoàn kho không bị lặp) | mọi lượt |
| O1 | mọi đơn đều có `order_items` | mọi lượt |
| O2 | mỗi user tối đa 1 đơn trên sản phẩm (mỗi user chỉ có 1 đơn logic) | mọi lượt |
| R1 | giữ chỗ ↔ trạng thái đơn (`PENDING_PAYMENT`-ACTIVE, `CONFIRMED`-CONSUMED, `EXPIRED`-RELEASED) | E2 |
| R2 | không còn giữ chỗ ACTIVE đã quá hạn sau khi job chạy | E2 |
| R3 | mỗi đơn có đúng 1 giữ chỗ, số lượng khớp `order_items` | E2 |
| D1 | không còn khóa `PROCESSING` treo | E3 |
| D2 | mỗi khóa COMPLETED trỏ tới đơn tồn tại của cùng user | E3 |
| D3 | hai khóa khác nhau không trỏ cùng một đơn | E3 |
| D4 | mọi đơn của sản phẩm đều có khóa COMPLETED | E3 |

Ngoài SQL còn có đối chiếu client↔DB (C1–C5): không có `5xx/429/422/timeout`, số `order_id` client nhận = số đơn trong DB,
số `201` ≤ S, mọi `201` của cùng một user cùng một `order_id`.
Lượt **control** của E3 (không khóa): O2 và D4 được kỳ vọng **> 0** — chứng minh các truy vấn phát hiện được đơn trùng;
S/L/R vẫn phải pass vì an toàn tồn kho không phụ thuộc idempotency.

Các truy vấn đã được kiểm thử offline trên SQLite (`performance/test_experiments.py`): dữ liệu đúng → pass hết, từng lỗi
chèn thủ công (âm kho, mất cập nhật, hoàn kho đôi, giữ chỗ lệch trạng thái, đơn trùng, khóa trỏ sai) → đúng bất biến tương ứng fail.
Chưa chạy trên MySQL thật trong phiên soạn thảo này (môi trường không có MySQL/Maven Central).

## 5. Kỳ vọng theo thiết kế (giả thuyết cần đối chiếu với số đo)

- **E1, safety:** cả ba chiến lược đều phải giữ S1–S3, L1–L4 ở mọi N (khóa dòng, `@Version`, `UPDATE ... WHERE stock >= ?`).
- **E1, liveness và độ trễ:**
  - `pessimistic` (`SELECT ... FOR UPDATE`): các giao dịch xếp hàng trên một dòng khóa nên bán đủ `min(N, S)`, p95 tăng gần tuyến tính theo N, mỗi giao dịch giữ một kết nối Hikari trong lúc chờ.
  - `optimistic`: đọc không khóa, ghi kèm kiểm tra version, thử lại cả giao dịch tối đa 8 lần (backoff 5 ms, trần 100 ms). Khi nhiều giao dịch tranh cùng một dòng, một số request có thể hết lượt thử và trả `409 "cập nhật cùng lúc"` — nghĩa là **có thể bán thiếu** `min(N, S)` (mất đơn) nhưng không bao giờ bán vượt. Đây là điểm cần quan sát ở N = 100/200.
  - `atomic` (một câu `UPDATE` có điều kiện): khóa dòng chỉ trong thời gian một câu lệnh, kỳ vọng độ trễ thấp nhất và bán đủ `min(N, S)`.
- **E2:** tồn cuối = `S − số đơn đã thanh toán`; số đơn `EXPIRED` = số đơn bỏ thanh toán; hàng chỉ quay lại sau khoảng TTL (20 s) + chu kỳ job (≤ 1 s); lượt 100% thanh toán không có đơn `EXPIRED`. Với N > S, các request thừa bị `409` ngay khi tạo đơn và không giữ chỗ.
- **E3:** số đơn trong DB = số đơn logic thành công (mỗi user tối đa 1 đơn); tồn cuối = `S − số đơn logic` (N ≤ S) hoặc 0 (N > S); các request song song thua cuộc nhận `409 IDEMPOTENCY_IN_PROGRESS` (client phải thử lại), các lần gửi lặp sau khi xong nhận response cũ kèm `Idempotent-Replayed: true`. Lượt control: bản sao bị tính như đơn mới, làm một số user có nhiều đơn và một số user không mua được (mất đơn), dù tồn kho vẫn không âm.

## 6. Kết quả đo thật (điền sau khi chạy trên Kaggle)

Dán nội dung `REPORT_TASK_2_5.md` do runner sinh ra (bảng E1/E2/E3 + phần "Phân tích" tự động) vào đây, rồi bổ sung nhận xét:

- Tỉ lệ pass bất biến SQL: `…/… = …%` (yêu cầu 100%).
- E1: chiến lược nào bán thiếu / chậm nhất ở N = 200? So sánh p95 với kỳ vọng ở mục 5.
- E2: thời gian giải phóng giữ chỗ thực tế so với TTL 20 s.
- E3: số response replay / `409 đang xử lý`, và số đơn control so với số đơn logic.
- Hạn chế: một máy Kaggle 2 vCPU chạy cả Locust, API, MySQL, Redis nên độ trễ tuyệt đối chỉ có giá trị so sánh tương đối giữa các chiến lược.
