-- Task 3.3 / E8: quickly seed 50,000-100,000 demo products to measure search and deep pagination.
-- Requires MySQL 8 (recursive CTE) and the schema with migrations V1-V6. Run with performance/seed_products.py
-- (set @seed_count, then run this file); for a direct run, set it first: SET @seed_count = 100000;
--
-- SKU format: SEED-0000001. Each product has an OPENING_BALANCE row in inventory_movements so inventory invariants
-- (total movement changes match stock quantity) remain valid for the seed data. 10% of products are INACTIVE so the status filter is meaningful.
-- Names and descriptions contain Vietnamese characters with diacritics to test FULLTEXT limitations.
-- Do not rerun this on a seeded schema: duplicate SKUs will cause the statement to fail.

SET @seed_count = COALESCE(@seed_count, 100000);
SET SESSION cte_max_recursion_depth = 1100000;

INSERT INTO products (sku, name, description, price, stock_quantity, status)
WITH RECURSIVE seq (n) AS (
    SELECT 1 UNION ALL SELECT n + 1 FROM seq WHERE n < @seed_count
),
               kinds AS (
                   SELECT n,
                          ELT(1 + MOD(n, 10), 'Laptop', 'Chuột không dây', 'Bàn phím cơ', 'Tai nghe chụp tai', 'Màn hình',
                              'Loa bluetooth', 'Webcam', 'Ổ cứng SSD', 'Router wifi', 'Máy in laser') AS kind,
                          ELT(1 + MOD(n DIV 10, 8), 'Dell', 'Logitech', 'Razer', 'Sony', 'Asus', 'Samsung', 'Corsair',
                              'Kingston') AS brand
                   FROM seq
               )
SELECT CONCAT('SEED-', LPAD(n, 7, '0')),
       CONCAT(kind, ' ', brand, ' M', n),
       CONCAT('Sản phẩm ', kind, ' hãng ', brand, ' chính hãng, bảo hành 12 tháng, mã seed ', n),
       1000 + MOD(n * 7919, 30000000),
       10 + MOD(n, 190),
       IF(MOD(n, 10) = 0, 'INACTIVE', 'ACTIVE')
FROM kinds;

INSERT INTO inventory_movements
(product_id, movement_type, quantity_change, stock_before, stock_after, reference_code, note)
SELECT id, 'OPENING_BALANCE', stock_quantity, 0, stock_quantity, CONCAT('SEED-OPEN-', sku), 'Seed E8'
FROM products
WHERE sku LIKE 'SEED-%';

-- Update statistics so EXPLAIN reflects the actual data size.
ANALYZE TABLE products;