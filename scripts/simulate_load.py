#!/usr/bin/env python3
"""Exercise the local Tomato Live dispatch flow with concurrent API requests."""

import concurrent.futures
import hashlib
import hmac
import json
import os
import random
import time
import urllib.request


BASE_URL = os.environ.get("BASE_URL", "http://localhost:8080").rstrip("/")
PAYMENT_WEBHOOK_SECRET = os.environ.get(
    "PAYMENT_WEBHOOK_SECRET", "whsec_aiopen_r2_test"
)
BASE_LAT = 21.1702
BASE_LNG = 72.8311
WORKERS = 32


class ApiFailure(RuntimeError):
    pass


def validate_local_base_url(value):
    if not value.startswith("http://") or "@" in value or "?" in value or "#" in value:
        raise ValueError("BASE_URL must be an http:// loopback URL")

    authority = value[len("http://"):].split("/", 1)[0]
    if authority.startswith("["):
        closing = authority.find("]")
        if closing < 0:
            raise ValueError("Invalid loopback address in BASE_URL")
        host = authority[1:closing].lower()
        port_suffix = authority[closing + 1:]
        if port_suffix and (
            not port_suffix.startswith(":") or not port_suffix[1:].isdigit()
        ):
            raise ValueError("Invalid port in BASE_URL")
        allowed = host == "::1"
    else:
        host, separator, port = authority.partition(":")
        if separator and not port.isdigit():
            raise ValueError("Invalid port in BASE_URL")
        allowed = host.lower() in ("localhost", "127.0.0.1")

    if not allowed:
        raise ValueError(
            "This simulator only targets localhost, 127.0.0.1, or [::1]"
        )


def api_request(method, path, payload=None, token=None, extra_headers=None,
                accepted_statuses=(200, 201)):
    headers = {"Accept": "application/json"}
    body = None
    if payload is not None:
        if isinstance(payload, str):
            body = payload.encode("utf-8")
        else:
            body = json.dumps(payload, separators=(",", ":")).encode("utf-8")
        headers["Content-Type"] = "application/json"
    if token:
        headers["Authorization"] = "Bearer " + token
    if extra_headers:
        headers.update(extra_headers)

    request = urllib.request.Request(
        BASE_URL + path, data=body, headers=headers, method=method
    )
    try:
        with urllib.request.urlopen(request, timeout=20) as response:
            status = response.status
            response_body = response.read().decode("utf-8")
    except Exception as exc:
        status = getattr(exc, "code", None)
        if status not in accepted_statuses:
            read_body = getattr(exc, "read", None)
            detail = read_body().decode("utf-8", errors="replace") if callable(read_body) else str(exc)
            raise ApiFailure(
                "{} {} failed ({}): {}".format(method, path, status or "network", detail)
            ) from exc
        read_body = getattr(exc, "read", None)
        response_body = read_body().decode("utf-8") if callable(read_body) else ""

    if status not in accepted_statuses:
        raise ApiFailure(
            "{} {} returned unexpected HTTP {}".format(method, path, status)
        )
    return status, json.loads(response_body) if response_body else {}


def parallel_map(function, items):
    with concurrent.futures.ThreadPoolExecutor(max_workers=WORKERS) as executor:
        return list(executor.map(function, items))


def main():
    validate_local_base_url(BASE_URL)
    print("Target: {}".format(BASE_URL))

    _, actors = api_request(
        "POST",
        "/api/eval/actors",
        {
            "riders": 100,
            "restaurants": 5,
            "customers": 50,
            "near": {"lat": BASE_LAT, "lng": BASE_LNG},
            "rider_capacity": 2,
        },
    )
    riders = actors["riders"]
    restaurants = actors["restaurants"]
    customers = actors["customers"]
    if len(riders) != 100 or len(restaurants) != 5 or len(customers) != 50:
        raise ApiFailure("Actor seeding returned unexpected actor counts")
    print("Seeded 100 riders, 5 restaurants, and 50 customers")

    def ping_rider(rider):
        lat = BASE_LAT + random.uniform(-0.002, 0.002)
        lng = BASE_LNG + random.uniform(-0.002, 0.002)
        return api_request(
            "POST",
            "/api/riders/{}/location".format(rider["id"]),
            {"lat": lat, "lng": lng},
            rider["token"],
        )

    parallel_map(ping_rider, riders)
    print("Completed concurrent GPS pings")

    def create_order(index):
        customer = customers[index % len(customers)]
        restaurant = restaurants[index % len(restaurants)]
        _, order = api_request(
            "POST",
            "/api/orders",
            {
                "restaurantId": restaurant["id"],
                "total": 250.00,
                "deliveryLat": BASE_LAT + random.uniform(0.005, 0.02),
                "deliveryLng": BASE_LNG + random.uniform(0.005, 0.02),
            },
            customer["token"],
            {"Idempotency-Key": os.urandom(16).hex()},
        )
        return {
            "order": order,
            "customer": customer,
            "restaurant": restaurant,
        }

    orders = parallel_map(create_order, range(200))
    print("Created {} orders".format(len(orders)))

    def send_payment(record):
        order = record["order"]
        event = {
            "id": os.urandom(16).hex(),
            "type": "payment.succeeded",
            "order_id": order["id"],
            "amount": 250.00,
        }
        raw_body = json.dumps(event, separators=(",", ":"))
        timestamp = str(int(time.time()))
        signed = (timestamp + "." + raw_body).encode("utf-8")
        signature = hmac.new(
            PAYMENT_WEBHOOK_SECRET.encode("utf-8"), signed, hashlib.sha256
        ).hexdigest()
        return api_request(
            "POST",
            "/api/payments/webhook",
            raw_body,
            extra_headers={"X-Signature": "t={},v1={}".format(timestamp, signature)},
        )

    parallel_map(send_payment, orders)
    print("Processed 200 valid HMAC-SHA256 payment webhooks")

    def advance_order(record):
        order_id = record["order"]["id"]
        restaurant_token = record["restaurant"]["token"]
        api_request(
            "POST",
            "/api/orders/{}/status".format(order_id),
            {"status": "ACCEPTED"},
            restaurant_token,
        )
        api_request(
            "POST",
            "/api/orders/{}/status".format(order_id),
            {"status": "READY"},
            restaurant_token,
        )

    parallel_map(advance_order, orders)
    print("Advanced all orders through ACCEPTED and READY")

    offers_by_id = {}
    deadline = time.monotonic() + 20
    while time.monotonic() < deadline:
        def fetch_offers(rider):
            _, result = api_request(
                "GET",
                "/api/riders/{}/offers".format(rider["id"]),
                token=rider["token"],
                accepted_statuses=(200,),
            )
            return result.get("offers", [])

        for rider, offers in zip(riders, parallel_map(fetch_offers, riders)):
            for offer in offers:
                offers_by_id[offer["offer_id"]] = (rider, offer)
        if len({offer["order_id"] for _, offer in offers_by_id.values()}) == len(orders):
            break
        time.sleep(1)

    if not offers_by_id:
        raise ApiFailure("No dispatch offers appeared within 20 seconds")
    print("Collected {} live offers".format(len(offers_by_id)))

    def accept_offer(entry):
        rider, offer = entry
        status, response = api_request(
            "POST",
            "/api/riders/{}/offers/{}/accept".format(
                rider["id"], offer["offer_id"]
            ),
            token=rider["token"],
            accepted_statuses=(200, 409),
        )
        return (response if status == 200 else None)

    accepted = [
        result
        for result in parallel_map(accept_offer, list(offers_by_id.values()))
        if result is not None
    ]
    accepted_order_ids = [result["order_id"] for result in accepted]
    if len(accepted_order_ids) != len(set(accepted_order_ids)):
        raise ApiFailure("Double assignment detected: multiple accepts won one order")

    def verify_assignment(result):
        record = next(item for item in orders if item["order"]["id"] == result["order_id"])
        _, current = api_request(
            "GET",
            "/api/orders/{}".format(result["order_id"]),
            token=record["customer"]["token"],
            accepted_statuses=(200,),
        )
        if current.get("rider_id") != result["rider_id"]:
            raise ApiFailure(
                "Order {} does not match its winning rider assignment".format(
                    result["order_id"]
                )
            )

    parallel_map(verify_assignment, accepted)
    print(
        "Concurrent accepts: {} won, {} conflicted; zero duplicate order winners verified".format(
            len(accepted), len(offers_by_id) - len(accepted)
        )
    )
    print("Unassigned READY orders may be retried by the application's offer-expiry worker.")


if __name__ == "__main__":
    main()
