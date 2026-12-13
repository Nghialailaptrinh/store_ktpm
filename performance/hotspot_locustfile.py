"""Phase 2 Kaggle CPU Locust workloads K01-K10 (F05 Before/After Comparative Suite).

Supports:
  - K01: Catalog (`GET /api/products?page=0&size=20`)
  - K02: Product search (`GET /api/products/search?q=<kw>&page=0&size=20`)
  - K03: Product detail (`GET /api/products/{id}`)
  - K04: Deep pagination (`GET /api/products?page=50&size=20`)
  - K05: Order history (`GET /api/orders/me?page=0&size=20`)
  - K06: Concurrent checkout (`POST /api/orders` with ample per-user stock)
  - K07: Hot-product contention (`POST /api/orders` competing on stock=50; separates 201 business success from 409 out-of-stock rejection)
  - K08: Idempotency replay (`POST /api/orders` replaying a committed Idempotency-Key)
  - K09: Mixed read/write (35% catalog, 15% search, 25% detail, 10% deep page, 10% order history, 5% checkout)
  - K10_COLD / K10_WARM: Catalog + hot product detail read mix for cold-cache vs warm-cache comparison
"""

import itertools
import json
import os
from pathlib import Path
import random
import uuid

from locust import HttpUser, between, events, task


def _load_fixtures() -> list[dict]:
    path_str = os.environ.get("LOAD_FIXTURES_PATH", "").strip()
    if not path_str:
        return []
    return json.loads(Path(path_str).read_text(encoding="utf-8"))


_FIXTURES = _load_fixtures()
_NEXT_FIXTURE = itertools.count()
_WORKLOAD_ID = os.environ.get("KAGGLE_WORKLOAD_ID", "K09").strip().upper()
_THINK_MIN = float(os.environ.get("KAGGLE_THINK_MIN_SEC", "0.05"))
_THINK_MAX = float(os.environ.get("KAGGLE_THINK_MAX_SEC", "0.20"))


class HotspotStoreUser(HttpUser):
    wait_time = between(_THINK_MIN, _THINK_MAX)

    def on_start(self):
        if not _FIXTURES:
            raise RuntimeError("LOAD_FIXTURES_PATH contains no prepared user fixtures")
        index = next(_NEXT_FIXTURE) % len(_FIXTURES)
        fixture = _FIXTURES[index]
        self.token = fixture["token"]
        self.own_product_id = fixture["product_id"]
        self.hot_product_id = fixture.get("hot_product_id") or fixture["public_product_ids"][0]
        self.replay_idempotency_key = fixture.get("replay_idempotency_key") or f"replay-fixed-{index}"
        self.replay_product_id = fixture.get("replay_product_id") or self.own_product_id
        self.hot_product_ids = fixture["public_product_ids"][:10]
        self.all_product_ids = fixture["public_product_ids"]
        self.max_deep_page = int(fixture.get("deep_page_index", 50))

    def auth_headers(self) -> dict[str, str]:
        return {"Authorization": f"Bearer {self.token}"}

    @task
    def dispatch_workload(self):
        wid = _WORKLOAD_ID
        if wid == "K01":
            self._k01_catalog()
        elif wid == "K02":
            self._k02_search()
        elif wid == "K03":
            self._k03_product_detail()
        elif wid == "K04":
            self._k04_deep_pagination()
        elif wid == "K05":
            self._k05_order_history()
        elif wid == "K06":
            self._k06_concurrent_checkout()
        elif wid == "K07":
            self._k07_hot_product_contention()
        elif wid == "K08":
            self._k08_idempotency_replay()
        elif wid in ("K10", "K10_COLD", "K10_WARM"):
            self._k10_cache_read_mix()
        else:
            self._k09_mixed_read_write()

    def _k01_catalog(self):
        self.client.get("/api/products?page=0&size=20", name="K01 GET /api/products")

    def _k02_search(self):
        kw = random.choice(["Keyboard", "Mouse", "Monitor", "KAGGLE-CAT-00", "Laptop"])
        self.client.get(f"/api/products/search?q={kw}&page=0&size=20", name="K02 GET /api/products/search")

    def _k03_product_detail(self):
        pid = random.choice(self.hot_product_ids)
        self.client.get(f"/api/products/{pid}", name="K03 GET /api/products/{id}")

    def _k04_deep_pagination(self):
        page = random.choice([self.max_deep_page, max(10, self.max_deep_page - 10), max(5, self.max_deep_page // 2)])
        self.client.get(f"/api/products?page={page}&size=20", name="K04 GET /api/products?page=deep")

    def _k05_order_history(self):
        self.client.get(
            "/api/orders/me?page=0&size=20",
            headers=self.auth_headers(),
            name="K05 GET /api/orders/me",
        )

    def _k06_concurrent_checkout(self):
        headers = self.auth_headers()
        headers["Idempotency-Key"] = f"k06-{uuid.uuid4().hex}"
        body = {
            "recipientName": "Kaggle Checkout Buyer",
            "recipientPhone": "0901234567",
            "shippingAddress": "1 Benchmark Ave, Hanoi",
            "items": [{"productId": self.own_product_id, "quantity": 1}],
        }
        with self.client.post(
            "/api/orders",
            json=body,
            headers=headers,
            name="K06 POST /api/orders [201_SUCCESS]",
            catch_response=True,
        ) as res:
            if res.status_code != 201:
                res.failure(f"expected 201, got {res.status_code}")
            else:
                res.success()

    def _k07_hot_product_contention(self):
        headers = self.auth_headers()
        headers["Idempotency-Key"] = f"k07-{uuid.uuid4().hex}"
        body = {
            "recipientName": "Kaggle Contention Buyer",
            "recipientPhone": "0901234567",
            "shippingAddress": "1 Contention St, Hanoi",
            "items": [{"productId": self.hot_product_id, "quantity": 1}],
        }
        start_perf = os.times().elapsed if hasattr(os.times(), "elapsed") else 0.0
        del start_perf
        with self.client.post(
            "/api/orders",
            json=body,
            headers=headers,
            name="K07 POST /api/orders [TOTAL]",
            catch_response=True,
        ) as res:
            elapsed_ms = res.elapsed.total_seconds() * 1000.0 if res.elapsed else 0.0
            if res.status_code == 201:
                res.success()
                events.request.fire(
                    request_type="BIZ",
                    name="K07_BIZ_201_SUCCESS",
                    response_time=elapsed_ms,
                    response_length=len(res.content or b""),
                    exception=None,
                    context={},
                )
            elif res.status_code == 409:
                # Valid out-of-stock / contention rejection: NOT a system failure, tracked distinctly!
                res.success()
                events.request.fire(
                    request_type="BIZ",
                    name="K07_BIZ_409_REJECTED",
                    response_time=elapsed_ms,
                    response_length=len(res.content or b""),
                    exception=None,
                    context={},
                )
            else:
                res.failure(f"unexpected system error status {res.status_code}")

    def _k08_idempotency_replay(self):
        headers = self.auth_headers()
        headers["Idempotency-Key"] = self.replay_idempotency_key
        body = {
            "recipientName": "Kaggle Replay Buyer",
            "recipientPhone": "0901234567",
            "shippingAddress": "1 Replay Rd, Hanoi",
            "items": [{"productId": self.replay_product_id, "quantity": 1}],
        }
        with self.client.post(
            "/api/orders",
            json=body,
            headers=headers,
            name="K08 POST /api/orders [IDEMPOTENT_REPLAY]",
            catch_response=True,
        ) as res:
            if res.status_code not in (200, 201):
                res.failure(f"expected 200/201 replay, got {res.status_code}")
            else:
                res.success()

    def _k09_mixed_read_write(self):
        roll = random.randrange(100)
        if roll < 35:
            self._k01_catalog()
        elif roll < 50:
            self._k02_search()
        elif roll < 75:
            self._k03_product_detail()
        elif roll < 85:
            self._k04_deep_pagination()
        elif roll < 95:
            self._k05_order_history()
        else:
            self._k06_concurrent_checkout()

    def _k10_cache_read_mix(self):
        if random.randrange(100) < 60:
            page = random.choice([0, 1, 2])
            self.client.get(f"/api/products?page={page}&size=20", name="K10 GET /api/products")
        else:
            pid = random.choice(self.hot_product_ids[:5])
            self.client.get(f"/api/products/{pid}", name="K10 GET /api/products/{hotId}")
