-- Execution plan profiling script for MySQL 8.x / 9.x (run via EXPLAIN / EXPLAIN ANALYZE).

-- 1. Product catalog listing (BM01 / BM04): uses idx_products_status_id without filesort
EXPLAIN SELECT id, sku, name, description, price, stock_quantity, status, version, created_at, updated_at
FROM products
WHERE status = 'ACTIVE'
ORDER BY id DESC
LIMIT 20 OFFSET 0;

-- 2. Product keyword search (BM02): filters ACTIVE products first via idx_products_status_id
EXPLAIN SELECT id, sku, name, description, price, stock_quantity, status, version
FROM products
WHERE status = 'ACTIVE'
  AND (LOWER(name) LIKE '%keyboard%' OR LOWER(sku) LIKE '%keyboard%')
ORDER BY id DESC
LIMIT 20 OFFSET 0;

-- 3. Customer order history (BM05): uses idx_orders_user_created_id without filesort
EXPLAIN SELECT id, order_code, user_id, recipient_name, recipient_phone, shipping_address,
               status, total_amount, created_at, updated_at
FROM orders
WHERE user_id = 1
ORDER BY created_at DESC, id DESC
LIMIT 20 OFFSET 0;

-- 4. Customer order history filtered by status: uses idx_orders_user_status_created_id
EXPLAIN SELECT id, order_code, user_id, recipient_name, recipient_phone, shipping_address,
               status, total_amount, created_at, updated_at
FROM orders
WHERE user_id = 1 AND status = 'PENDING'
ORDER BY created_at DESC, id DESC
LIMIT 20 OFFSET 0;

-- 5. Batch order_items fetch (eliminates N+1): uses idx_order_items_order_id_id
EXPLAIN SELECT id, order_id, product_id, product_name, unit_price, quantity
FROM order_items
WHERE order_id IN (1, 2, 3, 4, 5)
ORDER BY order_id ASC, id ASC;

-- 6. Admin order list filtered by status: uses idx_orders_status_created_id
EXPLAIN SELECT id, order_code, user_id, recipient_name, recipient_phone, shipping_address,
               status, total_amount, created_at, updated_at
FROM orders
WHERE status = 'COMPLETED'
ORDER BY created_at DESC, id DESC
LIMIT 20 OFFSET 0;

-- 7. Inventory movement audit history: uses idx_inventory_product_created_id
EXPLAIN SELECT id, product_id, order_id, movement_type, quantity_change, stock_before, stock_after,
               reference_code, note, created_by_user_id, created_at
FROM inventory_movements
WHERE product_id = 1
ORDER BY created_at ASC, id ASC;
