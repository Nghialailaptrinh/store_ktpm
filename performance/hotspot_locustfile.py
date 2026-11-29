"""Phase 2 hotspot Locust workload for Kaggle CPU benchmarking (BM01-BM11)."""

import itertools
import json
import os
import random
import uuid
from pathlib import Path

from locust import HttpUser, between, task


_FIXTURES = json.loads(Path(os.environ["LOAD_FIXTURES_PATH"]).read_text(encoding="utf-8"))
_NEXT_FIXTURE = itertools.count()


class HotspotStoreUser(HttpUser):
    wait_time = between(0.1, 0.5)

    def on_start(self):
        index = next(_NEXT_FIXTURE) % len(_FIXTURES)
        fixture = _FIXTURES[index]
        self.token = fixture["token"]
        self.own_product_id = fixture["product_id"]
        self.hot_product_ids = fixture["public_product_ids"][:5]
        self.all_product_ids = fixture["public_product_ids"]

    def auth_headers(self):
        return {"Authorization": f"Bearer {self.token}"}

    @task(35)
    def bm01_list_products(self):
        self.client.get("/api/products?page=0&size=20", name="BM01 GET /api/products")

    @task(15)
    def bm02_search_products(self):
        kw = random.choice(["Keyboard", "Mouse", "Monitor", "BENCH-00", "Laptop"])
        self.client.get(f"/api/products/search?q={kw}&page=0&size=20", name="BM02 GET /api/products/search")

    @task(25)
    def bm03_bm06_hot_product_detail(self):
        pid = random.choice(self.hot_product_ids)
        self.client.get(f"/api/products/{pid}", name="BM03/BM06 GET /api/products/{hotId}")

    @task(10)
    def bm04_deep_pagination(self):
        page = random.choice([0, 2, 5, 10, 20])
        self.client.get(f"/api/products?page={page}&size=20", name="BM04 GET /api/products?page=N")

    @task(10)
    def bm05_order_history(self):
        self.client.get("/api/orders/me?page=0&size=20", headers=self.auth_headers(),
                        name="BM05 GET /api/orders/me")

    @task(5)
    def bm09_bm10_create_order_idempotent(self):
        headers = self.auth_headers()
        headers["Idempotency-Key"] = f"hs-{uuid.uuid4().hex}"
        body = {
            "recipientName": "Hotspot Buyer",
            "recipientPhone": "0901234567",
            "shippingAddress": "1 Benchmark Ave",
            "items": [{"productId": self.own_product_id, "quantity": 1}],
        }
        with self.client.post("/api/orders", json=body, headers=headers,
                              name="BM09/BM10 POST /api/orders", catch_response=True) as res:
            if res.status_code not in (201, 409):
                res.failure(f"unexpected status {res.status_code}")
            else:
                res.success()
