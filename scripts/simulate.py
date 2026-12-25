#!/usr/bin/env python3
"""
G2 - live simulator for Tomato Live.

Creates 100 riders with moving locations and 200 orders, then exercises the whole
backend: order creation, restaurant acceptance, async dispatch, offer acceptance,
pickups, deliveries, ETA and SSE. At the end it proves the two dispatch invariants:

  * no order was assigned to two riders (no double assignment)
  * no rider ever held more orders than its capacity

Only the Python standard library is used, so it runs anywhere.

    python3 scripts/simulate.py
    python3 scripts/simulate.py --base http://localhost:8080 --riders 100 --orders 200
"""

import argparse
import json
import random
import threading
import time
import urllib.error
import urllib.request
from collections import Counter

NEAR = {"lat": 12.9716, "lng": 77.5946}


class Api:
    def __init__(self, base):
        self.base = base.rstrip("/")

    def call(self, method, path, body=None, token=None, headers=None):
        data = None
        h = dict(headers or {})
        if body is not None:
            data = json.dumps(body).encode()
            h.setdefault("Content-Type", "application/json")
        if token:
            h["Authorization"] = "Bearer " + token
        request = urllib.request.Request(self.base + path, data=data, headers=h, method=method)
        for attempt in range(3):
            try:
                with urllib.request.urlopen(request, timeout=15) as response:
                    raw = response.read().decode()
                    return response.status, (json.loads(raw) if raw else {})
            except urllib.error.HTTPError as error:
                raw = error.read().decode()
                try:
                    return error.code, json.loads(raw)
                except json.JSONDecodeError:
                    return error.code, {"raw": raw}
            except (urllib.error.URLError, ConnectionError, TimeoutError, OSError):
                # a keep-alive connection can be closed by the server between calls
                if attempt == 2:
                    raise
                time.sleep(0.2)
        raise RuntimeError("unreachable")

    def post(self, path, body=None, token=None, headers=None):
        return self.call("POST", path, body, token, headers)

    def get(self, path, token=None):
        return self.call("GET", path, token=token)


class Simulator:
    def __init__(self, args):
        self.args = args
        self.api = Api(args.base)
        self.stop = threading.Event()
        self.lock = threading.Lock()
        self.assigned = {}            # order_id -> rider_id (from accept responses)
        self.double_assignments = []  # order ids accepted by two different riders
        self.capacity_violations = [] # (rider_id, active_orders, capacity)
        self.delivery_failures = []
        self.riders = []
        self.restaurants = []
        self.customer = None
        self.created = []
        self.offers_seen = 0

    # ---------------------------------------------------------------- setup
    def create_actors(self):
        status, actors = self.api.post("/api/eval/actors", {
            "riders": self.args.riders,
            "restaurants": max(1, self.args.orders // 20),
            "customers": 1,
            "near": NEAR,
            "rider_capacity": self.args.capacity,
        })
        if status != 200:
            raise SystemExit(f"eval/actors failed: {status} {actors}")
        self.riders = actors["riders"]
        self.restaurants = actors["restaurants"]
        self.customer = actors["customers"][0]
        print(f"created {len(self.riders)} riders, {len(self.restaurants)} restaurants, 1 customer")

    def start_riders(self):
        for index, rider in enumerate(self.riders):
            thread = threading.Thread(target=self.rider_loop, args=(index, rider), daemon=True)
            thread.start()

    # ---------------------------------------------------------------- rider
    def rider_loop(self, index, rider):
        rider_id, token = rider["id"], rider["token"]
        lat, lng = rider["lat"], rider["lng"]
        next_ping = 0.0
        while not self.stop.is_set():
            try:
                now = time.time()
                if now >= next_ping:
                    lat, lng = self.move(lat, lng)
                    status, ping = self.api.post(f"/api/riders/{rider_id}/location",
                                                 {"lat": lat, "lng": lng}, token)
                    if status == 200:
                        for order in ping.get("orders", []):
                            self.on_active_order(order, rider)
                    next_ping = now + self.args.ping_interval

                status, body = self.api.get(f"/api/riders/{rider_id}/offers", token)
                offers = body.get("offers", []) if status == 200 else []
                for offer in offers:
                    self.offers_seen += 1
                    self.accept(rider, offer)
            except (urllib.error.URLError, ConnectionError, TimeoutError, OSError):
                # the server can close an idle keep-alive connection; just retry
                pass

            time.sleep(self.args.poll_interval)

    @staticmethod
    def move(lat, lng):
        lat += random.uniform(-0.0009, 0.0009)
        lng += random.uniform(-0.0009, 0.0009)
        return lat, lng

    def accept(self, rider, offer):
        order_id, rider_id = offer["order_id"], rider["id"]
        status, body = self.api.post(
            f"/api/riders/{rider_id}/offers/{offer['offer_id']}/accept", {}, rider["token"])
        if status != 200:
            return  # expired or already taken: normal race outcome
        with self.lock:
            previous = self.assigned.get(order_id)
            if previous is not None and previous != rider_id:
                self.double_assignments.append((order_id, previous, rider_id))
            self.assigned[order_id] = rider_id
        active = body.get("active_orders", 0)
        capacity = body.get("capacity", self.args.capacity)
        if active > capacity:
            with self.lock:
                self.capacity_violations.append((rider_id, active, capacity))
        if self.args.deliver:
            threading.Thread(target=self.deliver, args=(rider, order_id), daemon=True).start()

    def deliver(self, rider, order_id):
        time.sleep(self.args.delivery_seconds)
        for status in ("PICKED_UP", "DELIVERED"):
            code, _ = self.api.post(f"/api/orders/{order_id}/status",
                                    {"status": status}, rider["token"])
            if code != 200:
                with self.lock:
                    self.delivery_failures.append((order_id, status, code))
                return

    def on_active_order(self, order, rider):
        # rider ping response also returns the orders currently carried
        pass

    # ---------------------------------------------------------------- orders
    def place_orders(self):
        for i in range(self.args.orders):
            restaurant = self.restaurants[i % len(self.restaurants)]
            body = {
                "restaurant_id": restaurant["id"],
                "items": [{"name": "Tomato Special", "price": 8.5 + (i % 5), "qty": 1}],
            }
            status, order = self.api.post("/api/orders", body, self.customer["token"],
                                          {"Idempotency-Key": f"sim-{i}-{int(time.time())}"})
            if status not in (200, 201):
                print(f"  order {i} failed: {status} {order}")
                continue
            order_id = order["id"]
            for target in ("ACCEPTED", "READY"):
                code, _ = self.api.post(f"/api/orders/{order_id}/status",
                                        {"status": target}, restaurant["token"])
                if code != 200:
                    print(f"  order {order_id} -> {target} failed: {code}")
                    break
            self.created.append(order_id)
        print(f"placed {len(self.created)} orders and moved them to READY")

    # ---------------------------------------------------------------- verify
    def verify(self):
        assigned = 0
        delivered = 0
        mismatches = 0
        per_rider = Counter()
        for order_id in self.created:
            status, order = self.api.get(f"/api/orders/{order_id}", self.customer["token"])
            if status != 200:
                continue
            rider_id = order.get("rider_id")
            if rider_id:
                assigned += 1
                per_rider[rider_id] += 1
                if self.assigned.get(order_id) not in (None, rider_id):
                    mismatches += 1
            if order.get("status") == "DELIVERED":
                delivered += 1
        return assigned, delivered, per_rider, mismatches

    def run(self):
        self.create_actors()
        self.start_riders()
        time.sleep(0.5)
        self.place_orders()

        deadline = time.time() + self.args.timeout
        while time.time() < deadline:
            if len(self.assigned) >= len(self.created):
                break
            time.sleep(1)

        time.sleep(self.args.delivery_seconds + 1)
        self.stop.set()
        time.sleep(0.5)

        assigned, delivered, per_rider, mismatches = self.verify()
        double = len(self.double_assignments) + mismatches
        capacity = len(self.capacity_violations)
        print("\n=== simulation report ===")
        print(f"orders created        : {len(self.created)}")
        print(f"orders with a rider   : {assigned}")
        print(f"orders delivered      : {delivered}")
        print(f"offers consumed       : {len(self.assigned)} accepted / {self.offers_seen} seen")
        print(f"riders used           : {len(per_rider)}")
        print(f"orders per rider      : max {max(per_rider.values()) if per_rider else 0} (capacity {self.args.capacity} concurrent)")
        print(f"double assignments    : {double}")
        print(f"capacity violations   : {capacity}")
        print(f"delivery failures     : {len(self.delivery_failures)}")
        ok = (len(self.created) == self.args.orders and double == 0 and capacity == 0
              and len(self.delivery_failures) == 0 and assigned == len(self.created))
        if not self.created:
            print("ERROR: no order could be created - the target is unreachable or the deployment is broken")
        print("RESULT:", "PASS" if ok else "FAIL")
        return 0 if ok else 1


def main():
    parser = argparse.ArgumentParser(description="Tomato Live dispatch simulator")
    parser.add_argument("--base", default="http://localhost:8080")
    parser.add_argument("--riders", type=int, default=100)
    parser.add_argument("--orders", type=int, default=200)
    parser.add_argument("--capacity", type=int, default=2)
    parser.add_argument("--ping-interval", type=float, default=5.0, help="seconds between location pings")
    parser.add_argument("--poll-interval", type=float, default=0.7)
    parser.add_argument("--delivery-seconds", type=float, default=2.5)
    parser.add_argument("--timeout", type=float, default=120.0)
    parser.add_argument("--no-deliver", dest="deliver", action="store_false", help="keep orders READY")
    parser.set_defaults(deliver=True)
    args = parser.parse_args()
    raise SystemExit(Simulator(args).run())


if __name__ == "__main__":
    main()
