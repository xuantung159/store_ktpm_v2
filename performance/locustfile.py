"""Weighted Phase 2 (and backward-compatible Phase 1) HTTP load-test workload.

All fixtures (users, JWT tokens, hot/long-tail product pools, search keywords,
hotspot SKUs) are prepared before Locust starts so setup time is never mixed
into measured latency or throughput.

Environment variables:
  LOAD_FIXTURES_PATH   Path to JSON fixture file (array of user fixture dicts or
                       envelope dict with `users` + shared catalog pools).
  LOAD_WORKLOAD        "phase2" (default) or "phase1" (original 60/15/10/10/5 mix).
  LOAD_HTTP_CLIENT     "fast" (FastHttpUser, default) or "standard" (HttpUser).
  LOAD_WAIT_MIN        Minimum think time seconds (default 0.5 for phase2, 1.0 for phase1).
  LOAD_WAIT_MAX        Maximum think time seconds (default 1.5 for phase2, 3.0 for phase1).
  LOAD_HOTSPOT_RATIO   Probability [0..1] that POST /api/orders hits a shared hotspot SKU
                       instead of the user's dedicated product (default 0.15 in phase2).

Task 2.5 one-shot experiment scenarios (select with LOAD_SCENARIO; they replace the weighted
workload, every virtual user runs exactly once, all users start behind a barrier):
  LOAD_SCENARIO        "hotspot"   N users buy the SAME product (stock S) at the same moment (E1, E2).
                       "duplicate" every user sends the SAME order 2-5 times with ONE Idempotency-Key,
                                   sequentially or in parallel (E3).
  LOAD_SCENARIO_USERS  N, the barrier size (default: number of fixture users). Run Locust with -u N -r N.
  LOAD_SCENARIO_OUTPUT JSONL file receiving one record per HTTP attempt (status, order id, replay flag...).
  LOAD_SEED            Seed for the per-user deterministic choices (default 20261213).
  LOAD_BARRIER_TIMEOUT Seconds a user waits for the others before firing anyway (default 60).
  hotspot only:
    LOAD_HOTSPOT_PAY_RATIO  [0..1] fraction of users who call POST /api/orders/{id}/mock-pay after a
                            successful order; the rest abandon the payment (E2). Unset/empty = no payment step.
    LOAD_HOTSPOT_PAY_DELAY  Max think time in seconds before paying (default 1.0).
  duplicate only:
    LOAD_DUP_MIN / LOAD_DUP_MAX   Number of sends per order (default 2 / 5).
    LOAD_DUP_PARALLEL_RATIO       Fraction of users that send their duplicates concurrently (default 0.5).
    LOAD_DUP_USE_KEY              "1" (default) sends Idempotency-Key; "0" is the no-protection control run.
"""

import itertools
import json
import os
import random
import time
import urllib.parse
import uuid
from pathlib import Path

import gevent
from gevent.event import Event
from locust import HttpUser, between, task
from locust.exception import StopUser

try:
    from locust import FastHttpUser
except ImportError:  # pragma: no cover
    FastHttpUser = HttpUser


def _load_fixture_bundle():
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


class _BaseStoreCustomer(_BASE_USER_CLASS):
    abstract = True
    wait_time = between(_WAIT_MIN, _WAIT_MAX)

    def on_start(self):
        index = next(_NEXT_FIXTURE)
        if index >= len(_USERS):
            raise RuntimeError(f"Not enough prepared users for Locust -u (requested index {index}, have {len(_USERS)})")
        fixture = _USERS[index]
        self.email = fixture["email"]
        self.password = fixture["password"]
        self.token = fixture["token"]
        self.own_product_id = fixture["product_id"]
        self.public_product_ids = fixture.get("public_product_ids") or _HOT_PRODUCT_IDS or [self.own_product_id]

    def auth_headers(self):
        return {"Authorization": f"Bearer {self.token}"}

    def _do_login(self):
        with self.client.post(
            "/api/auth/login",
            json={"email": self.email, "password": self.password},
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
            headers=self.auth_headers(),
            name="POST /api/orders",
            catch_response=True,
        ) as response:
            if response.status_code != 201:
                response.failure(f"create order returned {response.status_code}: {response.text[:200]}")


# --------------------------------------------------------------------------------------------
# Task 2.5 - one-shot experiment scenarios (hotspot for E1/E2, duplicate for E3)
# --------------------------------------------------------------------------------------------
_SCENARIO = os.environ.get("LOAD_SCENARIO", "").strip().lower()
if _SCENARIO not in ("", "hotspot", "duplicate"):
    raise RuntimeError(f"LOAD_SCENARIO must be 'hotspot' or 'duplicate', got '{_SCENARIO}'")
_SCENARIO_USERS = int(os.environ.get("LOAD_SCENARIO_USERS") or len(_USERS))
_SCENARIO_OUTPUT = os.environ.get("LOAD_SCENARIO_OUTPUT", "").strip()
_SEED = int(os.environ.get("LOAD_SEED", "20261213"))
_BARRIER_TIMEOUT = float(os.environ.get("LOAD_BARRIER_TIMEOUT", "60"))
_PAY_RATIO_RAW = os.environ.get("LOAD_HOTSPOT_PAY_RATIO", "").strip()
_PAY_RATIO = float(_PAY_RATIO_RAW) if _PAY_RATIO_RAW else None
_PAY_DELAY = float(os.environ.get("LOAD_HOTSPOT_PAY_DELAY", "1.0"))
_DUP_MIN = int(os.environ.get("LOAD_DUP_MIN", "2"))
_DUP_MAX = int(os.environ.get("LOAD_DUP_MAX", "5"))
_DUP_PARALLEL_RATIO = float(os.environ.get("LOAD_DUP_PARALLEL_RATIO", "0.5"))
_DUP_USE_KEY = os.environ.get("LOAD_DUP_USE_KEY", "1").strip().lower() in ("1", "true", "yes", "on")
_RUN_TAG = uuid.uuid4().hex[:8]

_SCENARIO_READY = 0
_SCENARIO_DONE = 0
_SCENARIO_GO = Event()


def _record(**fields) -> None:
    """Append one JSON line per HTTP attempt (no gevent yield inside, so lines never interleave)."""
    if not _SCENARIO_OUTPUT:
        return
    fields["t"] = round(time.time(), 6)
    with open(_SCENARIO_OUTPUT, "a", encoding="utf-8") as handle:
        handle.write(json.dumps(fields, ensure_ascii=False) + "\n")


def _response_header(response, name: str):
    wanted = name.lower()
    try:
        for key, value in response.headers.items():
            if str(key).lower() == wanted:
                return value
    except AttributeError:  # pragma: no cover - defensive for unusual client versions
        pass
    return None


def _json_or_empty(response) -> dict:
    try:
        data = response.json()
    except Exception:  # noqa: BLE001 - body may be empty or not JSON
        return {}
    return data if isinstance(data, dict) else {}


def _one_shot(task_fn):
    """Run the task exactly once: an exception is logged (never retried by Locust) and the user always leaves."""
    def wrapper(self):
        try:
            task_fn(self)
        except StopUser:
            raise
        except Exception as error:  # noqa: BLE001 - keep the barrier/quit accounting correct
            _record(scenario=_SCENARIO, kind="error", email=self.email, error=repr(error)[:200])
        finally:
            self.finish()
    wrapper.__name__ = task_fn.__name__
    return wrapper


class _ScenarioUser(_BaseStoreCustomer):
    """One-shot user: barrier -> fire -> leave. Locust quits once every user is done."""
    abstract = True

    def on_start(self):
        global _SCENARIO_READY
        super().on_start()
        self.rng = random.Random(f"{_SEED}:{self.email}")
        _SCENARIO_READY += 1
        if _SCENARIO_READY >= _SCENARIO_USERS:
            _SCENARIO_GO.set()
        _SCENARIO_GO.wait(timeout=_BARRIER_TIMEOUT)

    def order_body(self) -> dict:
        return {
            "recipientName": "Khách thí nghiệm",
            "recipientPhone": "0901234567",
            "shippingAddress": "1 Đường thí nghiệm, Hà Nội",
            "items": [{"productId": self.own_product_id, "quantity": 1}],
        }

    def post_order(self, name: str, kind: str, headers: dict, body: dict, attempt: int = 1, key: str | None = None) -> dict:
        started = time.perf_counter()
        try:
            return self._post_order(name, kind, headers, body, attempt, key, started)
        except Exception as error:  # noqa: BLE001 - transport error: keep it as an attempt with status 0
            record = {"scenario": _SCENARIO, "kind": kind, "email": self.email, "attempt": attempt, "key": key,
                      "status": 0, "latency_ms": round((time.perf_counter() - started) * 1000.0, 3),
                      "order_id": None, "order_status": None, "code": None, "message": repr(error)[:120],
                      "replayed": False}
            _record(**record)
            return record

    def _post_order(self, name, kind, headers, body, attempt, key, started) -> dict:
        with self.client.post("/api/orders", json=body, headers=headers, name=name, catch_response=True) as response:
            latency_ms = round((time.perf_counter() - started) * 1000.0, 3)
            status = response.status_code
            payload = _json_or_empty(response)
            code = payload.get("code")
            # 201 = created/replayed; 409 = business "out of stock" or "idempotency in progress" are
            # EXPECTED outcomes. 422/5xx/429/timeouts are real failures.
            if status in (201, 409):
                response.success()
            else:
                response.failure(f"{kind} returned {status}: {(response.text or '')[:160]}")
            record = {
                "scenario": _SCENARIO, "kind": kind, "email": self.email, "attempt": attempt, "key": key,
                "status": status, "latency_ms": latency_ms, "order_id": payload.get("id") if status == 201 else None,
                "order_status": payload.get("status") if status == 201 else None, "code": code,
                "message": str(payload.get("message") or "")[:120],
                "replayed": (_response_header(response, "Idempotent-Replayed") or "").lower() == "true",
            }
        _record(**record)
        return record

    def finish(self):
        global _SCENARIO_DONE
        _SCENARIO_DONE += 1
        if _SCENARIO_DONE >= _SCENARIO_USERS and self.environment.runner is not None:
            gevent.spawn_later(0.5, self.environment.runner.quit)
        raise StopUser()


if _SCENARIO == "hotspot":
    class HotspotCustomer(_ScenarioUser):
        """E1/E2: every user orders qty 1 of the same product at the same instant (stock S, N >= S)."""

        @task
        @_one_shot
        def buy_hotspot(self):
            result = self.post_order("POST /api/orders (hotspot)", "order", self.auth_headers(), self.order_body())
            if result["status"] == 201 and _PAY_RATIO is not None and result["order_id"] is not None:
                pays = self.rng.random() < _PAY_RATIO
                _record(scenario="hotspot", kind="pay_decision", email=self.email, order_id=result["order_id"],
                        pays=pays)
                if pays:
                    gevent.sleep(self.rng.uniform(0.0, max(0.0, _PAY_DELAY)))
                    started = time.perf_counter()
                    with self.client.post(f"/api/orders/{result['order_id']}/mock-pay", headers=self.auth_headers(),
                                          name="POST /api/orders/{id}/mock-pay", catch_response=True) as response:
                        latency_ms = round((time.perf_counter() - started) * 1000.0, 3)
                        if response.status_code in (200, 409):   # 409 = reservation already expired
                            response.success()
                        else:
                            response.failure(f"mock-pay returned {response.status_code}: {(response.text or '')[:160]}")
                        _record(scenario="hotspot", kind="pay", email=self.email, order_id=result["order_id"],
                                status=response.status_code, latency_ms=latency_ms)

elif _SCENARIO == "duplicate":
    class DuplicateCustomer(_ScenarioUser):
        """E3: one logical order sent k (2..5) times with the same Idempotency-Key, sequentially or in parallel."""

        @task
        @_one_shot
        def send_duplicates(self):
            sends = self.rng.randint(max(1, _DUP_MIN), max(_DUP_MIN, _DUP_MAX))
            parallel = self.rng.random() < _DUP_PARALLEL_RATIO
            key = f"exp-{_RUN_TAG}-{uuid.UUID(int=self.rng.getrandbits(128)).hex}"
            headers = self.auth_headers()
            if _DUP_USE_KEY:
                headers["Idempotency-Key"] = key
            body = self.order_body()
            _record(scenario="duplicate", kind="plan", email=self.email, key=key if _DUP_USE_KEY else None,
                    sends=sends, parallel=parallel)
            name = "POST /api/orders (duplicate)"
            if parallel:
                jobs = [gevent.spawn(self.post_order, name, "dup_parallel", dict(headers), body, i + 1, key)
                        for i in range(sends)]
                gevent.joinall(jobs)
            else:
                for i in range(sends):
                    self.post_order(name, "dup_sequential", dict(headers), body, i + 1, key)

elif _WORKLOAD == "phase1":
    class StoreCustomer(_BaseStoreCustomer):
        """Phase 1 compatible 60/15/10/10/5 workload for direct apples-to-apples comparison."""

        @task(60)
        def list_products(self):
            self.client.get("/api/products?page=0&size=20", name="GET /api/products")

        @task(15)
        def product_detail(self):
            product_id = random.choice(self.public_product_ids)
            self.client.get(f"/api/products/{product_id}", name="GET /api/products/{id}")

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
        """Phase 2 realistic weighted workload exercising large catalog, search, Redis cache, cart & hotspot writes."""

        @task(38)
        def list_products(self):
            page = _pick_catalog_page()
            self.client.get(f"/api/products?page={page}&size=20", name="GET /api/products")

        @task(22)
        def product_detail(self):
            product_id = _pick_detail_product_id(self.public_product_ids)
            self.client.get(f"/api/products/{product_id}", name="GET /api/products/{id}")

        @task(15)
        def search_products(self):
            # Pareto 80/20 keyword distribution: 80% top-6 popular categories, 20% long-tail/SKU/zero-hit
            hot_kw = _SEARCH_KEYWORDS[:6] if len(_SEARCH_KEYWORDS) >= 6 else _SEARCH_KEYWORDS
            keyword = random.choice(hot_kw) if random.random() < 0.80 else random.choice(_SEARCH_KEYWORDS)
            encoded = urllib.parse.quote(keyword)
            page = 0 if random.random() < 0.85 else 1
            self.client.get(
                f"/api/products/search?q={encoded}&page={page}&size=20",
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
                headers=self.auth_headers(),
                name="POST /api/cart/checkout",
                catch_response=True,
            ) as checkout_resp:
                if checkout_resp.status_code != 201:
                    checkout_resp.failure(f"cart checkout returned {checkout_resp.status_code}: {checkout_resp.text[:160]}")

        @task(2)
        def search_my_orders(self):
            self.client.get(
                "/api/orders/me/search?status=PENDING&page=0&size=20",
                headers=self.auth_headers(),
                name="GET /api/orders/me/search",
            )
