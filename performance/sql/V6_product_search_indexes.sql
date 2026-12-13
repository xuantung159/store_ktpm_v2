-- Task 3.3: FULLTEXT search and pagination on large datasets.
-- The two ALTER statements are separate: InnoDB's first FULLTEXT index automatically adds the hidden FTS_DOC_ID column and rebuilds the table.

-- When PRODUCT_SEARCH_MODE=fulltext: MATCH(name, description) AGAINST (... IN BOOLEAN MODE).
ALTER TABLE products ADD FULLTEXT INDEX ft_products_name_description (name, description);

-- The ACTIVE list is sorted by descending id and keyset pagination (id < ?) uses this index directly.
ALTER TABLE products ADD INDEX idx_products_status_id (status, id);