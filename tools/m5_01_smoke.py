"""M5-01 isolated HTTP smoke and read-only restart comparison.

Usage: python tools/m5_01_smoke.py smoke --run <new-lowercase-tag>
       python tools/m5_01_smoke.py readback --run <same-tag>
Every smoke uses a new BI1M501 instance. Existing and failed runs are never
resumed. Credentials, responses, image bytes and receipt tokens remain in .dev.
Readback compares frozen facts and old audit entries without replaying writes.
"""

import argparse
import base64
from contextlib import redirect_stdout
from datetime import datetime, timezone
import io
import json
import re
import sys
from urllib.parse import urlencode, urlsplit
import urllib.request
import uuid

from m0_smoke import API, BASE, ROOT, STATE, STORE, request
from m1_01_smoke import write_json
from m1_02_smoke import png_fixture, upload_fixture


SOURCE = ROOT / ".dev/m2-03-fixture.json"
EVIDENCE = ROOT / "docs/delivery/evidence"
PUBLIC = "/apis/api.qsl.halo.run/v1alpha1/receipt"
CHECKS = []
TRACE = []
SAVED = FIXTURE = MODE = None
STEP = "load isolated credentials"
IDS = {"carddesigns": "cardDesignId", "cardbatches": "batchId", "cards": "cardId",
       "eyeball-cards": "cardId", "qsos": "qsoId", "eyeball-exchanges": "id", "parcels": "parcelId"}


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


def call(method, target, body=None, user=None, statuses=(200,), label="M501 HTTP"):
    public_read = method == "POST" and target == PUBLIC + "/view"
    if method != "GET" and not public_read:
        assert MODE == "smoke", "readback cannot mutate business facts"
        own = SAVED.get("instance") and target.startswith(base() + "/")
        creating = (method == "POST" and target == API + "/instances"
                    and body.get("callsign") == "BI1M501" and "instance" not in SAVED)
        public_confirm = method == "POST" and target == PUBLIC + "/confirm" and body == SAVED.get("confirmBody")
        denied_raw = target.startswith(STORE + "/") and statuses == (403,) and user is not None
        assert own or creating or public_confirm or denied_raw, "write outside dedicated fixture refused"
    with redirect_stdout(io.StringIO()):
        status, value = request(method, target, body, user=user)
    TRACE.append({"method": method, "path": target, "request": body, "response": value,
                  "status": status, "actor": user["name"] if user else None, "label": label})
    CHECKS.append({"check": label, "status": status, "passed": status in statuses})
    if status not in statuses:
        if MODE == "smoke":
            SAVED["httpFailure"] = {"step": STEP, "label": label, "status": status, "response": value}
            save()
        raise AssertionError(label + ": unexpected HTTP status")
    print("PASS:", label, flush=True)
    return value


def create(owner, kind, **body):
    value = call("POST", path(kind), {"requestId": str(uuid.uuid4()), **body}, owner,
                 (201,), "create isolated " + kind)
    resource = "cards" if kind == "eyeball-cards" else kind
    SAVED["targets"].append(path(resource, value[IDS[kind]]))
    save()
    return value


def get(owner, kind, object_id):
    return call("GET", path(kind, object_id), user=owner, label="read " + kind)


def stock(owner, qsl, eye):
    value = get(owner, "cardbatches", SAVED["batchId"])
    check(tuple(value[key] for key in ("totalQuantity", "initialAvailable", "occupied", "qslOccupied",
          "onlineEyeballOccupied", "available", "anomaly")) == (10, 8, qsl + eye, qsl, eye, 8 - qsl - eye, False),
          "shared inventory preserves exact QSL and eye occupancy")
    return value


def fields(**changes):
    return {"stationCallsign": "BI1M501/P", "call": "JA1M501", "exchangeDate": "2026-10-26",
            "exchangeTime": "23:59:00", "location": "私有地点M501", "message": "私有留言M501", **changes}


def audits(owner, object_id):
    result = []
    for date in sorted(set(SAVED["auditDates"] + [datetime.now(timezone.utc).date().isoformat()])):
        page = 1
        while True:
            value = call("GET", base() + "/audit?" + urlencode({"date": date, "objectId": object_id,
                         "page": page, "size": 100}), user=owner, label="read scoped audit page")
            result.extend(value["items"])
            if page * 100 >= value["total"]:
                break
            page += 1
    check(len(result) == len({row["id"] for row in result}), "audit entries retain unique identities")
    return result


def freeze(owner):
    return {target: call("GET", target, user=owner, label="freeze complete fixture object")
            for target in SAVED["targets"]}


def image_bytes(image):
    url = urlsplit(image["url"])
    assert url.hostname in (None, "localhost", "127.0.0.1") and url.port in (None, 8091)
    assert url.path.startswith("/upload/")
    with urllib.request.urlopen(BASE + url.path, timeout=30) as response:
        assert response.status == 200
        return response.read()


def grant(owner, operator, current=None, level="OPERATE"):
    if current is None:
        value = call("POST", path("grants"), {"requestId": str(uuid.uuid4()), "username": operator["name"],
            "p01": "READ", "p02": "READ", "p03": level}, owner, (201,), "grant P03 on isolated instance")
    else:
        value = call("PUT", path("grants", current["grantId"]), {
            **{name: current[name] for name in ("version", "active", "p01", "p02")}, "p03": level},
            owner, label="change only isolated instance P03 grant")
    SAVED["grant"] = value
    save()
    return value


def smoke(owner, operator, admin, foreign_id):
    global STEP
    STEP = "create new isolated instance and unshared permission boundary"
    SAVED["instance"] = call("POST", API + "/instances", {"requestId": str(uuid.uuid4()),
        "callsign": "BI1M501"}, owner, (201,), "create isolated BI1M501 instance")
    SAVED["targets"].append(base())
    save()
    check(SAVED["instance"]["callsignId"] != foreign_id, "new instance differs from previous fixtures")
    call("GET", path("eyeball-exchanges"), user=operator, statuses=(403,), label="unshared operator cannot list exchanges")
    op_grant = grant(owner, operator)
    STEP = "strict exchange facts without QSO or extra activity"
    for changes in ({"stationCallsign": None}, {"call": " "}, {"exchangeDate": None}, {"exchangeTime": None},
                    {"exchangeDate": "2026-02-29"}, {"exchangeTime": "24:00"}, {"exchangeTime": "12:34+08:00"}):
        call("POST", path("eyeball-exchanges"), {"requestId": str(uuid.uuid4()), "fields": fields(**changes)}, owner,
             (400,), "invalid or incomplete UTC exchange rejected")
    command = {"requestId": str(uuid.uuid4()), "source": "私有来源M501", "fields": fields(stationCallsign=" bi1m501/p ")}
    exchange = call("POST", path("eyeball-exchanges"), command, operator, (201,), "P03 operator creates exchange")
    eid = SAVED["exchangeId"] = exchange["id"]
    SAVED["targets"].append(path("eyeball-exchanges", eid))
    save()
    optional = create(owner, "eyeball-exchanges", source=None, fields=fields(location=None, message=None))
    check(optional["source"] is None and optional["fields"]["location"] is None
          and optional["fields"]["message"] is None,
          "source location and message may remain unknown")
    check(exchange["fields"] == fields(), "exchange callsign normalizes without changing UTC seconds")
    check(call("GET", path("qsos"), user=owner)["total"] == 0
          and call("GET", path("activities"), user=owner)["total"] == 1,
          "exchange creates neither QSO nor extra activity")
    call("GET", API + "/instances/" + foreign_id + "/eyeball-exchanges/" + eid, user=owner,
         statuses=(404,), label="exchange belongs to exactly one instance")
    for method, target in (("POST", STORE + "/eyeballexchanges"), ("PUT", STORE + "/eyeballexchanges/" + eid),
                           ("DELETE", STORE + "/eyeballexchanges/" + eid)):
        call(method, target, {} if method != "DELETE" else None, owner, (403,), "raw Extension write entry is denied")
    call("GET", path("eyeball-exchanges", eid), user=admin, label="superadmin can read exchange")
    summaries = call("GET", path("eyeball-exchanges") + "?page=1&size=1", user=operator)
    check(summaries["total"] == 2 and len(summaries["items"]) == 1
          and all(not ({"source", "fields", "location", "message"} & row.keys()) for row in summaries["items"]),
          "exchange pagination returns no unlogged private content")
    STEP = "create shared and purpose-specific inventory"
    raw = png_fixture(31, 96, 165)
    with redirect_stdout(io.StringIO()):
        attachment = upload_fixture(owner, raw, "image/png", "png")
    SAVED["image"] = {"url": attachment["status"]["permalink"], "bytes": base64.b64encode(raw).decode("ascii")}
    save()
    batches, designs = {}, {}
    for purpose in ("BOTH", "QSL", "EYEBALL"):
        design = create(owner, "carddesigns", name="M501 " + purpose, purpose=purpose, qsoCapacity=1,
                        enabled=True, designVersion="1", imageAttachmentName=attachment["metadata"]["name"])
        designs[purpose] = design
        batches[purpose] = create(owner, "cardbatches", cardDesignId=design["cardDesignId"],
                                 name="M501 " + purpose, totalQuantity=10, initialAvailable=8, enabled=True)
    SAVED["batchId"] = batches["BOTH"]["batchId"]
    save()
    stock(owner, 0, 0)
    for kind in ("carddesigns", "cardbatches"):
        query = {"selectable": "true", "usage": "EYEBALL_ONLINE", "size": 100}
        if kind == "cardbatches":
            query["cardDesignId"] = designs["BOTH"]["cardDesignId"]
        rows = call("GET", path(kind) + "?" + urlencode(query), user=owner)
        check(len(rows["items"]) == (2 if kind == "carddesigns" else 1),
              "eye selector returns only inventory allowed for requested usage and design")
        call("GET", path(kind) + "?usage=UNKNOWN", user=owner, statuses=(400,), label="unknown stock usage rejected")
    STEP = "one real QSL and two eye cards share a single batch"
    qso = create(owner, "qsos", activityId=SAVED["instance"]["defaultActivity"]["activityId"],
                 qsoDate="2026-10-26", timeOn="09:01", stationCallsign="BI1M501", call="JA1M501",
                 mode="SSB", band="20m", freq="14.250", myCity="M501", qth="M501")
    qcommand = {"requestId": str(uuid.uuid4()), "batchId": batches["EYEBALL"]["batchId"], "qsoIds": [qso["qsoId"]]}
    call("POST", path("cards"), qcommand, owner, (409,), "eye-only design rejects QSL creation")
    qsl = create(owner, "cards", batchId=SAVED["batchId"], qsoIds=[qso["qsoId"]])
    ecommand = {"requestId": str(uuid.uuid4()), "batchId": SAVED["batchId"], "exchangeId": eid,
                "exchangeVersion": exchange["version"], "designVersion": designs["BOTH"]["version"],
                "batchVersion": batches["BOTH"]["version"]}
    call("POST", path("eyeball-cards"), {**ecommand, "batchId": batches["QSL"]["batchId"],
         "designVersion": designs["QSL"]["version"], "batchVersion": batches["QSL"]["version"]}, owner,
         (409,), "QSL-only design rejects eye creation")
    first = call("POST", path("eyeball-cards"), ecommand, operator, (201,), "P03 creates first eye card")
    SAVED["targets"].append(path("cards", first["cardId"]))
    second = create(owner, "eyeball-cards", batchId=SAVED["batchId"], exchangeId=eid,
                    exchangeVersion=exchange["version"], designVersion=designs["BOTH"]["version"],
                    batchVersion=batches["BOTH"]["version"])
    SAVED["qslCardId"], SAVED["eyeCardIds"] = qsl["cardId"], [first["cardId"], second["cardId"]]
    save()
    check(first["currentQsoIds"] == first["qsoSnapshots"] == [] and first["currentExchangeId"] == eid
          and second["currentExchangeId"] == eid and first["type"] == "EYEBALL_ONLINE",
          "one exchange permits multiple eye cards without invented QSO")
    check(first["image"]["attachmentName"] == second["image"]["attachmentName"] == qsl["image"]["attachmentName"]
          == attachment["metadata"]["name"], "mixed cards freeze the selected original image")
    stock(owner, 1, 2)
    call("GET", API + "/instances/" + foreign_id + "/cards/" + first["cardId"], user=owner,
         statuses=(404,), label="eye card cannot be read through another instance")
    for query in ("type=UNKNOWN", "stage=UNKNOWN", "exchangeId=" + "x" * 129, "page=0"):
        call("GET", path("cards") + "?" + query, user=owner, statuses=(400,), label="invalid card filter rejected")
    listing = call("GET", path("cards") + "?" + urlencode({"type": "EYEBALL_ONLINE", "exchangeId": eid,
                   "page": 1, "size": 1}), user=owner)
    second_page = call("GET", path("cards") + "?" + urlencode({"type": "EYEBALL_ONLINE", "exchangeId": eid,
                       "page": 2, "size": 1}), user=owner)
    check(listing["total"] == second_page["total"] == 2 and len(listing["items"]) == len(second_page["items"]) == 1
          and listing["items"][0]["cardId"] != second_page["items"][0]["cardId"], "type and exchange filters paginate before response")
    STEP = "edit independent source and card snapshots with idempotent replays"
    changed = call("PUT", path("eyeball-exchanges", eid), {"version": exchange["version"], "source": "更正来源M501",
        "fields": fields(location="更正登记地点M501")}, owner, label="edit source after both cards exist")
    check(get(owner, "cards", first["cardId"]) == first and get(owner, "cards", second["cardId"]) == second,
          "source edit leaves both complete card snapshots unchanged")
    check(call("POST", path("eyeball-exchanges"), command, operator, (201,), "replay original exchange creation") == changed,
          "creation replay returns current source without overwriting edit")
    call("POST", path("eyeball-exchanges"), {**command, "source": "changed request"}, operator, (409,), "request identity rejects different source")
    for change in ({"exchangeDate": None}, {"exchangeTime": None}):
        call("PUT", path("eyeball-exchanges", eid), {"version": changed["version"], "source": None, "fields": fields(**change)},
             owner, (400,), "exchange edit still requires date and time")
    call("PUT", path("eyeball-exchanges", eid), {"version": exchange["version"], "source": None, "fields": fields()},
         owner, (409,), "stale exchange version cannot overwrite facts")
    edited = call("PUT", path("cards", first["cardId"]) + "/eyeball", {"version": first["version"],
        "fields": fields(message="独立卡面留言M501")}, operator, label="edit first eye card snapshot")
    check(get(owner, "eyeball-exchanges", eid) == changed and get(owner, "cards", second["cardId"]) == second,
          "card edit leaves source and sibling card unchanged")
    check(call("POST", path("eyeball-cards"), ecommand, operator, (201,), "replay original eye creation") == edited,
          "card creation replay preserves current card and original stock use")
    call("PUT", path("cards", first["cardId"]) + "/eyeball", {"version": first["version"], "fields": fields()},
         owner, (409,), "stale card edit cannot overwrite snapshot")
    stock(owner, 1, 2)
    STEP = "shared read-only permission cannot change facts or obtain receipt tokens"
    grant(owner, operator, op_grant, "READ")
    get(operator, "eyeball-exchanges", eid)
    call("POST", path("eyeball-exchanges"), {"requestId": str(uuid.uuid4()), "fields": fields()}, operator,
         (403,), "read-only sharing cannot create exchange")
    call("POST", path("eyeball-exchanges", eid) + "/retry-audit", user=operator,
         statuses=(403,), label="read-only sharing cannot recover exchange audit")
    call("PUT", path("cards", first["cardId"]) + "/eyeball", {"version": edited["version"], "fields": fields()},
         operator, (403,), "read-only sharing cannot edit card")
    STEP = "complete and deliver eye card without optional postal country or postcode"
    made = call("POST", path("cards", first["cardId"]) + "/complete", {"version": edited["version"],
        "method": "HANDWRITTEN"}, owner, label="complete first eye card")
    call("PUT", path("cards", first["cardId"]) + "/eyeball", {"version": made["version"], "fields": fields()},
         owner, (409,), "made card content is frozen")
    delivery(owner, operator, made, "EYEBALL_ONLINE")
    qmade = call("POST", path("cards", qsl["cardId"]) + "/complete", {"version": qsl["version"],
        "method": "EXTERNAL_PRINT"}, owner, label="complete ordinary QSL regression card")
    delivery(owner, operator, qmade, "QSL")
    STEP = "return soft-deleted sibling and release exactly one physical card"
    second = call("POST", path("cards", second["cardId"]) + "/complete", {"version": second["version"],
        "method": "HANDWRITTEN"}, owner, label="complete sibling eye card")
    call("POST", path("cards", second["cardId"]) + "/release", {"version": second["version"]}, owner,
         (409,), "made eye card cannot release directly")
    for action in ("return-to-production", "soft-delete", "return-to-creation", "release"):
        body = {"version": second["version"]}
        if action.startswith("return"):
            body["requestId"] = str(uuid.uuid4())
        second = call("POST", path("cards", second["cardId"]) + "/" + action, body, owner, label="eye lifecycle " + action)
        stock(owner, 1, 1 if action == "release" else 2)
        check(second["currentExchangeId"] == (None if action == "release" else eid),
              "current source association follows release only")
    check(second["released"] and second["deleted"] and len(second["returnHistory"]) == 2
          and second["eyeball"]["fields"] == fields() and second["eyeball"]["exchangeId"] == eid,
          "release preserves original source snapshot and complete return history")
    call("GET", path("cards", second["cardId"]), user=operator, statuses=(403,), label="read-only user cannot inspect hidden card")
    check(get(owner, "cards", first["cardId"]) == made and get(owner, "cards", qsl["cardId"]) == qmade,
          "sibling lifecycle preserves delivered eye and real QSL facts")
    check(get(owner, "eyeball-exchanges", eid) == changed, "card release preserves independent source registration")
    check(get(owner, "qsos", qso["qsoId"]) == qso, "all card workflows preserve complete real QSO")
    STEP = "freeze all fixture business facts and source audit entries"
    SAVED["auditDates"] = sorted(set(SAVED["auditDates"] + [datetime.now(timezone.utc).date().isoformat()]))
    SAVED["snapshot"] = freeze(owner)
    SAVED["audits"] = {target.rsplit("/", 1)[1]: audits(owner, target.rsplit("/", 1)[1])
                       for target in SAVED["targets"] if "/eyeball-exchanges/" in target or "/cards/" in target}
    source_events = SAVED["audits"][eid]
    check({"CREATE", "UPDATE", "READ_CONTENT"} <= {row["action"] for row in source_events},
          "exchange creation correction and important reads retain audit evidence")
    check(image_bytes(SAVED["image"]) == raw, "frozen card image bytes remain available")
    SAVED["complete"] = True
    save()


def delivery(owner, reader, made, kind):
    parcel = create(owner, "parcels", cardId=made["cardId"], cardVersion=made["version"],
                    recipientCallsign="JA1M501", recipient="人工收件人M501", address="人工地址M501",
                    country=None, postalCode=None, phone=None, email=None)
    target = path("parcels", parcel["parcelId"])
    call("GET", target + "/receipt-link", user=reader, statuses=(403,), label="read-only cannot obtain receipt token")
    parcel = call("POST", target + "/dispatch", {"version": parcel["version"], "method": "POST", "trackingNumber": None},
                  owner, label="dispatch one isolated physical card")
    check(parcel["country"] is None and parcel["postalCode"] is None, "dispatch permits unknown country and postcode")
    link = call("GET", target + "/receipt-link", user=owner, label="owner reads receipt link")
    pid, gid, token = link["path"].split("#", 1)[1].split("/")
    public_body = {"parcelId": pid, "groupId": gid, "token": token}
    SAVED["publicBodies"].append(public_body)
    SAVED["confirmBody"] = {**public_body, "acknowledgement": "ALL_RECEIVED"}
    save()
    call("POST", PUBLIC + "/view", {**public_body, "token": "A" * 43}, statuses=(404,), label="wrong receipt token unavailable")
    public = call("POST", PUBLIC + "/view", public_body, label="anonymous reads minimal receipt")
    card = public["cards"][0]
    check(set(public) == {"senderCallsign", "recipientCallsign", "cards", "confirmedAt"}
          and set(card) == {"cardId", "qsos", "type", "exchangeDate", "exchangeTime"}
          and card["type"] == kind, "public receipt exposes only permitted card summary fields")
    if kind == "EYEBALL_ONLINE":
        check(card["qsos"] == [] and card["exchangeDate"] == made["eyeball"]["fields"]["exchangeDate"]
              and card["exchangeTime"] == made["eyeball"]["fields"]["exchangeTime"], "public eye summary has UTC exchange facts only")
    else:
        check(card["qsos"] == [{"qsoDate": "2026-10-26", "mode": "SSB", "band": "20m"}]
              and card["exchangeDate"] is card["exchangeTime"] is None, "public QSL retains original QSO summary")
    confirmed = call("POST", PUBLIC + "/confirm", SAVED["confirmBody"], label="anonymous explicitly confirms whole group")
    check(confirmed["confirmedAt"] is not None and call("POST", PUBLIC + "/confirm", SAVED["confirmBody"],
          label="repeat same confirmation") == confirmed, "receipt confirmation remains idempotent")
    SAVED["publicConfirmed"].append(confirmed)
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
    MODE, FIXTURE = args.mode, ROOT / ".dev" / f"m5-01-{args.run}-fixture.json"
    passed = new_fixture = False
    try:
        state, source = read(STATE), read(SOURCE)
        assert state["base"] == source["base"] == BASE == "http://127.0.0.1:8091"
        owner, operator = (source["users"][key] for key in ("owner", "operator"))
        if MODE == "smoke":
            assert not FIXTURE.exists(), "existing run cannot be reused"
            SAVED = {"base": BASE, "run": args.run, "complete": False, "targets": [],
                     "publicBodies": [], "publicConfirmed": [],
                     "auditDates": [datetime.now(timezone.utc).date().isoformat()]}
            save()
            new_fixture = True
            smoke(owner, operator, state["admin"], source["instanceId"])
        else:
            SAVED = read(FIXTURE)
            assert SAVED["base"] == BASE and SAVED["run"] == args.run and SAVED["complete"]
            STEP = "read frozen business facts after actual restart"
            for target, actual in freeze(owner).items():
                check(actual == SAVED["snapshot"][target], "complete frozen fixture object survives restart")
            stock(owner, 1, 1)
            check(image_bytes(SAVED["image"]) == base64.b64decode(SAVED["image"]["bytes"]), "original image bytes survive restart")
            for public_body, expected in zip(SAVED["publicBodies"], SAVED["publicConfirmed"]):
                check(call("POST", PUBLIC + "/view", public_body, label="read-only anonymous receipt after restart") == expected,
                      "public confirmation time and allowed summary survive restart")
            for object_id, old in SAVED["audits"].items():
                current = {event["id"]: event for event in audits(owner, object_id)}
                check(all(current.get(event["id"]) == event for event in old), "old source and card audit entries survive unchanged")
        passed = True
    except Exception as error:
        CHECKS.append({"check": "failure in " + STEP, "status": "fail", "passed": False})
        if new_fixture:
            SAVED["failure"] = {"step": STEP, "type": type(error).__name__, "message": str(error)}
            save()
        print("FAIL:", MODE, type(error).__name__, flush=True)
    finally:
        passed = passed and bool(CHECKS) and all(row["passed"] for row in CHECKS)
        EVIDENCE.mkdir(parents=True, exist_ok=True)
        private_path = ROOT / ".dev" / (f"m5-01-{args.run}-{MODE}-"
                       + datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%S%fZ") + ".json")
        private_path.parent.mkdir(parents=True, exist_ok=True)
        write_json(private_path, {"mode": MODE, "run": args.run, "passed": passed, "step": STEP, "trace": TRACE})
        output = EVIDENCE / f"m5-01-http-{MODE}-{args.run}.json"
        if output.exists():
            output = output.with_name(output.stem + "-" + datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%S%fZ") + ".json")
        write_json(output, {"mode": MODE, "run": args.run, "checks": CHECKS, "checkCount": len(CHECKS),
                            "passedCheckCount": sum(row["passed"] for row in CHECKS), "passed": passed})
    if not passed:
        raise SystemExit(1)


if __name__ == "__main__":
    main()
