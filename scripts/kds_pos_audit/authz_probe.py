#!/usr/bin/env python3
"""Cross-tenant / anonymous / device authorization probe for every POS, restaurant and inventory endpoint.

Builds a real merchant A (menu, table, station, terminal, cashier, shift, held cart, order, KDS ticket, paired KDS
device) on a running sandbox server, then calls every route in docs/openapi.json under /v1/pos, /v1/restaurant and
/v1/inventory with merchant A's identifiers as:
  - B:    the approved owner of a different merchant      -> anything 2xx is a cross-tenant leak
  - ANON: no credentials                                   -> anything 2xx is an unauthenticated leak
  - KDS:  merchant A's own paired kitchen tablet key        -> 2xx outside the kitchen allowlist is a scope leak
Any 5xx is reported as a crash. Pass/fail summary is printed; details are written to authz_probe.json.
"""
import json, os, re, sys, uuid, urllib.request, urllib.error, hmac, hashlib, time

__import__("os").makedirs("target", exist_ok=True)
BASE = __import__("os").environ.get("ELEPAY_URL", "http://127.0.0.1:8080")
MODE = sys.argv[2] if len(sys.argv) > 2 else "authz"
# identifiers / enums that must stay set for the request to reach business logic
NEEDED = {"merchantId", "merchant", "orderId", "terminalId", "cashierId", "tableId", "stationId", "ticketId", "variantId",
          "productId", "categoryId", "warehouseId", "sectionId", "tenderType", "orderType", "from", "actionId", "movementType",
          "decision", "name", "pin", "badgeNumber", "serialNumber", "merchantCode", "code", "tableNumber", "itemId", "cartId",
          "shiftId", "deviceId", "groupId"}
SPEC = json.load(open(sys.argv[1]))
S = uuid.uuid4().hex[:6]


def req(method, path, token=None, body=None, headers=None, key=None):
    h = {"Accept": "application/json"}
    data = None
    if body is not None:
        data = json.dumps(body).encode()
        h["Content-Type"] = "application/json"
    if token:
        h["Authorization"] = "Bearer " + token
    if method in ("POST", "PUT", "PATCH", "DELETE"):
        h["Idempotency-Key"] = str(uuid.uuid4())
    if key:
        h["X-Elepay-Api-Key"] = key
    h.update(headers or {})
    for attempt in range(8):
        st, b = _send(method, path, data, h)
        if st != 429:
            return st, b
        time.sleep(2 + attempt * 2)
    return st, b


def _send(method, path, data, h):
    r = urllib.request.Request(BASE + path, data=data, headers=h, method=method)
    try:
        with urllib.request.urlopen(r, timeout=20) as res:
            txt = res.read().decode()
            return res.status, (json.loads(txt) if txt else None)
    except urllib.error.HTTPError as e:
        txt = e.read().decode()
        try:
            return e.code, json.loads(txt) if txt else None
        except Exception:
            return e.code, txt[:200]


def tok(sub, roles=()):
    return req("POST", "/dev/token", body={"subject": sub, "roles": list(roles)})[1]["accessToken"]


def ok(res, what):
    st, b = res
    if st >= 300:
        raise SystemExit(f"fixture {what} failed: {st} {b}")
    return b


ops = tok(f"ops-{S}", ["ops"])
A = tok(f"ownerA-{S}")
B = tok(f"ownerB-{S}")


def merchant(t, name):
    m = ok(req("POST", "/v1/merchants", t, {"legalName": name, "tradingName": name, "kind": "merchant", "contactPhone": "0241234567"}), "merchant")
    ok(req("POST", f"/v1/ops/merchants/{m['id']}/review", ops, {"decision": "approve"}), "approve")
    return m["id"]


mA = merchant(A, f"Victim {S}")
mB = merchant(B, f"Attacker {S}")
code = ok(req("GET", f"/v1/merchants/{mA}", A), "view")["merchantCode"]

cat = ok(req("POST", "/v1/inventory/categories", A, {"merchantId": mA, "name": "Mains"}), "cat")["id"]
prod = ok(req("POST", "/v1/inventory/products", A, {"merchantId": mA, "categoryId": cat, "name": "Jollof", "description": "x", "brand": "x"}), "prod")["id"]
var = ok(req("POST", "/v1/inventory/variants", A, {"merchantId": mA, "productId": prod, "sku": f"J-{S}", "barcode": f"BC{S}", "variantName": "R",
                                                     "attributesJson": "{}", "costPricePesewas": 100, "retailPricePesewas": 5000, "trackInventory": False}), "var")["id"]
wh = ok(req("POST", "/v1/inventory/warehouses", A, {"merchantId": mA, "code": f"W{S}", "name": "Main", "address": "Osu"}), "wh")["id"]
fp = ok(req("POST", "/v1/restaurant/floor-plans", A, {"merchantId": mA, "name": "Hall", "layoutJson": "{}"}), "fp")["id"]
table = ok(req("POST", "/v1/restaurant/tables", A, {"merchantId": mA, "sectionId": fp, "tableNumber": "T1", "capacity": 4}), "table")["id"]
table2 = ok(req("POST", "/v1/restaurant/tables", A, {"merchantId": mA, "sectionId": fp, "tableNumber": "T2", "capacity": 4}), "table2")["id"]
station = ok(req("POST", "/v1/restaurant/kds/stations", A, {"merchantId": mA, "name": "Hot", "isDefault": True}), "station")["id"]
grp = ok(req("POST", "/v1/restaurant/modifiers/groups", A, {"merchantId": mA, "name": "Spice", "minSelection": 0, "maxSelection": 1, "isRequired": False}), "grp")
grp = grp["id"] if isinstance(grp, dict) else str(uuid.uuid4())
term = ok(req("POST", "/v1/pos/terminals/register", A, {"merchantId": mA, "serialNumber": f"SN{S}", "model": "T2", "connectionType": "WIFI"}), "term")["id"]
ok(req("POST", "/v1/pos/cashiers/register", A, {"merchantId": mA, "name": "Kofi", "pin": "4826", "badgeNumber": f"B{S}"}), "cashier")
cashier = ok(req("POST", "/v1/pos/cashiers/auth", A, {"merchantId": mA, "badgeNumber": f"B{S}", "pin": "4826"}), "auth")["id"]
shift = ok(req("POST", "/v1/pos/shifts/open", A, {"terminalId": term, "cashierId": cashier, "merchantId": mA, "openingBalancePesewas": 0}), "shift")["id"]
cart = ok(req("POST", "/v1/pos/carts/hold", A, {"terminalId": term, "cashierId": cashier, "merchantId": mA, "customerName": "x", "cartPayloadJson": "{}", "totalPesewas": 0}), "cart")
cart = cart["id"] if isinstance(cart, dict) and "id" in cart else str(uuid.uuid4())
item = {"variantId": var, "itemName": "Jollof", "quantity": 1, "unitPricePesewas": 5000, "discountPesewas": 0, "taxPesewas": 0, "course": "MAIN"}
order = ok(req("POST", "/v1/pos/orders", A, {"merchantId": mA, "terminalId": term, "cashierId": cashier, "orderType": "DINE_IN", "items": [item],
                                              "discountPesewas": 0, "taxPesewas": 0, "tipPesewas": 0}), "order")["id"]
ok(req("POST", f"/v1/restaurant/tables/{table}/seat?orderId={order}", A), "seat")
items = ok(req("GET", f"/v1/pos/orders/{order}/items", A), "items")
ticket = ok(req("POST", f"/v1/pos/orders/{order}/fire-kds", A, {"tableId": table}), "fire")["id"]
pc = ok(req("POST", "/v1/restaurant/kds/devices/pairing-codes", A, {"merchantId": mA}), "pair code")
dev = ok(req("POST", "/v1/public/kitchen/pair", None, {"merchantCode": code, "code": pc["code"], "deviceName": "tab"}), "pair")
kview = ok(req("GET", f"/v1/restaurant/kds/sync?merchantId={mA}", key=dev["apiKey"]), "sync")
kitem = kview["tickets"][0]["items"][0]["id"]

ids = {
    "merchantId": mA, "merchant": mA, "orderId": order, "order": order, "terminalId": term, "ticketId": ticket, "tableId": table,
    "table": table, "from": table, "target": table2, "to": table2, "source": table, "stationId": station, "itemId": items[0]["id"],
    "cartId": cart, "cashierId": cashier, "shiftId": shift, "deviceId": dev["deviceId"], "jobId": str(uuid.uuid4()), "groupId": grp,
    "recipeId": str(uuid.uuid4()), "splitKey": "seat-1", "id": wh, "variantId": var, "productId": prod, "categoryId": cat,
    "warehouseId": wh, "sectionId": fp, "branchId": None,
}
query_vals = dict(ids, status="AVAILABLE", course="MAIN", count="2", barcode=f"BC{S}", sku=f"J-{S}", since="0", markDirty="false",
                  paperWidth="58", reprint="false", limit="5", type="DAY", kind="all", date="2026-11-29")
body = {k: v for k, v in ids.items() if v is not None}
body.update({
    "name": "x", "pin": "1111", "badgeNumber": "X1", "amountPesewas": 1, "openingBalancePesewas": 0, "closingBalancePesewas": 0,
    "totalPesewas": 0, "discountPesewas": 0, "taxPesewas": 0, "tipPesewas": 0, "capacity": 2, "tableNumber": "TX",
    "discountPinThresholdPesewas": 0, "costPricePesewas": 0, "retailPricePesewas": 1, "trackInventory": False, "tenderType": "CASH",
    "reason": "probe", "from": "NEW", "actionId": str(uuid.uuid4()), "items": [item], "orderType": "DINE_IN", "quantityChange": 1,
    "movementType": "ADJUSTMENT", "decision": "approve", "layoutJson": "{}", "cartPayloadJson": "{}", "serialNumber": "SNX",
    "code": "000000", "merchantCode": code, "deviceName": "x", "role": "waiter", "isManager": False, "count": 2, "minSelection": 0, "maxSelection": 1, "isRequired": False,
})
# Kitchen-device allowlist (KitchenDevicePaths): sync, stations list, advance/cancel/reprint, print-jobs
KDS_OK = re.compile(r"^/v1/restaurant/kds/(sync|stations/merchant/[^/]+|tickets/[^/]+/(advance|cancel|reprint|stations/[^/]+/advance)|print-jobs/.*)$")

findings, results = [], []
for path, ops_ in sorted(SPEC["paths"].items()):
    if not re.match(r"^/v1/(pos|restaurant|inventory)", path):
        continue
    for method, op in ops_.items():
        method = method.upper()
        qs = []
        for p in op.get("parameters", []):
            if p["in"] == "query" and (p.get("required") or p["name"] in ("merchantId", "stationId", "orderId")):
                v = query_vals.get(p["name"])
                if v is not None:
                    qs.append(f"{p['name']}={v}")
        concrete = re.sub(r"\{(\w+)\}", lambda m: str(ids.get(m.group(1)) or uuid.uuid4()), path) + ("?" + "&".join(qs) if qs else "")
        b = body if method in ("POST", "PUT", "PATCH") else None
        callers = (("B", {"token": B}), ("ANON", {}), ("KDS", {"key": dev["apiKey"]}))
        if MODE == "nulls":
            callers = (("A-null", {"token": A}),)
            b = None if b is None else {k: (None if isinstance(v, str) and k not in NEEDED else v) for k, v in b.items()}
        for who, kw in callers:
            st, resp = req(method, concrete, body=b, **kw)
            results.append({"who": who, "method": method, "path": concrete, "status": st})
            bad = None
            if st >= 500:
                bad = "server error"
            elif who == "A-null":
                bad = None
            elif 200 <= st < 300:
                if who == "KDS" and KDS_OK.match(concrete.split("?")[0]):
                    pass
                elif path.startswith("/v1/inventory/scan") and who != "ANON":
                    bad = "LEAK"
                else:
                    bad = "LEAK"
            if bad:
                findings.append({"who": who, "kind": bad, "method": method, "path": path, "status": st, "resp": str(resp)[:300]})

json.dump({"findings": findings, "results": results}, open(f"target/probe_{MODE}.json", "w"), indent=1)
print(f"mode={MODE} endpoints probed: {len(set((r['method'], r['path']) for r in results))}  calls: {len(results)}  findings: {len(findings)}")
for f in findings:
    print(f"  [{f['kind']}] {f['who']:4} {f['method']:6} {f['path']} -> {f['status']} {f['resp'][:160]}")
# Victim state sanity: the order must still be PENDING and unpaid after the attack
o = req("GET", f"/v1/pos/orders/{order}", A)[1]
print("victim order after probe:", o.get("status"), "paid", o.get("paidPesewas"))
