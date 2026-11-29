-- Composite indexes aligned with actual WHERE / ORDER BY clauses to eliminate filesorts and full scans.
CREATE INDEX idx_products_status_id ON products (status, id DESC);
CREATE INDEX idx_products_sku_lower ON products (sku);

CREATE INDEX idx_orders_user_created_id ON orders (user_id, created_at DESC, id DESC);
CREATE INDEX idx_orders_user_status_created_id ON orders (user_id, status, created_at DESC, id DESC);
CREATE INDEX idx_orders_status_created_id ON orders (status, created_at DESC, id DESC);
CREATE INDEX idx_orders_created_id ON orders (created_at DESC, id DESC);

CREATE INDEX idx_order_items_order_id_id ON order_items (order_id, id);

CREATE INDEX idx_inventory_product_created_id ON inventory_movements (product_id, created_at, id);
