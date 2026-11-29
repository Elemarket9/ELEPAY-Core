#!/usr/bin/env python3
"""Adversarial KDS probe: kitchen firing races, bump races between tablets, voided-order firing, sync edge cases."""
import json, uuid, urllib.request, urllib.error, time, threading, hmac, hashlib

__import__("os").makedirs("target", exist_ok=True)
BASE = __import__("os").environ.get("ELEPAY_URL", "http://127.0.0.1:8080")
S = uuid.uuid4().hex[:6]
RESULTS = []


def req(method, path, token=None, body=None, key=None, secret=None):
    h = {"Accept": "application/json"}
    data = b""
    if body is not None:
        data = json.dumps(body, separators=(",", ":")).encode()
        h["Content-Type"] = "application/json"
    if token:
        h["Authorization"] = "Bearer " + token
    if method != "GET" and not key:
        h["Idempotency-Key"] = str(uuid.uuid4())
    if key:
        h["X-Elepay-Api-Key"] = key
        if method != "GET" and secret:
            ts, nonce = str(int(time.time())), str(uuid.uuid4())
            p, _, q = path.partition("?")
            canon = canon_v2([ts, method, p, q, nonce, "", data.decode()])
            h.update({"X-Elepay-Timestamp": ts, "X-Elepay-Nonce": nonce, "X-Elepay-Signature-Version": "2",
                      "X-Elepay-Signature": hmac.new(secret.encode(), canon.encode(), hashlib.sha256).hexdigest()})
    for attempt in range(6):
        r = urllib.request.Request(BASE + path, data=data if body is not None else None, headers=h, method=method)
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


def canon_v2(fields):
    return "elepay-request:v2" + "".join(f":{len((f or '').encode())}:{f or ''}" for f in fields)


def check(name, cond, evidence):
    RESULTS.append((name, bool(cond), evidence))
    print(("PASS " if cond else "FAIL ") + name + ("" if cond else f"  <- {evidence}"))


def tok(sub, roles=()):
    return req("POST", "/dev/token", body={"subject": sub, "roles": list(roles)})[1]["accessToken"]


ops = tok(f"ops-{S}", ["ops"])
A = tok(f"owner-{S}")
m = req("POST", "/v1/merchants", A, {"legalName": f"Kitchen {S}", "tradingName": f"Kitchen {S}", "kind": "merchant", "contactPhone": "0241234567"})[1]["id"]
req("POST", f"/v1/ops/merchants/{m}/review", ops, {"decision": "approve"})
code = req("GET", f"/v1/merchants/{m}", A)[1]["merchantCode"]
station = req("POST", "/v1/restaurant/kds/stations", A, {"merchantId": m, "name": "Hot", "isDefault": True})[1]["id"]


def pair(name):
    pc = req("POST", "/v1/restaurant/kds/devices/pairing-codes", A, {"merchantId": m})[1]
    return req("POST", "/v1/public/kitchen/pair", None, {"merchantCode": code, "code": pc["code"], "deviceName": name})[1]


tab1, tab2 = pair("tab1"), pair("tab2")
req("POST", "/v1/pos/cashiers/register", A, {"merchantId": m, "name": "Boss", "pin": "9137", "badgeNumber": f"M{S}", "role": "manager", "isManager": True})
VOID = {"reason": "customer left", "managerBadgeNumber": f"M{S}", "managerPin": "9137"}


def item(name="Jollof", qty=1):
    return {"variantId": None, "itemName": name, "quantity": qty, "unitPricePesewas": 2000, "discountPesewas": 0, "taxPesewas": 0, "course": "MAIN"}


def order(items=None, typ="DINE_IN"):
    return req("POST", "/v1/pos/orders", A, {"merchantId": m, "orderType": typ, "items": items or [item()],
                                             "discountPesewas": 0, "taxPesewas": 0, "tipPesewas": 0})[1]


def sync(dev, since=0, extra=""):
    return req("GET", f"/v1/restaurant/kds/sync?merchantId={m}&since={since}{extra}", key=dev["apiKey"])


# 1. Concurrent Send-to-Kitchen from two tills must create exactly one ticket per round
o = order([item(), item("Kelewele")])
res = []
def fire():
    res.append(req("POST", f"/v1/pos/orders/{o['id']}/fire-kds", A, {})[0])
th = [threading.Thread(target=fire) for _ in range(10)]
[t.start() for t in th]; [t.join() for t in th]
st, s = sync(tab1)
tickets = [v for v in s["tickets"] if v["ticket"]["orderId"] == o["id"]]
check("10 concurrent fire-kds -> exactly one ticket, no duplicated items",
      len(tickets) == 1 and len(tickets[0]["items"]) == 2, (res, len(tickets), [len(t["items"]) for t in tickets]))
tid = tickets[0]["ticket"]["id"] if tickets else None

# 2. Two tablets bump the same ticket at once from the same state -> only one advance applies
out = []
def bump(dev):
    out.append(req("POST", f"/v1/restaurant/kds/tickets/{tid}/advance", body={"from": "NEW", "actionId": str(uuid.uuid4())}, key=dev["apiKey"], secret=dev["signingSecret"]))
th = [threading.Thread(target=bump, args=(d,)) for d in (tab1, tab2, tab1, tab2)]
[t.start() for t in th]; [t.join() for t in th]
applied = [r for r in out if r[0] == 200 and r[1].get("applied")]
st, s = sync(tab1)
now = next(v for v in s["tickets"] if v["ticket"]["id"] == tid)["ticket"]["status"]
check("simultaneous bumps from two tablets apply once (NEW -> PREPARING, not READY)", len(applied) == 1 and now == "PREPARING", ([r[0] for r in out], len(applied), now))

# 3. Voided order: items not yet sent must never reach the kitchen afterwards
o = order()
vs, vr = req("POST", f"/v1/pos/orders/{o['id']}/void", A, VOID)
assert vs == 200 and vr["status"] == "VOIDED", (vs, vr)
st, r = req("POST", f"/v1/pos/orders/{o['id']}/fire-kds", A, {})
st2, s = sync(tab1)
live = [v for v in s["tickets"] if v["ticket"]["orderId"] == o["id"] and v["ticket"]["status"] not in ("CANCELLED",)]
check("fire-kds on a VOIDED order creates no live kitchen ticket", not live and st >= 300, (st, r, len(live)))

# 4. Void after firing cancels the live ticket on the KDS
o = order()
t = req("POST", f"/v1/pos/orders/{o['id']}/fire-kds", A, {})[1]
cur = sync(tab1)[1]["cursor"]
vs, vr = req("POST", f"/v1/pos/orders/{o['id']}/void", A, VOID)
assert vs == 200 and vr["status"] == "VOIDED", (vs, vr)
st, s = sync(tab1, since=cur)
v = next((v for v in s["tickets"] if v["ticket"]["id"] == t["id"]), None)
check("voiding an order cancels its open kitchen ticket", v and v["ticket"]["status"] == "CANCELLED", v and v["ticket"]["status"])

# 5. Sync cursor edge cases
st, r = sync(tab1, since=-5)
check("sync with negative cursor is handled (no 5xx)", st < 500, (st, str(r)[:120]))
st, r = sync(tab1, since=10**18)
check("sync with huge cursor is handled (overlap window only), no 5xx", st == 200 and r["cursor"] == 10**18, (st, str(r)[:120]))
st, r = req("GET", f"/v1/restaurant/kds/sync?merchantId={m}&since=abc", key=tab1["apiKey"])
check("sync with non-numeric cursor is a 400, not 5xx", 400 <= st < 500, (st, str(r)[:120]))
st, r = sync(tab1, extra=f"&stationId={uuid.uuid4()}")
check("sync with a foreign/unknown stationId is refused or empty (no 5xx)", st < 500, (st, str(r)[:120]))

# 6. Big order (60 items) syncs fully, with paging if any
o = order([item(f"Dish {i}") for i in range(60)])
req("POST", f"/v1/pos/orders/{o['id']}/fire-kds", A, {})
cursor, got, pages = 0, None, 0
while True:
    st, s = sync(tab2, since=cursor)
    pages += 1
    for v in s["tickets"]:
        if v["ticket"]["orderId"] == o["id"]:
            got = v
    cursor = s["cursor"]
    if not s["hasMore"] or pages > 50:
        break
check("60-item ticket arrives complete on the KDS", got and len(got["items"]) == 60, (pages, got and len(got["items"])))

# 7. Bump with a stale 'from' after the ticket moved on is a no-op, not an error loop
st, r = req("POST", f"/v1/restaurant/kds/tickets/{tid}/advance", body={"from": "NEW", "actionId": str(uuid.uuid4())}, key=tab2["apiKey"], secret=tab2["signingSecret"])
check("stale bump returns applied=false (STATUS_CHANGED), status 200", st == 200 and r["applied"] is False, (st, r and r.get("reason")))

# 8. Signed replay: exact same signed request twice (nonce reuse) must be rejected
body = {"from": "PREPARING", "actionId": str(uuid.uuid4())}
path = f"/v1/restaurant/kds/tickets/{tid}/advance"
data = json.dumps(body, separators=(",", ":"))
ts, nonce = str(int(time.time())), str(uuid.uuid4())
sig = hmac.new(tab1["signingSecret"].encode(), canon_v2([ts, "POST", path, "", nonce, "", data]).encode(), hashlib.sha256).hexdigest()
hdr = {"Content-Type": "application/json", "X-Elepay-Api-Key": tab1["apiKey"], "X-Elepay-Timestamp": ts, "X-Elepay-Nonce": nonce,
       "X-Elepay-Signature-Version": "2", "X-Elepay-Signature": sig}
codes = []
for _ in range(2):
    r = urllib.request.Request(BASE + path, data=data.encode(), headers=hdr, method="POST")
    try:
        with urllib.request.urlopen(r) as x:
            codes.append(x.status)
    except urllib.error.HTTPError as e:
        codes.append(e.code)
check("signed request replay (same nonce) is rejected", codes[0] == 200 and codes[1] in (401, 409), codes)

# 9. Revoked tablet is cut off immediately
req("POST", f"/v1/restaurant/kds/devices/{tab2['deviceId']}/revoke?merchantId={m}", A)
st, _ = sync(tab2)
check("revoked tablet gets 401 on sync", st == 401, st)

passed = sum(1 for _, ok, _ in RESULTS if ok)
print(f"\n{passed}/{len(RESULTS)} KDS checks passed")
json.dump([{"name": n, "pass": ok, "evidence": str(e)} for n, ok, e in RESULTS], open("target/kds_probe.json", "w"), indent=1)
