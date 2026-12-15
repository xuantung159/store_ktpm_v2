"""Optimized Phase 2 (and backward-compatible Phase 1) Locust workload for Kaggle CPU.

Upgrades over performance/locustfile.py:
- Sends unique `Idempotency-Key` headers on POST /api/orders and POST /api/cart/checkout
  when `LOAD_SEND_IDEMPOTENCY_KEY=1` (default on when IDEMPOTENCY_ENABLED=true).
- Optionally exercises POST /api/orders/{id}/mock-pay when `RESERVATION_ENABLED=true`
  (controlled by `LOAD_MOCK_PAY_RATIO`, default 0.75).
- Optionally assigns deterministic per-virtual-user `X-Forwarded-For` IPs (`LOAD_SYNTHETIC_CLIENT_IP=1`)
  so load tests can run even with per-IP rate limiting enabled behind Nginx.
- Safe for multi-process Locust (`--processes N`): uses worker-aware index cycling instead of
  failing if a worker spawns more users than a slice.
"""

from __future__ import annotations

import itertools
import json
import os
import random
import urllib.parse
import uuid
from pathlib import Path

from locust import HttpUser, between, task

try:
    from locust import FastHttpUser
except ImportError:  # pragma: no cover
    FastHttpUser = HttpUser


def _env_bool(name: str, default: bool) -> bool:
    raw = os.environ.get(name)
    if raw is None or raw.strip() == "":
        return default
    return raw.strip().lower() in ("1", "true", "yes", "on")


def _load_fixture_bundle() -> dict:
    raw = json.loads(Path(os.environ["LOAD_FIXTURES_PATH"]).read_text(encoding="utf-8"))
    if isinstance(raw, list):
        return {
            "users": raw,
            "hot_product_ids": raw[0].get("public_product_ids", []) if raw else [],
            "long_tail_product_ids": raw[0].get("public_product_ids", []) if raw else [],
            "hotspot_product_ids": [],
            "search_keywords": ["bàn phím", "chuột", "tai nghe", "màn hình", "logitech"],
            "max_catalog_page": 5,
        }
    return raw


_BUNDLE = _load_fixture_bundle()
_USERS = _BUNDLE["users"]
_HOT_PRODUCT_IDS = _BUNDLE.get("hot_product_ids") or []
_LONG_TAIL_PRODUCT_IDS = _BUNDLE.get("long_tail_product_ids") or _HOT_PRODUCT_IDS
_HOTSPOT_PRODUCT_IDS = _BUNDLE.get("hotspot_product_ids") or []
_SEARCH_KEYWORDS = _BUNDLE.get("search_keywords") or ["bàn phím", "chuột", "tai nghe"]
_MAX_CATALOG_PAGE = max(1, int(_BUNDLE.get("max_catalog_page", 10)))

_WORKLOAD = os.environ.get("LOAD_WORKLOAD", "phase2").strip().lower()
_HTTP_CLIENT = os.environ.get("LOAD_HTTP_CLIENT", "fast").strip().lower()
_HOTSPOT_RATIO = float(os.environ.get("LOAD_HOTSPOT_RATIO", "0.15" if _WORKLOAD == "phase2" else "0.0"))
_DEFAULT_WAIT_MIN = 1.0 if _WORKLOAD == "phase1" else 0.5
_DEFAULT_WAIT_MAX = 3.0 if _WORKLOAD == "phase1" else 1.5
_WAIT_MIN = float(os.environ.get("LOAD_WAIT_MIN", str(_DEFAULT_WAIT_MIN)))
_WAIT_MAX = float(os.environ.get("LOAD_WAIT_MAX", str(_DEFAULT_WAIT_MAX)))

_SEND_IDEMPOTENCY_KEY = _env_bool(
    "LOAD_SEND_IDEMPOTENCY_KEY",
    _env_bool("IDEMPOTENCY_ENABLED", True),
)
_RESERVATION_ENABLED = _env_bool("RESERVATION_ENABLED", False)
_MOCK_PAY_RATIO = float(os.environ.get("LOAD_MOCK_PAY_RATIO", "0.75" if _RESERVATION_ENABLED else "0.0"))
_SYNTHETIC_CLIENT_IP = _env_bool("LOAD_SYNTHETIC_CLIENT_IP", False)

# Offset by worker PID so multi-process Locust workers spread cleanly across the fixture pool.
_WORKER_OFFSET = (os.getpid() * 37) % max(1, len(_USERS))
_NEXT_FIXTURE = itertools.count()
_BASE_USER_CLASS = FastHttpUser if _HTTP_CLIENT == "fast" else HttpUser


def _pick_catalog_page() -> int:
    """80% hot pages (0..4), 20% deeper catalog pages (5..min(25, max_page))."""
    if _WORKLOAD == "phase1":
        return 0
    if random.random() < 0.80:
        return random.randint(0, min(4, _MAX_CATALOG_PAGE))
    upper = min(25, _MAX_CATALOG_PAGE)
    return random.randint(min(5, upper), upper)


def _pick_detail_product_id(fallback_ids: list[int]) -> int:
    """Pareto 80/20 product detail access: 80% hot catalog, 20% long-tail."""
    if _HOT_PRODUCT_IDS and random.random() < 0.80:
        return random.choice(_HOT_PRODUCT_IDS)
    if _LONG_TAIL_PRODUCT_IDS:
        return random.choice(_LONG_TAIL_PRODUCT_IDS)
    return random.choice(fallback_ids)


def _synthetic_ip_for(index: int) -> str:
    octet3 = (index // 250) % 250 + 1
    octet4 = (index % 250) + 1
    return f"198.51.{octet3}.{octet4}"


class _BaseStoreCustomer(_BASE_USER_CLASS):
    abstract = True
    wait_time = between(_WAIT_MIN, _WAIT_MAX)

    def on_start(self):
        if not _USERS:
            raise RuntimeError("Fixture bundle has no prepared users")
        seq = next(_NEXT_FIXTURE)
        index = (_WORKER_OFFSET + seq) % len(_USERS)
        fixture = _USERS[index]
        self.user_index = index
        self.email = fixture["email"]
        self.password = fixture["password"]
        self.token = fixture["token"]
        self.own_product_id = fixture["product_id"]
        self.public_product_ids = fixture.get("public_product_ids") or _HOT_PRODUCT_IDS or [self.own_product_id]
        self.client_ip = _synthetic_ip_for(index)

    def base_headers(self) -> dict[str, str]:
        if _SYNTHETIC_CLIENT_IP:
            return {"X-Forwarded-For": self.client_ip}
        return {}

    def auth_headers(self, *, idempotency: bool = False) -> dict[str, str]:
        headers = self.base_headers()
        headers["Authorization"] = f"Bearer {self.token}"
        if idempotency and _SEND_IDEMPOTENCY_KEY:
            headers["Idempotency-Key"] = f"load-{self.user_index}-{uuid.uuid4().hex}"
        return headers

    def _do_login(self):
        with self.client.post(
            "/api/auth/login",
            json={"email": self.email, "password": self.password},
            headers=self.base_headers(),
            name="POST /api/auth/login",
            catch_response=True,
        ) as response:
            if response.status_code != 200:
                response.failure(f"login returned {response.status_code}")
            else:
                try:
                    self.token = response.json()["accessToken"]
                except (ValueError, KeyError):
                    response.failure("login response has no accessToken")

    def _maybe_mock_pay(self, order_response) -> None:
        if not _RESERVATION_ENABLED or _MOCK_PAY_RATIO <= 0:
            return
        if random.random() >= _MOCK_PAY_RATIO:
            return
        try:
            payload = order_response.json()
            order_id = payload.get("id")
            status = payload.get("status")
        except ValueError:
            return
        if not order_id or status != "PENDING_PAYMENT":
            return
        with self.client.post(
            f"/api/orders/{order_id}/mock-pay",
            headers=self.auth_headers(),
            name="POST /api/orders/{id}/mock-pay",
            catch_response=True,
        ) as pay_resp:
            if pay_resp.status_code != 200:
                pay_resp.failure(f"mock-pay returned {pay_resp.status_code}: {pay_resp.text[:160]}")

    def _do_create_order(self):
        product_id = self.own_product_id
        if _HOTSPOT_PRODUCT_IDS and _HOTSPOT_RATIO > 0 and random.random() < _HOTSPOT_RATIO:
            product_id = random.choice(_HOTSPOT_PRODUCT_IDS)
        body = {
            "recipientName": "Khách tải",
            "recipientPhone": "0901234567",
            "shippingAddress": "1 Đường kiểm thử, Hà Nội",
            "items": [{"productId": product_id, "quantity": 1}],
        }
        with self.client.post(
            "/api/orders",
            json=body,
            headers=self.auth_headers(idempotency=True),
            name="POST /api/orders",
            catch_response=True,
        ) as response:
            if response.status_code != 201:
                response.failure(f"create order returned {response.status_code}: {response.text[:200]}")
                return
            self._maybe_mock_pay(response)


if _WORKLOAD == "phase1":
    class StoreCustomer(_BaseStoreCustomer):
        """Phase 1 compatible 60/15/10/10/5 workload for direct apples-to-apples comparison."""

        @task(60)
        def list_products(self):
            self.client.get("/api/products?page=0&size=20", headers=self.base_headers(), name="GET /api/products")

        @task(15)
        def product_detail(self):
            product_id = random.choice(self.public_product_ids)
            self.client.get(
                f"/api/products/{product_id}",
                headers=self.base_headers(),
                name="GET /api/products/{id}",
            )

        @task(10)
        def login(self):
            self._do_login()

        @task(10)
        def my_orders(self):
            self.client.get(
                "/api/orders/me?page=0&size=20",
                headers=self.auth_headers(),
                name="GET /api/orders/me",
            )

        @task(5)
        def create_order(self):
            self._do_create_order()
else:
    class StoreCustomer(_BaseStoreCustomer):
        """Phase 2 realistic weighted workload exercising catalog, search, cache, auth, cart, idempotency & hotspot writes."""

        @task(38)
        def list_products(self):
            page = _pick_catalog_page()
            self.client.get(
                f"/api/products?page={page}&size=20",
                headers=self.base_headers(),
                name="GET /api/products",
            )

        @task(22)
        def product_detail(self):
            product_id = _pick_detail_product_id(self.public_product_ids)
            self.client.get(
                f"/api/products/{product_id}",
                headers=self.base_headers(),
                name="GET /api/products/{id}",
            )

        @task(15)
        def search_products(self):
            hot_kw = _SEARCH_KEYWORDS[:6] if len(_SEARCH_KEYWORDS) >= 6 else _SEARCH_KEYWORDS
            keyword = random.choice(hot_kw) if random.random() < 0.80 else random.choice(_SEARCH_KEYWORDS)
            encoded = urllib.parse.quote(keyword)
            page = 0 if random.random() < 0.85 else 1
            self.client.get(
                f"/api/products/search?q={encoded}&page={page}&size=20",
                headers=self.base_headers(),
                name="GET /api/products/search",
            )

        @task(10)
        def my_orders(self):
            self.client.get(
                "/api/orders/me?page=0&size=20",
                headers=self.auth_headers(),
                name="GET /api/orders/me",
            )

        @task(7)
        def login(self):
            self._do_login()

        @task(3)
        def create_order(self):
            self._do_create_order()

        @task(3)
        def cart_checkout(self):
            with self.client.put(
                f"/api/cart/items/{self.own_product_id}",
                json={"quantity": 1},
                headers=self.auth_headers(),
                name="PUT /api/cart/items/{id}",
                catch_response=True,
            ) as put_resp:
                if put_resp.status_code != 200:
                    put_resp.failure(f"cart put returned {put_resp.status_code}: {put_resp.text[:160]}")
                    return
            body = {
                "recipientName": "Khách giỏ tải",
                "recipientPhone": "0907654321",
                "shippingAddress": "2 Đường giỏ hàng, Hà Nội",
            }
            with self.client.post(
                "/api/cart/checkout",
                json=body,
                headers=self.auth_headers(idempotency=True),
                name="POST /api/cart/checkout",
                catch_response=True,
            ) as checkout_resp:
                if checkout_resp.status_code != 201:
                    checkout_resp.failure(f"cart checkout returned {checkout_resp.status_code}: {checkout_resp.text[:160]}")
                    return
                self._maybe_mock_pay(checkout_resp)

        @task(2)
        def search_my_orders(self):
            self.client.get(
                "/api/orders/me/search?status=PENDING&page=0&size=20",
                headers=self.auth_headers(),
                name="GET /api/orders/me/search",
            )
