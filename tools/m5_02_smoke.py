"""M5-02 dedicated offline exchanges, handover facts and immutable restart readback.

Usage: python tools/m5_02_smoke.py smoke --run <new-lowercase-tag>
       python tools/m5_02_smoke.py readback --run <same-tag>
Every smoke creates a new BI1M502 instance. Failed or existing runs are never
resumed. Complete responses remain in ignored .dev; public evidence has labels,
statuses and counters only. Readback permits GET requests and preserves fixtures.
"""

import argparse
from contextlib import redirect_stdout
from datetime import datetime, timezone
import io
import json
import re
import sys
from urllib.parse import urlencode
import uuid

from m0_smoke import API, BASE, ROOT, STATE, STORE, request
from m1_01_smoke import write_json


SOURCE = ROOT / ".dev/m2-03-fixture.json"
EVIDENCE = ROOT / "docs/delivery/evidence"
CHECKS, TRACE = [], []
SAVED = FIXTURE = MODE = None
STEP = "load local fixture credentials"
IDS = {"eyeball-exchanges": "id", "carddesigns": "cardDesignId", "cardbatches": "batchId",
       "eyeball-cards": "cardId", "cards": "cardId", "qsos": "qsoId", "parcels": "parcelId"}


def read(target):
    return json.loads(target.read_text(encoding="utf-8"))


def save():
    write_json(FIXTURE, SAVED)


def check(value, label):
    CHECKS.append({"check": label, "status": "pass" if value else "fail", "passed": bool(value)})
    assert value, label
    print("PASS:", label, flush=True)


def base():
    return API + "/instances/" + SAVED["instance"]["callsignId"]


def path(kind, object_id=None):
    return base() + "/" + kind + ("/" + object_id if object_id else "")


def call(method, target, body=None, user=None, statuses=(200,), label="M502 HTTP"):
    if method != "GET":
        assert MODE == "smoke", "readback permits GET requests only"
        own = SAVED.get("instance") and target.startswith(base() + "/")
        creating = (method == "POST" and target == API + "/instances" and body
                    and body.get("callsign") == "BI1M502" and "instance" not in SAVED)
        denied_raw = target.startswith(STORE + "/") and statuses == (403,) and user is not None
        assert own or creating or denied_raw, "write outside dedicated fixture refused"
    with redirect_stdout(io.StringIO()):
        status, response = request(method, target, body, user=user)
    TRACE.append({"method": method, "path": target, "request": body, "response": response,
                  "status": status, "actor": user["name"] if user else None, "label": label})
    CHECKS.append({"check": label, "status": status, "passed": status in statuses})
    if status not in statuses:
        if MODE == "smoke":
            SAVED["httpFailure"] = {"step": STEP, "label": label, "status": status, "response": response}
            save()
        raise AssertionError(label + ": unexpected HTTP status")
    print("PASS:", label, flush=True)
    return response


def create(user, resource, **body):
    value = call("POST", path(resource), {"requestId": str(uuid.uuid4()), **body}, user,
                 (201,), "create dedicated " + resource)
    remember(resource, value)
    return value


def remember(kind, value):
    object_id = value[IDS[kind]]
    SAVED["targets"].append(path("cards" if kind == "eyeball-cards" else kind, object_id))
    SAVED["auditIds"].append(object_id)
    save()


def get(user, kind, object_id):
    return call("GET", path(kind, object_id), user=user, label="read complete " + kind)


def fields(**changes):
    return {"stationCallsign": "BI1M502/P", "call": "JA1M502", "exchangeDate": "2026-10-26",
            "exchangeTime": "12:34", "location": "私有交换地点M502", "message": "独立卡面留言M502", **changes}


def offline(**changes):
    return {"occasion": "线下场合M502", "ownGiving": "UNKNOWN", "partnerGiving": "UNKNOWN",
            "note": "后台登记备注M502", **changes}


def stock(owner, qsl=1, online=1, local=3):
    value = get(owner, "cardbatches", SAVED["batchId"])
    check(tuple(value[key] for key in ("totalQuantity", "initialAvailable", "occupied", "qslOccupied",
          "onlineEyeballOccupied", "offlineEyeballOccupied", "available", "anomaly"))
          == (10, 8, qsl + online + local, qsl, online, local, 8 - qsl - online - local, False),
          "three derived occupancy categories sum to physical stock")
    return value


def summary(user, pending, handed, unknown, released=0):
    value = call("GET", path("cards/eyeball-summary") + "?" + urlencode({"exchangeId": SAVED["exchangeId"]}),
                 user=user, label="read instance-scoped handover summary")
    check(value == {"exchangeId": SAVED["exchangeId"], "unreleased": pending + handed + unknown,
                    "notHandedOver": pending, "handedOver": handed, "unknown": unknown, "released": released},
          "summary distinguishes each card and includes hidden unreleased facts")
    return value


def listing(user, delivery, expected, hidden=False):
    target = path("cards/deleted" if hidden else "cards") + "?" + urlencode({"delivery": delivery, "size": 100})
    value = call("GET", target, user=user, label="filter cards by " + delivery)
    check(value["total"] == len(expected) and {row["cardId"] for row in value["items"]} == set(expected),
          "delivery filtering returns exactly the expected physical cards")


def handover(user, card, status, date=None, time=None, statuses=(200,), version=None):
    return call("POST", path("cards", card["cardId"]) + "/handover", {
        "version": card["version"] if version is None else version, "status": status, "date": date, "time": time},
        user, statuses, "record or validate explicit handover fact")


def action(user, card, name):
    body = {"version": card["version"]}
    if name.startswith("return"):
        body["requestId"] = str(uuid.uuid4())
    if name == "complete":
        body["method"] = "HANDWRITTEN"
    return call("POST", path("cards", card["cardId"]) + "/" + name, body, user, label="card action " + name)


def note(user, card, text):
    target = path("cards", card["cardId"]) + "/note"
    value = call("PUT", target, {"version": card["version"], "text": text}, user, label="write independent card note")
    check(value["text"] == text, "independent note persists without changing handover")
    if target not in SAVED["targets"]:
        SAVED["targets"].append(target)
        save()
    return get(user, "cards", card["cardId"])


def grant(owner, operator, current=None, level="OPERATE"):
    if current is None:
        return call("POST", path("grants"), {"requestId": str(uuid.uuid4()), "username": operator["name"],
            "p01": "READ", "p02": "READ", "p03": level}, owner, (201,), "grant only dedicated instance P03")
    return call("PUT", path("grants", current["grantId"]), {
        **{key: current[key] for key in ("version", "active", "p01", "p02")}, "p03": level},
        owner, label="change only dedicated instance grant to read-only")


def audits(owner, object_id):
    rows = []
    for date in sorted(set(SAVED["auditDates"] + [datetime.now(timezone.utc).date().isoformat()])):
        page = 1
        while True:
            value = call("GET", base() + "/audit?" + urlencode({"date": date, "objectId": object_id,
                         "page": page, "size": 100}), user=owner, label="read private object audit page")
            rows.extend(value["items"])
            if page * 100 >= value["total"]:
                break
            page += 1
    check(len(rows) == len({row["id"] for row in rows}), "audit identities remain unique")
    return rows


def freeze(owner):
    return {target: call("GET", target, user=owner, label="freeze complete business response") for target in SAVED["targets"]}


def smoke(owner, operator, admin, foreign_id):
    global STEP
    STEP = "new independent instance and strict offline source input"
    SAVED["instance"] = call("POST", API + "/instances", {"requestId": str(uuid.uuid4()), "callsign": "BI1M502"},
                             owner, (201,), "create independent BI1M502 instance")
    SAVED["targets"].append(base())
    save()
    call("GET", path("eyeball-exchanges"), user=operator, statuses=(403,), label="unshared operator denied")
    shared = grant(owner, operator)
    original = {"requestId": str(uuid.uuid4()), "source": None, "fields": fields(), "kind": "OFFLINE", "offline": offline()}
    invalids = [{**original, "source": "wrong online source"}, {**original, "offline": offline(occasion=" ")},
                {**original, "fields": fields(exchangeDate=None)}, {**original, "fields": fields(exchangeTime=None)},
                {**original, "fields": fields(call=None)}, {**original, "fields": fields(stationCallsign=None)},
                {**original, "kind": 0}, {**original, "kind": "0"},
                {**original, "offline": offline(ownGiving=0)}, {**original, "offline": offline(partnerGiving=0)},
                {**original, "offline": offline(ownGiving="0")}, {**original, "offline": offline(partnerGiving="0")}]
    for invalid in invalids:
        call("POST", path("eyeball-exchanges"), {**invalid, "requestId": str(uuid.uuid4())}, owner, (400,),
             "invalid offline facts or enum coercion rejected")
    exchange = call("POST", path("eyeball-exchanges"), original, operator, (201,), "P03 creates offline source")
    remember("eyeball-exchanges", exchange)
    eid = SAVED["exchangeId"] = exchange["id"]
    history = create(owner, "eyeball-exchanges", source=None, fields=fields(), kind="OFFLINE",
                     offline=offline(ownGiving="GIVEN", partnerGiving=None))
    partner = create(owner, "eyeball-exchanges", source=None, fields=fields(), kind="OFFLINE",
                     offline=offline(ownGiving=None, partnerGiving="GIVEN"))
    check(history["offline"]["partnerGiving"] == partner["offline"]["ownGiving"] == "UNKNOWN",
          "omitted direction remains unknown independently of other side giving")
    online = create(owner, "eyeball-exchanges", source="线上独立来源M502", fields=fields())
    for current in (exchange, history, partner):
        value = call("GET", path("cards/eyeball-summary") + "?" + urlencode({"exchangeId": current["id"]}), user=owner)
        check(sum(value[key] for key in ("unreleased", "released")) == 0, "historical and partner-only declarations create no physical cards")
    SAVED["targets"].extend(path("cards/eyeball-summary") + "?" + urlencode({"exchangeId": value["id"]})
                            for value in (history, partner))
    check(call("GET", path("qsos"), user=owner)["total"] == 0
          and call("GET", path("activities"), user=owner)["total"] == 1, "source declarations create no QSO or activity")
    filtered = call("GET", path("eyeball-exchanges") + "?kind=OFFLINE&page=1&size=1", user=operator)
    check(filtered["total"] == 3 and len(filtered["items"]) == 1
          and not ({"source", "note", "fields", "location", "message"} & filtered["items"][0].keys()),
          "source kind filtering paginates without disclosing private notes")
    call("PUT", path("eyeball-exchanges", eid), {"version": exchange["version"], "source": None, "fields": fields()},
         owner, (400,), "offline source cannot convert to online")
    call("PUT", path("eyeball-exchanges", online["id"]), {"version": online["version"], "source": None,
         "fields": fields(), "offline": offline()}, owner, (400,), "online source cannot convert to offline")
    call("GET", API + "/instances/" + foreign_id + "/eyeball-exchanges/" + eid, user=owner, statuses=(404,), label="source instance isolation")
    call("GET", API + "/instances/" + foreign_id + "/cards/eyeball-summary?" + urlencode({"exchangeId": eid}),
         user=owner, statuses=(404,), label="source aggregate cannot cross instance boundary")
    for method, target in (("POST", STORE + "/eyeballexchanges"), ("PUT", STORE + "/eyeballexchanges/" + eid)):
        call(method, target, {}, owner, (403,), "raw Extension write cannot bypass source rules")
    STEP = "mixed stock and three independent offline cards"
    design = create(owner, "carddesigns", name="M502 mixed", purpose="BOTH", enabled=True, qsoCapacity=1, designVersion="1")
    batch = create(owner, "cardbatches", cardDesignId=design["cardDesignId"], name="M502 mixed",
                   totalQuantity=10, initialAvailable=8, enabled=True)
    SAVED["batchId"] = batch["batchId"]
    save()
    stock(owner, 0, 0, 0)
    commands = [{"requestId": str(uuid.uuid4()), "batchId": batch["batchId"], "exchangeId": eid,
                 "exchangeVersion": exchange["version"], "designVersion": design["version"], "batchVersion": batch["version"]}
                for _ in range(3)]
    cards = []
    for command in commands:
        card = call("POST", path("eyeball-cards"), command, operator, (201,), "create one offline physical card")
        remember("eyeball-cards", card)
        cards.append(card)
    check(all(card["type"] == "EYEBALL_OFFLINE" and card["eyeball"]["occasion"] == offline()["occasion"]
          and card["currentQsoIds"] == card["qsoSnapshots"] == [] and card["handover"]["status"] == "NOT_HANDED_OVER"
          and card["handover"]["date"] is card["handover"]["time"] is None for card in cards),
          "new offline cards freeze occasion and start explicitly not handed over")
    online_body = {**commands[0], "exchangeId": online["id"], "exchangeVersion": online["version"]}
    online_card = create(owner, "eyeball-cards", **{key: value for key, value in online_body.items() if key != "requestId"})
    qso = create(owner, "qsos", activityId=SAVED["instance"]["defaultActivity"]["activityId"], qsoDate="2026-10-26",
                 timeOn="09:01", stationCallsign="BI1M502", call="JA1M502", mode="SSB", band="20m", freq="14.250", myCity="M502", qth="M502")
    qsl = create(owner, "cards", batchId=batch["batchId"], qsoIds=[qso["qsoId"]])
    stock(owner)
    summary(owner, 3, 0, 0)
    type_page = call("GET", path("cards") + "?type=EYEBALL_OFFLINE&page=1&size=2", user=owner)
    check(type_page["total"] == 3 and len(type_page["items"]) == 2
          and all(row["type"] == "EYEBALL_OFFLINE" for row in type_page["items"]), "offline card type filters before pagination")
    listing(owner, "OFFLINE_PENDING", [card["cardId"] for card in cards])
    listing(owner, "UNPACKED", [online_card["cardId"], qsl["cardId"]])
    STEP = "source and face occasion corrections stay independent"
    changed = call("PUT", path("eyeball-exchanges", eid), {"version": exchange["version"], "source": None,
        "fields": fields(), "offline": offline(occasion="更正来源场合M502", note="更正后台备注M502")}, owner)
    check(all(get(owner, "cards", card["cardId"]) == card for card in cards), "source correction never rewrites old card occasion")
    check(call("POST", path("eyeball-exchanges"), original, operator, (201,)) == changed, "source creation replay preserves correction")
    first = call("PUT", path("cards", cards[0]["cardId"]) + "/eyeball", {"version": cards[0]["version"],
        "fields": fields(message="独立卡面更正M502"), "occasion": "独立卡面场合M502"}, operator)
    check(get(owner, "eyeball-exchanges", eid) == changed and get(owner, "cards", cards[1]["cardId"]) == cards[1],
          "card occasion and message edits do not change source or sibling")
    check(call("POST", path("eyeball-cards"), commands[0], operator, (201,)) == first, "card creation replay preserves edited snapshot and one occupancy")
    call("PUT", path("cards", first["cardId"]) + "/eyeball", {"version": first["version"], "fields": fields()}, owner,
         (400,), "offline card requires its own occasion on every edit")
    call("GET", API + "/instances/" + foreign_id + "/cards/" + first["cardId"], user=owner, statuses=(404,), label="card instance isolation")
    STEP = "actual handover requires production and immutable explicit UTC facts"
    handover(operator, first, "HANDED_OVER", "2026-10-26", "13:14", (409,))
    first = action(owner, first, "complete")
    call("POST", path("parcels"), {"requestId": str(uuid.uuid4()), "cardId": first["cardId"], "cardVersion": first["version"],
         "recipientCallsign": "JA1M502", "recipient": "收件人", "address": "地址"}, owner, (409,), "made active offline card cannot enter postal parcel")
    made_version = first["version"]
    for date, time in ((None, "13:14"), ("2026-02-29", "13:14"), ("2026-10-26", "24:00"), ("2026-10-26", "13:14+08:00")):
        handover(owner, first, "HANDED_OVER", date, time, (400,))
    for status in (0, "0", "UNSUPPORTED"):
        handover(owner, first, status, statuses=(400,))
    handover(owner, first, "UNKNOWN", statuses=(409,), version=0)
    handover(owner, first, "UNKNOWN", "2026-10-26", None, (400,))
    first = handover(operator, first, "HANDED_OVER", "2026-10-26", "13:14:15")
    check(first["handover"]["actor"] == operator["name"] and handover(owner, first, "HANDED_OVER", "2026-10-26", "13:14:15",
          version=made_version) == first, "same handover replay preserves original actor server time and version")
    handover(owner, first, "NOT_HANDED_OVER", statuses=(409,))
    handover(owner, first, "UNKNOWN", statuses=(409,))
    handover(owner, first, "HANDED_OVER", "2026-10-26", "13:14:16", (409,))
    call("POST", path("cards", first["cardId"]) + "/return-to-production", {"version": first["version"], "requestId": str(uuid.uuid4())},
         owner, (409,), "actual handover blocks return of made card")
    listing(owner, "HANDED_OVER", [first["cardId"]])
    summary(owner, 2, 1, 0)
    first = note(owner, first, "已面交后独立说明M502")
    delivered = first["handover"]
    first = action(owner, first, "soft-delete")
    check(first["handover"] == delivered, "soft deletion and note preserve immutable actual handover")
    stock(owner)
    STEP = "unknown card can complete but must be verified before content return or release"
    second = handover(operator, cards[1], "UNKNOWN")
    call("PUT", path("cards", second["cardId"]) + "/eyeball", {"version": second["version"], "fields": fields(), "occasion": "场合"},
         owner, (409,), "unknown freezes card face")
    call("POST", path("cards", second["cardId"]) + "/release", {"version": second["version"]}, owner, (409,), "unknown freezes creation-stage release")
    second = action(owner, second, "complete")
    call("POST", path("cards", second["cardId"]) + "/return-to-production", {"version": second["version"], "requestId": str(uuid.uuid4())},
         owner, (409,), "unknown freezes return even after production")
    summary(owner, 1, 1, 1)
    listing(owner, "OFFLINE_UNKNOWN", [second["cardId"]])
    second = note(owner, second, "未知仍可说明M502")
    second = handover(owner, second, "NOT_HANDED_OVER")
    for name in ("return-to-production", "return-to-creation", "release"):
        second = action(owner, second, name)
    check(second["released"] and second["currentExchangeId"] is None and len(second["returnHistory"]) == 2,
          "verified card releases once while retaining source and return history")
    stock(owner, local=2)
    STEP = "hidden unknown counts remain visible in read-only aggregate and may be verified"
    third = handover(owner, cards[2], "UNKNOWN")
    third = action(owner, third, "soft-delete")
    summary(owner, 0, 1, 1, 1)
    listing(owner, "OFFLINE_UNKNOWN", [third["cardId"]], hidden=True)
    grant(owner, operator, shared, "READ")
    summary(operator, 0, 1, 1, 1)
    call("GET", path("cards", third["cardId"]), user=operator, statuses=(403,), label="read-only user cannot inspect hidden card content")
    handover(operator, third, "NOT_HANDED_OVER", statuses=(403,))
    call("POST", path("eyeball-exchanges"), {**original, "requestId": str(uuid.uuid4())}, operator,
         (403,), "read-only sharing cannot create offline declaration")
    third = handover(owner, third, "NOT_HANDED_OVER")
    check(third["deleted"] and third["currentExchangeId"] == eid, "verification does not unhide or release card")
    summary(operator, 1, 1, 0, 1)
    stock(owner, local=2)
    STEP = "offline packing rejected while online and QSL retain direct post workflow"
    for card in (online_card, qsl):
        handover(owner, card, "UNKNOWN", statuses=(409,))
        made = action(owner, card, "complete")
        parcel = create(owner, "parcels", cardId=made["cardId"], cardVersion=made["version"], recipientCallsign="JA1M502",
                        recipient="普通邮寄收件人M502", address="人工核对地址M502", country=None, postalCode=None)
        call("POST", path("parcels", parcel["parcelId"]) + "/dispatch", {"version": parcel["version"], "method": "POST", "trackingNumber": None}, owner)
        check(get(owner, "cards", made["cardId"]) == made, "direct-post workflow preserves online or QSL card")
    check(get(owner, "qsos", qso["qsoId"]) == qso and get(owner, "eyeball-exchanges", eid) == changed,
          "all handover actions preserve source declarations and real QSO")
    call("GET", path("cards", first["cardId"]) + "/status", user=admin, label="superadmin can inspect dedicated handover status")
    STEP = "freeze complete objects inventory summaries and immutable audit entries"
    SAVED["targets"].extend([path("cards/eyeball-summary") + "?" + urlencode({"exchangeId": eid}),
                             path("cards", first["cardId"]) + "/status"])
    SAVED["auditDates"] = sorted(set(SAVED["auditDates"] + [datetime.now(timezone.utc).date().isoformat()]))
    SAVED["snapshot"] = freeze(owner)
    SAVED["audits"] = {object_id: audits(owner, object_id) for object_id in SAVED["auditIds"]}
    check(any(row["action"] == "RECORD_HANDOVER" for row in SAVED["audits"][first["cardId"]]), "actual handover retains dedicated business audit")
    SAVED["complete"] = True
    save()


def main():
    global SAVED, FIXTURE, MODE, STEP
    sys.stdout.reconfigure(encoding="utf-8")
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=("smoke", "readback"))
    parser.add_argument("--run", required=True)
    args = parser.parse_args()
    if not re.fullmatch(r"[a-z0-9-]+", args.run):
        parser.error("--run requires lowercase letters digits or hyphens")
    MODE, FIXTURE = args.mode, ROOT / ".dev" / f"m5-02-{args.run}-fixture.json"
    passed = new_fixture = False
    try:
        state, source = read(STATE), read(SOURCE)
        assert state["base"] == source["base"] == BASE == "http://127.0.0.1:8091"
        owner, operator = (source["users"][key] for key in ("owner", "operator"))
        if MODE == "smoke":
            assert not FIXTURE.exists(), "existing run cannot be reused"
            SAVED = {"base": BASE, "run": args.run, "complete": False, "targets": [], "auditIds": [],
                     "auditDates": [datetime.now(timezone.utc).date().isoformat()]}
            save()
            new_fixture = True
            smoke(owner, operator, state["admin"], source["instanceId"])
        else:
            SAVED = read(FIXTURE)
            assert SAVED["base"] == BASE and SAVED["run"] == args.run and SAVED["complete"]
            STEP = "read back frozen complete business objects"
            for target, value in freeze(owner).items():
                check(value == SAVED["snapshot"][target], "all frozen fields and versions survive restart")
            stock(owner, local=2)
            summary(owner, 1, 1, 0, 1)
            for object_id, previous in SAVED["audits"].items():
                current = {row["id"]: row for row in audits(owner, object_id)}
                check(all(current.get(row["id"]) == row for row in previous), "frozen original business audit remains unchanged")
        passed = True
    except Exception as error:
        CHECKS.append({"check": "failure in " + STEP, "status": "fail", "passed": False})
        if new_fixture:
            SAVED["failure"] = {"step": STEP, "type": type(error).__name__, "message": str(error)}
            save()
        print("FAIL:", MODE, type(error).__name__, flush=True)
    finally:
        passed = passed and bool(CHECKS) and all(row["passed"] for row in CHECKS)
        stamp = datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%S%fZ")
        private_path = ROOT / ".dev" / f"m5-02-{args.run}-{MODE}-{stamp}.json"
        private_path.parent.mkdir(parents=True, exist_ok=True)
        write_json(private_path, {"mode": MODE, "run": args.run, "passed": passed, "step": STEP, "trace": TRACE})
        EVIDENCE.mkdir(parents=True, exist_ok=True)
        output = EVIDENCE / f"m5-02-http-{MODE}-{args.run}.json"
        if output.exists():
            output = output.with_name(output.stem + "-" + stamp + ".json")
        write_json(output, {"mode": MODE, "run": args.run, "checks": CHECKS, "checkCount": len(CHECKS),
                            "passedCheckCount": sum(row["passed"] for row in CHECKS), "passed": passed})
    if not passed:
        raise SystemExit(1)


if __name__ == "__main__":
    main()
