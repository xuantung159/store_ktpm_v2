--- Task 3.3 / E8: EXPLAIN before/after for product search across 50,000-100,000 rows.
-- Run using the mysql client on the Kaggle MySQL instance after seeding (performance/seed_products.py).
-- Paste the type, key, rows, and Extra columns from each EXPLAIN into the report; do not guess the results.
-- EXPLAIN ANALYZE (MySQL 8.0.18+) provides additional real execution time for each step.

SHOW INDEX FROM products;

SHOW VARIABLES LIKE 'innodb_ft_min_token_size';   -- default 3: shorter words are not indexed
SHOW VARIABLES LIKE 'innodb_ft_enable_stopword';
SELECT value AS default_stopword FROM INFORMATION_SCHEMA.INNODB_FT_DEFAULT_STOPWORD;
SHOW VARIABLES LIKE 'collation_database';

-- =====================================================================================
-- A. Search by keyword, FIRST PAGE
-- =====================================================================================

-- BEFORE (LIKE mode): full table scan because '%keyword%' cannot use an index.
EXPLAIN SELECT p.id FROM products p
        WHERE p.status = 'ACTIVE' AND (LOWER(p.name) LIKE LOWER('%laptop%') OR LOWER(p.sku) LIKE LOWER('%laptop%'))
        ORDER BY p.id DESC LIMIT 20 OFFSET 0;
EXPLAIN SELECT COUNT(*) FROM products p
        WHERE p.status = 'ACTIVE' AND (LOWER(p.name) LIKE LOWER('%laptop%') OR LOWER(p.sku) LIKE LOWER('%laptop%'));

-- AFTER (FULLTEXT mode): access through a FULLTEXT index (type = fulltext).
EXPLAIN SELECT p.id FROM products p
        WHERE p.status = 'ACTIVE' AND MATCH(p.name, p.description) AGAINST ('+laptop* +dell*' IN BOOLEAN MODE)
        ORDER BY p.id DESC LIMIT 20 OFFSET 0;
EXPLAIN SELECT COUNT(*) FROM products p
        WHERE p.status = 'ACTIVE' AND MATCH(p.name, p.description) AGAINST ('+laptop* +dell*' IN BOOLEAN MODE);

-- =====================================================================================
-- B. List all rows (no keyword): deep OFFSET and keyset
-- =====================================================================================

-- BEFORE: a deep OFFSET must read and skip 99,980 rows (replace with an offset near the end of your table).
EXPLAIN SELECT p.id FROM products p WHERE p.status = 'ACTIVE' ORDER BY p.id DESC LIMIT 20 OFFSET 90000;

-- AFTER: keyset goes directly to the position through idx_products_status_id (replace 10000 with the ID of the last item on the previous page).
EXPLAIN SELECT p.id FROM products p WHERE p.status = 'ACTIVE' AND p.id < 10000 ORDER BY p.id DESC LIMIT 20;

-- =====================================================================================
-- C. Search by keyword, DEEP PAGE
-- =====================================================================================

EXPLAIN SELECT p.id FROM products p
        WHERE p.status = 'ACTIVE' AND MATCH(p.name, p.description) AGAINST ('+laptop*' IN BOOLEAN MODE)
        ORDER BY p.id DESC LIMIT 20 OFFSET 5000;

EXPLAIN SELECT p.id FROM products p
        WHERE p.status = 'ACTIVE' AND MATCH(p.name, p.description) AGAINST ('+laptop*' IN BOOLEAN MODE)
   AND p.id < 10000
        ORDER BY p.id DESC LIMIT 20;

-- =====================================================================================
-- D. FULLTEXT behavior smoke test (record the actual results in the report's "limitations" section)
-- =====================================================================================

SELECT COUNT(*) AS laptop_prefix FROM products WHERE MATCH(name, description) AGAINST ('+lap*' IN BOOLEAN MODE);
SELECT COUNT(*) AS substring_top  FROM products WHERE MATCH(name, description) AGAINST ('+top*' IN BOOLEAN MODE);

SELECT COUNT(*) AS khong_dau FROM products WHERE MATCH(name, description) AGAINST ('+ban* +phim*' IN BOOLEAN MODE);
SELECT COUNT(*) AS co_dau    FROM products WHERE MATCH(name, description) AGAINST ('+bàn* +phím*' IN BOOLEAN MODE);

SELECT COUNT(*) AS tu_ngan FROM products WHERE MATCH(name, description) AGAINST ('+ổ*' IN BOOLEAN MODE);
SELECT COUNT(*) AS like_o_cung FROM products WHERE LOWER(name) LIKE LOWER('%ổ cứng%');