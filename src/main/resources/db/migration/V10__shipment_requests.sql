CREATE TABLE shipment_requests (
    order_id BIGINT NOT NULL PRIMARY KEY,
    FOREIGN KEY (order_id) REFERENCES orders(id) ON DELETE CASCADE
);
