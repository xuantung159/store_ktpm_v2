"""Deterministic large-dataset generator and SQL seeder for Single Store load testing.

Generates realistic Vietnamese e-commerce catalog, customers, historical orders,
order items, and consistent inventory movement ledgers (OPENING_BALANCE + SALE)
so load tests exercise realistic pagination, keyword search, Redis cache hit/miss
ratios, index scans, and write-path cache invalidation at scale.
"""

from __future__ import annotations

import random
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone
from pathlib import Path
from typing import Iterable, TextIO


@dataclass(frozen=True)
class DatasetPreset:
    name: str
    products: int
    historical_users: int
    historical_orders: int
    hotspot_products: int
    inactive_ratio: float = 0.05
    default_stock: int = 100_000
    hotspot_stock: int = 500_000


DATASET_PRESETS: dict[str, DatasetPreset] = {
    "tiny": DatasetPreset("tiny", products=100, historical_users=20, historical_orders=100, hotspot_products=5),
    "small": DatasetPreset("small", products=1_000, historical_users=200, historical_orders=2_000, hotspot_products=10),
    "medium": DatasetPreset("medium", products=10_000, historical_users=1_000, historical_orders=15_000, hotspot_products=15),
    "large": DatasetPreset("large", products=20_000, historical_users=2_000, historical_orders=30_000, hotspot_products=20),
    "xlarge": DatasetPreset("xlarge", products=50_000, historical_users=5_000, historical_orders=75_000, hotspot_products=25),
}


CATEGORIES: tuple[tuple[str, str, int, int], ...] = (
    ("KB", "Bàn phím cơ", 450_000, 4_500_000),
    ("MS", "Chuột không dây", 180_000, 2_800_000),
    ("HD", "Tai nghe chống ồn", 350_000, 6_500_000),
    ("MN", "Màn hình gaming", 2_500_000, 18_000_000),
    ("LP", "Laptop văn phòng", 11_000_000, 38_000_000),
    ("CH", "Ghế công thái học", 1_900_000, 12_000_000),
    ("SP", "Loa bluetooth", 320_000, 5_200_000),
    ("WC", "Webcam Full HD", 420_000, 3_600_000),
    ("SD", "Ổ cứng SSD NVMe", 650_000, 7_500_000),
    ("RM", "RAM DDR5", 750_000, 4_800_000),
    ("CG", "Sạc nhanh GaN", 220_000, 1_850_000),
    ("BP", "Ba lô chống sốc", 290_000, 2_200_000),
)

BRANDS: tuple[str, ...] = (
    "Logitech", "Keychron", "Sony", "Dell", "Asus", "MSI",
    "Razer", "Corsair", "Samsung", "Anker", "Ugreen", "LG",
)

ATTRIBUTES: tuple[str, ...] = (
    "Pro", "Ultra", "Air", "Gaming", "Wireless", "RGB",
    "Silent", "Compact", "Studio", "Lite", "Plus", "Max",
)

ORDER_STATUSES: tuple[tuple[str, float], ...] = (
    ("COMPLETED", 0.55),
    ("SHIPPING", 0.15),
    ("CONFIRMED", 0.12),
    ("PENDING", 0.13),
    ("CANCELLED", 0.05),
)

CITIES: tuple[str, ...] = (
    "Hà Nội", "TP. Hồ Chí Minh", "Đà Nẵng", "Hải Phòng", "Cần Thơ", "Bắc Ninh",
)

# Realistic mix of broad category terms, brand/attribute terms, SKU prefixes, and rare/zero-hit terms.
SEARCH_KEYWORDS: tuple[str, ...] = (
    "bàn phím",
    "chuột",
    "tai nghe",
    "màn hình",
    "laptop",
    "ghế",
    "loa",
    "ssd",
    "ram",
    "sạc nhanh",
    "logitech",
    "keychron",
    "sony",
    "asus",
    "gaming",
    "wireless",
    "pro",
    "rgb",
    "HOT-00",
    "KB-0001",
    "khongtontai999",
)


def sql_str(value: str) -> str:
    escaped = value.replace("\\", "\\\\").replace("'", "''")
    return f"'{escaped}'"


def resolve_preset(scale: str) -> DatasetPreset:
    key = (scale or "large").strip().lower()
    if key not in DATASET_PRESETS:
        raise ValueError(f"Unknown dataset scale '{scale}'; expected one of {sorted(DATASET_PRESETS)}")
    return DATASET_PRESETS[key]


def _pick_weighted_status(rng: random.Random) -> str:
    roll = rng.random()
    acc = 0.0
    for status, weight in ORDER_STATUSES:
        acc += weight
        if roll <= acc:
            return status
    return ORDER_STATUSES[0][0]


def _write_batched_inserts(
    stream: TextIO,
    table: str,
    columns: str,
    rows: Iterable[str],
    batch_size: int = 1000,
) -> int:
    buffer: list[str] = []
    count = 0
    for row in rows:
        buffer.append(row)
        count += 1
        if len(buffer) >= batch_size:
            stream.write(f"INSERT INTO {table} ({columns}) VALUES\n")
            stream.write(",\n".join(buffer))
            stream.write(";\n")
            buffer.clear()
    if buffer:
        stream.write(f"INSERT INTO {table} ({columns}) VALUES\n")
        stream.write(",\n".join(buffer))
        stream.write(";\n")
    return count


def generate_seed_sql(
    output_path: Path,
    *,
    preset: DatasetPreset,
    bcrypt_hash: str,
    load_users: int,
    start_user_id: int = 10,
    start_product_id: int = 10,
    start_order_id: int = 10,
    seed: int = 20261212,
    dialect: str = "mysql",
    batch_size: int = 1000,
) -> dict:
    """Write a self-consistent bulk SQL seed file and return manifest metadata.

    Parameters
    ----------
    output_path:
        Destination `.sql` file.
    preset:
        Scale preset controlling catalog, historical user, and order counts.
    bcrypt_hash:
        Valid BCrypt hash generated by the application (reused for seeded users).
    load_users:
        Number of active virtual-user accounts (`load-u00001@example.com` ...) and
        dedicated per-user products (`LOAD-U00001` ...) to pre-create in SQL.
    start_user_id / start_product_id / start_order_id:
        First explicit primary key IDs (must be strictly greater than current MAX(id)).
    dialect:
        `"mysql"` (default for Kaggle MySQL 8) or `"h2"` (for local H2 MySQL-mode testing).
    """
    if load_users < 1:
        raise ValueError("load_users must be >= 1")
    if not bcrypt_hash or not bcrypt_hash.startswith("$2"):
        raise ValueError("bcrypt_hash must be a valid BCrypt hash")

    rng = random.Random(seed)
    base_time = datetime(2026, 6, 1, 0, 0, 0, tzinfo=timezone.utc)

    # 1. Plan user IDs: historical users + virtual load users.
    historical_user_ids = list(range(start_user_id, start_user_id + preset.historical_users))
    load_user_start_id = start_user_id + preset.historical_users
    load_user_specs: list[dict] = []
    for idx in range(load_users):
        uid = load_user_start_id + idx
        email = f"load-u{idx + 1:05d}@example.com"
        load_user_specs.append({"id": uid, "email": email})
    next_user_id = load_user_start_id + load_users

    # 2. Plan products:
    #    - hotspot_products (ACTIVE, high stock, SKU HOT-0001..HOT-XXXX)
    #    - dedicated per-load-user products (ACTIVE, high stock, SKU LOAD-U00001..)
    #    - general catalog products (95% ACTIVE, 5% INACTIVE)
    hotspot_count = min(preset.hotspot_products, max(1, preset.products))
    catalog_count = max(0, preset.products - hotspot_count)

    product_records: list[dict] = []
    current_pid = start_product_id
    hotspot_product_ids: list[int] = []
    dedicated_product_ids: list[int] = []
    active_catalog_ids: list[int] = []

    for i in range(hotspot_count):
        cat_code, cat_name, lo_price, hi_price = CATEGORIES[i % len(CATEGORIES)]
        brand = BRANDS[i % len(BRANDS)]
        attr = ATTRIBUTES[i % len(ATTRIBUTES)]
        price = round(rng.randrange(lo_price, hi_price + 1, 10_000), 2)
        sku = f"HOT-{i + 1:04d}"
        name = f"{cat_name} {brand} {attr} Hot #{i + 1:04d}"
        desc = f"Sản phẩm bán chạy {cat_name.lower()} chính hãng {brand}, bảo hành 24 tháng."
        product_records.append({
            "id": current_pid,
            "sku": sku,
            "name": name,
            "description": desc,
            "price": price,
            "opening_stock": preset.hotspot_stock,
            "stock": preset.hotspot_stock,
            "status": "ACTIVE",
        })
        hotspot_product_ids.append(current_pid)
        active_catalog_ids.append(current_pid)
        current_pid += 1

    for i in range(load_users):
        cat_code, cat_name, lo_price, hi_price = CATEGORIES[i % len(CATEGORIES)]
        brand = BRANDS[(i + 3) % len(BRANDS)]
        price = round(rng.randrange(lo_price, hi_price + 1, 10_000), 2)
        sku = f"LOAD-U{i + 1:05d}"
        name = f"{cat_name} {brand} Tải riêng #{i + 1:05d}"
        desc = f"Sản phẩm tồn kho riêng phục vụ kiểm thử tải cho người dùng ảo #{i + 1}."
        product_records.append({
            "id": current_pid,
            "sku": sku,
            "name": name,
            "description": desc,
            "price": price,
            "opening_stock": preset.default_stock,
            "stock": preset.default_stock,
            "status": "ACTIVE",
        })
        dedicated_product_ids.append(current_pid)
        load_user_specs[i]["product_id"] = current_pid
        current_pid += 1

    for i in range(catalog_count):
        cat_code, cat_name, lo_price, hi_price = CATEGORIES[i % len(CATEGORIES)]
        brand = BRANDS[(i // len(CATEGORIES) + i) % len(BRANDS)]
        attr = ATTRIBUTES[(i // 3) % len(ATTRIBUTES)]
        price = round(rng.randrange(lo_price, hi_price + 1, 10_000), 2)
        sku = f"{cat_code}-{i + 1:06d}"
        name = f"{cat_name} {brand} {attr} {i + 1:05d}"
        desc = f"{cat_name} {brand} phiên bản {attr}, hỗ trợ giao nhanh toàn quốc, mã lô {cat_code}-{i + 1:06d}."
        status = "INACTIVE" if rng.random() < preset.inactive_ratio else "ACTIVE"
        stock = rng.randint(50, 5000) if status == "ACTIVE" else 0
        product_records.append({
            "id": current_pid,
            "sku": sku,
            "name": name,
            "description": desc,
            "price": price,
            "opening_stock": stock,
            "stock": stock,
            "status": status,
        })
        if status == "ACTIVE":
            active_catalog_ids.append(current_pid)
        current_pid += 1

    next_product_id = current_pid
    product_by_id = {p["id"]: p for p in product_records}

    # Build hot-read subset (top 30 popular products: mix of hotspot + non-hotspot catalog items
    # so Pareto 80/20 detail reads realistically exercise both cache hits and write-triggered evictions).
    non_hotspot_active = [pid for pid in active_catalog_ids if pid not in set(hotspot_product_ids)]
    hot_from_hotspot = hotspot_product_ids[: min(10, len(hotspot_product_ids))]
    hot_from_catalog = non_hotspot_active[: max(0, 30 - len(hot_from_hotspot))]
    hot_product_ids = hot_from_hotspot + hot_from_catalog
    hot_set = set(hot_product_ids)
    # Sample long-tail IDs for realistic 80/20 cache miss distribution without huge JSON.
    long_tail_pool = [pid for pid in active_catalog_ids if pid not in hot_set]
    if len(long_tail_pool) > 2000:
        long_tail_sample = rng.sample(long_tail_pool, 2000)
    else:
        long_tail_sample = list(long_tail_pool)

    # 3. Pre-plan historical orders & inventory movements while maintaining exact stock invariants.
    #    Use products with enough stock (hotspot + high-stock active products).
    orderable_ids = [p["id"] for p in product_records if p["status"] == "ACTIVE" and p["stock"] >= 50]
    order_rows: list[str] = []
    order_item_rows: list[str] = []
    sale_movement_rows: list[str] = []

    all_order_user_ids = historical_user_ids + [u["id"] for u in load_user_specs]
    order_count = preset.historical_orders
    current_oid = start_order_id

    for idx in range(order_count):
        # Give load users ~20% of historical orders so GET /api/orders/me returns real paginated history!
        if idx % 5 == 0:
            uid = load_user_specs[(idx // 5) % len(load_user_specs)]["id"]
        else:
            uid = historical_user_ids[idx % len(historical_user_ids)] if historical_user_ids else all_order_user_ids[idx % len(all_order_user_ids)]

        status = _pick_weighted_status(rng)
        created = (base_time + timedelta(minutes=idx * 5)).strftime("%Y-%m-%d %H:%M:%S")
        item_count = 1 if rng.random() < 0.45 else 2
        chosen_pids = rng.sample(orderable_ids, k=min(item_count, len(orderable_ids)))

        total_amount = 0.0
        for pid in chosen_pids:
            prod = product_by_id[pid]
            qty = rng.randint(1, 3)
            if prod["stock"] < qty:
                continue
            unit_price = prod["price"]
            total_amount += unit_price * qty
            order_item_rows.append(
                f"({current_oid},{pid},{sql_str(prod['name'])},{unit_price:.2f},{qty})"
            )
            stock_before = prod["stock"]
            stock_after = stock_before - qty
            prod["stock"] = stock_after
            ref = f"SEED-SALE-{current_oid}-{pid}"
            sale_movement_rows.append(
                f"({pid},{current_oid},'SALE',{-qty},{stock_before},{stock_after},{sql_str(ref)},'Đơn lịch sử seed',{uid},'{created}')"
            )
            if status == "CANCELLED":
                rev_before = prod["stock"]
                rev_after = rev_before + qty
                prod["stock"] = rev_after
                rev_ref = f"SEED-REV-{current_oid}-{pid}"
                sale_movement_rows.append(
                    f"({pid},{current_oid},'SALE_REVERSAL',{qty},{rev_before},{rev_after},{sql_str(rev_ref)},'Hoàn kho đơn hủy seed',{uid},'{created}')"
                )

        order_code = f"ORD-SEED-{idx + 1:07d}"
        city = CITIES[idx % len(CITIES)]
        order_rows.append(
            f"({current_oid},{sql_str(order_code)},{uid},'Khách hàng #{uid}','090{(idx % 9000000) + 1000000}',"
            f"{sql_str(f'{(idx % 200) + 1} Đường số {(idx % 30) + 1}, {city}')},"
            f"'{status}',{total_amount:.2f},'{created}','{created}')"
        )
        current_oid += 1

    next_order_id = current_oid

    # 4. Stream SQL to disk with fast bulk-load pragmas.
    output_path.parent.mkdir(parents=True, exist_ok=True)
    with output_path.open("w", encoding="utf-8") as out:
        if dialect == "mysql":
            out.write("SET NAMES utf8mb4;\n")
            out.write("SET autocommit=0;\n")
            out.write("SET unique_checks=0;\n")
            out.write("SET foreign_key_checks=0;\n")

        user_ts = base_time.strftime("%Y-%m-%d %H:%M:%S")
        user_rows = []
        for idx, uid in enumerate(historical_user_ids):
            email = f"hist-u{idx + 1:05d}@example.com"
            user_rows.append(
                f"({uid},{sql_str(email)},{sql_str(bcrypt_hash)},'Khách lịch sử #{idx + 1}','CUSTOMER','ACTIVE',0,'{user_ts}','{user_ts}')"
            )
        for idx, spec in enumerate(load_user_specs):
            user_rows.append(
                f"({spec['id']},{sql_str(spec['email'])},{sql_str(bcrypt_hash)},'Khách kiểm thử #{idx + 1}','CUSTOMER','ACTIVE',0,'{user_ts}','{user_ts}')"
            )
        inserted_users = _write_batched_inserts(
            out,
            "users",
            "id,email,password_hash,full_name,role,status,token_version,created_at,updated_at",
            user_rows,
            batch_size=batch_size,
        )

        product_sql_rows = [
            f"({p['id']},{sql_str(p['sku'])},{sql_str(p['name'])},{sql_str(p['description'])},"
            f"{p['price']:.2f},{p['stock']},'{p['status']}',0,'{user_ts}','{user_ts}')"
            for p in product_records
        ]
        inserted_products = _write_batched_inserts(
            out,
            "products",
            "id,sku,name,description,price,stock_quantity,status,version,created_at,updated_at",
            product_sql_rows,
            batch_size=batch_size,
        )

        inserted_orders = _write_batched_inserts(
            out,
            "orders",
            "id,order_code,user_id,recipient_name,recipient_phone,shipping_address,status,total_amount,created_at,updated_at",
            order_rows,
            batch_size=batch_size,
        )

        inserted_order_items = _write_batched_inserts(
            out,
            "order_items",
            "order_id,product_id,product_name,unit_price,quantity",
            order_item_rows,
            batch_size=batch_size,
        )

        opening_movement_rows = [
            f"({p['id']},NULL,'OPENING_BALANCE',{p['opening_stock']},0,{p['opening_stock']},"
            f"{sql_str('SEED-OPEN-' + p['sku'])},'Tồn kho đầu kỳ seed',NULL,'{user_ts}')"
            for p in product_records
            if p["opening_stock"] > 0
        ]
        inserted_openings = _write_batched_inserts(
            out,
            "inventory_movements",
            "product_id,order_id,movement_type,quantity_change,stock_before,stock_after,reference_code,note,created_by_user_id,created_at",
            opening_movement_rows,
            batch_size=batch_size,
        )
        inserted_sales = _write_batched_inserts(
            out,
            "inventory_movements",
            "product_id,order_id,movement_type,quantity_change,stock_before,stock_after,reference_code,note,created_by_user_id,created_at",
            sale_movement_rows,
            batch_size=batch_size,
        )

        if dialect == "mysql":
            out.write(f"ALTER TABLE users AUTO_INCREMENT = {next_user_id};\n")
            out.write(f"ALTER TABLE products AUTO_INCREMENT = {next_product_id};\n")
            out.write(f"ALTER TABLE orders AUTO_INCREMENT = {next_order_id};\n")
            out.write("COMMIT;\n")
            out.write("SET foreign_key_checks=1;\n")
            out.write("SET unique_checks=1;\n")
            out.write("SET autocommit=1;\n")
        elif dialect == "h2":
            out.write(f"ALTER TABLE users ALTER COLUMN id RESTART WITH {next_user_id};\n")
            out.write(f"ALTER TABLE products ALTER COLUMN id RESTART WITH {next_product_id};\n")
            out.write(f"ALTER TABLE orders ALTER COLUMN id RESTART WITH {next_order_id};\n")
            # Mirror V1__initial_schema.sql secondary indexes (Hibernate ddl-auto doesn't create them in H2).
            out.write("CREATE INDEX IF NOT EXISTS idx_products_status_created_at ON products (status, created_at);\n")
            out.write("CREATE INDEX IF NOT EXISTS idx_products_name ON products (name);\n")
            out.write("CREATE INDEX IF NOT EXISTS idx_orders_user_created_at ON orders (user_id, created_at);\n")
            out.write("CREATE INDEX IF NOT EXISTS idx_orders_status_created_at ON orders (status, created_at);\n")
            out.write("CREATE INDEX IF NOT EXISTS idx_order_items_order ON order_items (order_id);\n")
            out.write("CREATE INDEX IF NOT EXISTS idx_order_items_product ON order_items (product_id);\n")
            out.write("CREATE INDEX IF NOT EXISTS idx_inventory_product_time ON inventory_movements (product_id, created_at);\n")

    return {
        "preset": preset.name,
        "seed": seed,
        "dialect": dialect,
        "sql_bytes": output_path.stat().st_size,
        "inserted_rows": {
            "users": inserted_users,
            "products": inserted_products,
            "active_products": len(active_catalog_ids) + len(dedicated_product_ids),
            "inactive_products": inserted_products - (len(active_catalog_ids) + len(dedicated_product_ids)),
            "orders": inserted_orders,
            "order_items": inserted_order_items,
            "inventory_movements": inserted_openings + inserted_sales,
            "total": (
                inserted_users
                + inserted_products
                + inserted_orders
                + inserted_order_items
                + inserted_openings
                + inserted_sales
            ),
        },
        "load_users": load_user_specs,
        "hotspot_product_ids": hotspot_product_ids,
        "hot_product_ids": hot_product_ids,
        "long_tail_product_ids": long_tail_sample,
        "search_keywords": list(SEARCH_KEYWORDS),
        "max_catalog_page": max(1, (len(active_catalog_ids) // 20) - 1),
    }
