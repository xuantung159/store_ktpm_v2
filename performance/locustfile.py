"""Workloads for the Kaggle experiments and the phase-one mixed baseline."""

import itertools
import json
import os
import random
from collections import Counter
from pathlib import Path

from locust import HttpUser, between, events, task, tag


_FIXTURES = json.loads(Path(os.environ["LOAD_FIXTURES_PATH"]).read_text(encoding="utf-8"))
_NEXT_FIXTURE = itertools.count()
_LOGIN_STATUS_COUNTS = Counter()
_ORDER_WRITE_PERCENT = float(os.environ.get("LOAD_ORDER_WRITE_PERCENT", "5"))
_SCENARIO = os.environ.get("LOAD_SCENARIO", "mixed")

if not 0 <= _ORDER_WRITE_PERCENT <= 100:
    raise ValueError("LOAD_ORDER_WRITE_PERCENT must be between 0 and 100")


def _load_fixture(user):
    index = next(_NEXT_FIXTURE)
    if index >= len(_FIXTURES):
        raise RuntimeError("Not enough prepared users for Locust -u")
    fixture = _FIXTURES[index]
    user.fixture = fixture
    user.email = fixture["email"]
    user.password = fixture["password"]
    user.token = fixture["token"]
    user.own_product_id = fixture.get("product_id")
    user.public_product_ids = fixture.get("public_product_ids", [])
    user.search_term = fixture.get("search_term", "Laptop")
    user.deep_page = fixture.get("search_deep_page", 100)
    user.deep_after_id = fixture.get("search_after_id")


def _auth_headers(user):
    return {"Authorization": f"Bearer {user.token}"}


def _create_order(user):
    if user.own_product_id is None:
        raise RuntimeError("The mixed workload requires a per-user product fixture")
    body = {
        "recipientName": "Khách tải",
        "recipientPhone": "0901234567",
        "shippingAddress": "1 Đường kiểm thử, Hà Nội",
        "items": [{"productId": user.own_product_id, "quantity": 1}],
    }
    with user.client.post("/api/orders", json=body, headers=_auth_headers(user),
                          name="POST /api/orders", catch_response=True) as response:
        if response.status_code != 201:
            response.failure(f"create order returned {response.status_code}: {response.text[:200]}")


@tag("mixed")
class StoreCustomer(HttpUser):
    """Mixed workload; order-write share is adjustable for E4/E4b."""

    wait_time = between(0, 0.2) if _SCENARIO == "saturation" else between(1, 3)

    def on_start(self):
        _load_fixture(self)

    def _list_products(self):
        self.client.get("/api/products?page=0&size=20", name="GET /api/products")

    def _product_detail(self):
        if not self.public_product_ids:
            raise RuntimeError("No public product IDs in the fixture")
        product_id = random.choice(self.public_product_ids)
        self.client.get(f"/api/products/{product_id}", name="GET /api/products/{id}")

    def _login(self):
        with self.client.post("/api/auth/login", json={
                "email": self.email, "password": self.password,
        }, name="POST /api/auth/login", catch_response=True) as response:
            if response.status_code != 200:
                response.failure(f"login returned {response.status_code}")
            else:
                try:
                    self.token = response.json()["accessToken"]
                except (ValueError, KeyError):
                    response.failure("login response has no accessToken")

    def _my_orders(self):
        self.client.get("/api/orders/me?page=0&size=20", headers=_auth_headers(self),
                        name="GET /api/orders/me")

    @task
    def mixed_operation(self):
        write_share = _ORDER_WRITE_PERCENT
        non_write_share = 100 - write_share
        operations = [self._list_products, self._product_detail, self._login, self._my_orders,
                      lambda: _create_order(self)]
        weights = [
            non_write_share * 60 / 95,
            non_write_share * 15 / 95,
            non_write_share * 10 / 95,
            non_write_share * 10 / 95,
            write_share,
        ]
        random.choices(operations, weights=weights, k=1)[0]()


@tag("orders_heavy")
class OrdersHeavyCustomer(HttpUser):
    """Reads the first page for a customer preloaded with 50-200 orders."""

    wait_time = between(0.5, 1.5)

    def on_start(self):
        _load_fixture(self)

    @task
    def list_my_orders(self):
        self.client.get("/api/orders/me?page=0&size=20", headers=_auth_headers(self),
                        name="GET /api/orders/me (orders_heavy)")


@tag("search")
class ProductSearchCustomer(HttpUser):
    """Exercises first-page, deep OFFSET, and deep keyset product search."""

    wait_time = between(0.5, 1.5)

    def on_start(self):
        _load_fixture(self)
        if self.deep_after_id is None:
            raise RuntimeError("Search fixtures are missing search_after_id")

    @task(3)
    def first_page(self):
        self.client.get("/api/products/search", params={"q": self.search_term, "page": 0, "size": 20},
                        name="GET /api/products/search (first page)")

    @task(2)
    def deep_offset_page(self):
        self.client.get("/api/products/search", params={"q": self.search_term,
                                                         "page": self.deep_page, "size": 20},
                        name="GET /api/products/search (deep offset)")

    @task(1)
    def deep_keyset_page(self):
        self.client.get("/api/products/search", params={"q": self.search_term,
                                                         "afterId": self.deep_after_id, "size": 20},
                        name="GET /api/products/search (deep keyset)")


@tag("login_attack")
class LoginAttack(HttpUser):
    """Repeated invalid passwords; 401/423/429 are expected attack outcomes."""

    wait_time = between(0.05, 0.2)

    def on_start(self):
        _load_fixture(self)

    @task
    def wrong_password(self):
        with self.client.post("/api/auth/login", json={
                "email": self.email, "password": "WrongPassword!987",
        }, name="POST /api/auth/login", catch_response=True) as response:
            if response.status_code in (401, 423, 429):
                response.success()
            else:
                response.failure(f"unexpected login-attack status {response.status_code}")


@events.test_start.add_listener
def reset_login_status_counts(environment, **_kwargs):
    _LOGIN_STATUS_COUNTS.clear()


@events.request.add_listener
def count_login_status(request_type=None, name=None, response=None, **_kwargs):
    if name == "POST /api/auth/login" and response is not None:
        _LOGIN_STATUS_COUNTS[str(response.status_code)] += 1


@events.test_stop.add_listener
def report_login_status_counts(environment, **_kwargs):
    if _SCENARIO == "login_attack":
        print("LOGIN_ATTACK_STATUS_COUNTS=" + json.dumps(dict(sorted(_LOGIN_STATUS_COUNTS.items()))),
              flush=True)


if _SCENARIO == "saturation":
    from locust import LoadTestShape

    class SaturationShape(LoadTestShape):
        """Increase load from 10 to 200 users in 10-user, 60-second steps."""

        step_users = int(os.environ.get("LOAD_SATURATION_STEP_USERS", "10"))
        step_seconds = int(os.environ.get("LOAD_SATURATION_STEP_SECONDS", "60"))
        max_users = int(os.environ.get("LOAD_SATURATION_MAX_USERS", "200"))

        def tick(self):
            step = int(self.get_run_time() // self.step_seconds)
            user_count = (step + 1) * self.step_users
            if user_count > self.max_users:
                return None
            return user_count, max(1, self.step_users)
