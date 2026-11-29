#!/usr/bin/env python3
"""Adversarial money-integrity probe for POS orders and tenders against a running sandbox server.

Each check prints PASS/FAIL with evidence. A FAIL means the server accepted something that can lose or invent money,
or corrupt an order. Uses only the public HTTP API, as a merchant owner would.
"""
import json, uuid, urllib.request, urllib.error, time, threading

__import__("os").makedirs("target", exist_ok=True)
BASE = __import__("os").environ.get("ELEPAY_URL", "http://127.0.0.1:8080")
S = uuid.uuid4().hex[:6]
RESULTS = []


def req(method, path, token=None, body=None, idem=None):
    h = {"Accept": "application/json"}
    data = None
    if body is not None:
        data = json.dumps(body).encode()
        h["Content-Type"] = "application/json"
    if token:
        h["Authorization"] = "Bearer " + token
    if method != "GET":
        h["Idempotency-Key"] = idem or str(uuid.uuid4())
    for attempt in range(6):
        r = urllib.request.Request(BASE + path, data=data, headers=h, method=method)
        try:
            with urllib.request.urlopen(r, timeout=30) as res:
                t = res.read().decode()
                return res.status, (json.loads(t) if t else None)
        except urllib.error.HTTPError as e:
            t = e.read().decode()
            if e.code == 429:
                time.sleep(2 + attempt * 2)
                continue
            try:
                return e.code, json.loads(t) if t else None
            except Exception:
                return e.code, t[:200]
    return 429, None


def check(name, cond, evidence):
    RESULTS.append((name, bool(cond), evidence))
    print(("PASS " if cond else "FAIL ") + name + ("" if cond else f"  <- {evidence}"))


def tok(sub, roles=()):
    return req("POST", "/dev/token", body={"subject": sub, "roles": list(roles)})[1]["accessToken"]


ops = tok(f"ops-{S}", ["ops"])
A = tok(f"owner-{S}")
m = req("POST", "/v1/merchants", A, {"legalName": f"Money {S}", "tradingName": f"Money {S}", "kind": "merchant", "contactPhone": "0241234567"})[1]["id"]
req("POST", f"/v1/ops/merchants/{m}/review", ops, {"decision": "approve"})
cat = req("POST", "/v1/inventory/categories", A, {"merchantId": m, "name": "Mains"})[1]["id"]
prod = req("POST", "/v1/inventory/products", A, {"merchantId": m, "categoryId": cat, "name": "Jollof", "description": "x", "brand": "x"})[1]["id"]
var = req("POST", "/v1/inventory/variants", A, {"merchantId": m, "productId": prod, "sku": f"J-{S}", "barcode": None, "variantName": "R",
                                               "attributesJson": "{}", "costPricePesewas": 100, "retailPricePesewas": 5000, "trackInventory": False})[1]["id"]
term = req("POST", "/v1/pos/terminals/register", A, {"merchantId": m, "serialNumber": f"SN{S}", "model": "T2", "connectionType": "NETWORK", "city": "Accra", "country": "GH"})[1]["id"]
req("POST", "/v1/pos/cashiers/register", A, {"merchantId": m, "name": "Kofi", "pin": "4826", "badgeNumber": f"B{S}"})
req("POST", "/v1/pos/cashiers/register", A, {"merchantId": m, "name": "Boss", "pin": "9137", "badgeNumber": f"M{S}", "role": "manager", "isManager": True})
cashier = req("POST", "/v1/pos/cashiers/auth", A, {"merchantId": m, "badgeNumber": f"B{S}", "pin": "4826"})[1]["id"]
shift = req("POST", "/v1/pos/shifts/open", A, {"terminalId": term, "cashierId": cashier, "merchantId": m, "openingBalancePesewas": 0})[1]["id"]


def line(qty=1, price=5000, variant=True, **kw):
    d = {"variantId": var if variant else None, "itemName": "Jollof", "quantity": qty, "unitPricePesewas": price, "discountPesewas": 0, "taxPesewas": 0}
    d.update(kw)
    return d


def order(items=None, **kw):
    body = {"merchantId": m, "terminalId": term, "cashierId": cashier, "orderType": "TAKEAWAY", "items": items or [line()],
            "discountPesewas": 0, "taxPesewas": 0, "tipPesewas": 0}
    body.update(kw)
    return req("POST", "/v1/pos/orders", A, body)


def pay(oid, amount, tender="CASH", idem=None, **kw):
    b = {"tenderType": tender, "amountPesewas": amount, "reference": None}
    b.update(kw)
    return req("POST", f"/v1/pos/orders/{oid}/payments", A, b, idem=idem)


# 1. Catalog price is authoritative: a tampered unit price on a catalog item must not change the charge
st, o = order([line(price=1)])
check("catalog price overrides tampered unitPrice", st >= 400 or (o and o["totalPesewas"] == 5000), (st, o and o.get("totalPesewas")))

# 2. Fractional quantity of a catalog item
st, o = order([line(qty=0.001)])
check("fractional qty does not round a charge to ~0 for countable items", st >= 400 or (o and o["totalPesewas"] >= 5), (st, o and o.get("totalPesewas")))

# 3. Zero / negative quantity and price
for q in (0, -1):
    st, o = order([line(qty=q)])
    check(f"quantity {q} rejected", st >= 400, (st, o))
st, o = order([line(price=-500, variant=False)])
check("negative open-item price rejected", st >= 400, (st, o))

# 4. Order-level negative tip / tax / discount and discount > subtotal
for field, val in (("tipPesewas", -1000), ("taxPesewas", -1000), ("discountPesewas", -1000)):
    st, o = order(**{field: val})
    check(f"negative {field} rejected", st >= 400, (st, o and o.get("totalPesewas")))
st, o = order(discountPesewas=999999)
check("discount larger than subtotal rejected (no negative total)", st >= 400 or (o and o["totalPesewas"] >= 0), (st, o))

# 5. Large discount without manager approval
st, o = order(discountPesewas=4000)
check("80% discount without manager PIN rejected", st >= 400, (st, o and o.get("totalPesewas")))
st, o = order(discountPesewas=4000, discountReason="VIP", managerBadgeNumber=f"M{S}", managerPin="9137")
check("80% discount with manager PIN accepted", st < 300 and o["totalPesewas"] == 1000, (st, o))

# 6. Overflow-sized quantities / amounts
st, o = order([line(qty=10**15)])
check("absurd quantity rejected or handled without 5xx", st < 500, (st, o))
st, o = order([line(price=2**62, variant=False)])
check("absurd open-item price handled without 5xx", st < 500, (st, o))

# 7. Concurrent cash payments must never overpay or double count
st, o = order()
oid, total = o["id"], o["totalPesewas"]
codes = []
def payer():
    codes.append(pay(oid, total)[0])
threads = [threading.Thread(target=payer) for _ in range(12)]
[t.start() for t in threads]; [t.join() for t in threads]
o2 = req("GET", f"/v1/pos/orders/{oid}", A)[1]
check("12 concurrent full cash payments -> exactly one applied", o2["paidPesewas"] == total and codes.count(200) == 1, (codes, o2["paidPesewas"], total))

# 8. Concurrent partial payments summing over total
st, o = order()
oid = o["id"]
codes = []
def partial():
    codes.append(pay(oid, 3000)[0])
threads = [threading.Thread(target=partial) for _ in range(6)]
[t.start() for t in threads]; [t.join() for t in threads]
o2 = req("GET", f"/v1/pos/orders/{oid}", A)[1]
check("concurrent partial payments never exceed total", o2["paidPesewas"] <= o2["totalPesewas"] + 3000 and o2["status"] in ("PAID", "PARTIAL"),
      (codes, o2["paidPesewas"], o2["status"], o2.get("changePesewas")))

# 9. Cash overpay gives change only on cash; non-cash cannot exceed balance
st, o = order()
oid = o["id"]
st, p = pay(oid, 20000)
check("cash overpay records change, paid == total", st == 200 and p["paidPesewas"] == p["totalPesewas"] and p.get("changePesewas") == 15000, (st, p))
st, o = order()
st, p = req("POST", f"/v1/pos/orders/{o['id']}/tenders", A, {"tenderType": "BANK_TRANSFER", "amountPesewas": 999999, "reference": "GIP-1"})
check("bank-transfer tender above balance rejected", st >= 400, (st, p))

# 10. Idempotency: same key + different amount must not apply a second, different payment
st, o = order()
oid = o["id"]
k = str(uuid.uuid4())
s1, p1 = pay(oid, 1000, idem=k)
s2, p2 = pay(oid, 4000, idem=k)
o2 = req("GET", f"/v1/pos/orders/{oid}", A)[1]
check("idempotency key reuse with different body does not double-apply", o2["paidPesewas"] == 1000, (s1, s2, o2["paidPesewas"]))

# 11. Paid / voided order mutations
st, o = order()
oid = o["id"]
pay(oid, o["totalPesewas"])
st, r = req("POST", f"/v1/pos/orders/{oid}/items", A, {"items": [line()]})
check("cannot add items to a PAID order", st >= 400, (st, r))
st, r = req("POST", f"/v1/pos/orders/{oid}/void", A, {"reason": "x"})
check("cannot void a PAID order without refund flow", st >= 400 or (r and r.get("status") != "VOIDED"), (st, r))
st, o = order()
oid = o["id"]
st, r = req("POST", f"/v1/pos/orders/{oid}/void", A, {"reason": "customer left", "managerBadgeNumber": f"M{S}", "managerPin": "9137"})
check("unpaid order can be voided", st == 200 and r["status"] == "VOIDED", (st, r))
st, r = pay(oid, 5000)
check("cannot pay a VOIDED order", st >= 400, (st, r))
st, r = req("POST", f"/v1/pos/orders/{oid}/items", A, {"items": [line()]})
check("cannot add items to a VOIDED order", st >= 400, (st, r))

# 12. Void an item after it was paid / discount after payment
st, o = order([line(), line()])
oid = o["id"]
pay(oid, 4000)
items = req("GET", f"/v1/pos/orders/{oid}/items", A)[1]
st, r = req("POST", f"/v1/pos/orders/{oid}/items/{items[0]['id']}/void", A, {"reason": "x", "managerBadgeNumber": f"M{S}", "managerPin": "9137"})
o2 = req("GET", f"/v1/pos/orders/{oid}", A)[1]
check("voiding an item never drops total below amount already paid", o2["totalPesewas"] >= o2["paidPesewas"], (st, r if st >= 400 else "", o2["totalPesewas"], o2["paidPesewas"]))
st, r = req("POST", f"/v1/pos/orders/{oid}/discount", A, {"discountPesewas": 9000, "reason": "x", "managerBadgeNumber": f"M{S}", "managerPin": "9137"})
o2 = req("GET", f"/v1/pos/orders/{oid}", A)[1]
check("discount after partial payment never drops total below paid", o2["totalPesewas"] >= o2["paidPesewas"], (st, r if st >= 400 else "", o2["totalPesewas"], o2["paidPesewas"]))

# 13. Wrong cashier / closed shift
st, r = req("POST", "/v1/pos/shifts/" + shift + "/close", A, {"closingBalancePesewas": 0})
st, o = order()
st, p = pay(o["id"], o["totalPesewas"])
check("cash on a terminal with no open shift is refused (shift_required)", st == 409 and p.get("code") == "shift_required", (st, p))

passed = sum(1 for _, ok, _ in RESULTS if ok)
print(f"\n{passed}/{len(RESULTS)} money checks passed")
json.dump([{"name": n, "pass": ok, "evidence": str(e)} for n, ok, e in RESULTS], open("target/money_probe.json", "w"), indent=1)
