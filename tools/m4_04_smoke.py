"""M4-04 isolated HTTP smoke; run smoke once, then readback after a real restart.

Usage: python tools/m4_04_smoke.py smoke --run <new-lowercase-name>
       python tools/m4_04_smoke.py readback --run <same-name>
Only the new BI1M404 instance is written. Private fixtures stay under ignored .dev.
"""

import argparse
from datetime import datetime, timezone
import json
import re
import sys
import uuid
from urllib.parse import urlencode

from m0_smoke import API, BASE, ROOT, STATE, request
from m1_01_smoke import write_json


SOURCE = ROOT / ".dev" / "m2-03-fixture.json"
EVIDENCE = ROOT / "docs" / "delivery" / "evidence"
RECEIPT_API = "/apis/api.qsl.halo.run/v1alpha1"
CHECKS = []
STEP = "load isolated credentials"
SAVED = None
FIXTURE = None
MODE = None


def read(path):
    return json.loads(path.read_text(encoding="utf-8"))


def save():
    write_json(FIXTURE, SAVED)


def check(condition, label):
    CHECKS.append({"check": label, "status": "pass" if condition else "fail",
                   "passed": bool(condition)})
    if not condition:
        raise AssertionError(label)
    print("PASS:", label, flush=True)


def call(method, target, user=None, body=None, statuses=(200,), label="M4-04 HTTP"):
    if method != "GET":
        assert MODE == "smoke", "readback permits GET requests only"
        own = SAVED and SAVED.get("instance") and target.startswith(base() + "/")
        create = (method == "POST" and target == API + "/instances" and body
                  and body.get("callsign") == "BI1M404" and "instance" not in SAVED)
        public = (target == RECEIPT_API + "/receipt/confirm" and body
                  and body.get("parcelId") == SAVED["objects"].get("receivedParcel", {}).get("parcelId"))
        assert own or create or public, "M4-04 refuses writes outside its fixture"
    status, value = request(method, target, body, user=user)
    ok = status in statuses
    CHECKS.append({"check": label, "status": status, "passed": ok})
    if not ok:
        raise AssertionError(f"{label}: expected HTTP {statuses}, got {status}")
    if (MODE == "smoke" and method == "GET" and status == 200
            and SAVED.get("instance") and target.startswith(base() + "/")
            and not target.endswith("/receipt-link") and user
            and user["name"] == SAVED["ownerName"]):
        SAVED["readTargets"] = sorted(set(SAVED["readTargets"]) | {target})
    return value


def base():
    return API + "/instances/" + SAVED["instance"]["callsignId"]


def path(kind, object_id=None):
    target = base() + "/" + kind
    return target if object_id is None else target + "/" + object_id


def page(kind, owner, **params):
    target = path(kind) + "?" + urlencode(params)
    value = call("GET", target, owner, label="list " + kind)
    check(set(value) == {"items", "page", "size", "total"}, "paged " + kind + " contract")
    return value


def create(kind, label, owner, **fields):
    result = call("POST", path(kind), owner, {"requestId": str(uuid.uuid4()), **fields},
                  (201,), "create " + label)
    SAVED["objects"][label] = result
    save()
    return result


def design(owner, name, purpose="QSL", enabled=True):
    return create("carddesigns", name, owner, name="M404 " + name,
                  purpose=purpose, enabled=enabled, qsoCapacity=1)


def batch(owner, name, design_name, quantity, enabled=True, reserve=0):
    return create("cardbatches", name, owner,
                  cardDesignId=SAVED["objects"][design_name]["cardDesignId"],
                  name="M404 " + name, totalQuantity=quantity + reserve,
                  initialAvailable=quantity, enabled=enabled)


def summary(owner, names):
    ids = [SAVED["objects"][name]["cardDesignId"] for name in names]
    return call("GET", path("stock-summary") + "?" + urlencode(
        [("cardDesignId", value) for value in ids]), owner, label="read design stock summary")


def expect_stock(owner, names, amounts):
    actual = summary(owner, names)
    ids = [SAVED["objects"][name]["cardDesignId"] for name in names]
    check(actual == {"items": [{"cardDesignId": key, "creatable": amount,
                                 "anomaly": False} for key, amount in zip(ids, amounts)]},
          "design summary matches derived creatable stock")
    return actual


def qso(owner, name, time_on):
    return create("qsos", name, owner,
                  activityId=SAVED["instance"]["defaultActivity"]["activityId"],
                  qsoDate="2026-10-26", timeOn=time_on, stationCallsign="BI1M404",
                  call="BG4M404", mode="SSB", band="20m", freq="14.250",
                  myCity="M404 synthetic", qth="M404 synthetic")


def card(owner, name, batch_name, qso_name):
    return create("cards", name, owner,
                  batchId=SAVED["objects"][batch_name]["batchId"],
                  qsoIds=[SAVED["objects"][qso_name]["qsoId"]])


def get_card(owner, name):
    return call("GET", path("cards", SAVED["objects"][name]["cardId"]), owner,
                label="read " + name)


def parcel(owner, name, card_name):
    current = get_card(owner, card_name)
    return create("parcels", name, owner, cardId=current["cardId"],
                  cardVersion=current["version"], recipientCallsign="BG4M404",
                  recipient="M404 synthetic", address="M404 synthetic address",
                  postalCode=None, country=None, phone=None, email=None)


def listing(owner, kind="cards", **params):
    return page(kind, owner, page=params.pop("page", 1), size=params.pop("size", 20), **params)


def assert_ids(owner, expected, kind="cards", **params):
    result = listing(owner, kind, **params)
    ids = {item["cardId"] for item in result["items"]}
    check(ids == {SAVED["objects"][name]["cardId"] for name in expected}
          and result["total"] == len(expected), "filtered " + kind + " has exact IDs and total")
    return result


def smoke(owner, operator, admin, foreign_id):
    global STEP
    STEP = "create BI1M404 fixture"
    SAVED["instance"] = call("POST", API + "/instances", owner,
                             {"requestId": str(uuid.uuid4()), "callsign": "BI1M404"},
                             (201,), "create isolated BI1M404 instance")
    save()
    check(SAVED["instance"]["callsignId"] != foreign_id,
          "new instance is distinct from M2-03 fixture")
    for name, purpose, enabled in (("main", "QSL", True), ("both", "BOTH", True),
                                   ("removed", "QSL", True), ("disabled", "QSL", False),
                                   ("eyeball", "EYEBALL", True)):
        design(owner, name, purpose, enabled)
    for name, design_name, quantity, enabled in (
            ("first", "main", 10, True), ("second", "main", 8, True),
            ("off", "main", 6, False), ("deleted", "main", 7, True),
            ("disabledStock", "disabled", 4, True), ("eyeballStock", "eyeball", 5, True),
            ("bothStock", "both", 3, True), ("removedStock", "removed", 2, True)):
        batch(owner, name, design_name, quantity, enabled, reserve=2)
    removed = SAVED["objects"]["removed"]
    call("POST", path("carddesigns", removed["cardDesignId"]) + "/soft-delete", owner,
         {"version": removed["version"]}, label="soft delete excluded design")
    deleted = SAVED["objects"]["deleted"]
    call("POST", path("cardbatches", deleted["batchId"]) + "/soft-delete", owner,
         {"version": deleted["version"]}, label="soft delete excluded batch")
    expected = expect_stock(owner, ["main", "disabled", "eyeball"], [18, 0, 0])
    expect_stock(owner, ["both", "removed"], [3, 0])
    for name in ("off", "deleted", "disabledStock", "eyeballStock", "removedStock"):
        actual = call("GET", path("cardbatches", SAVED["objects"][name]["batchId"]), owner,
                      label="read excluded batch book inventory")
        check(actual["available"] == actual["initialAvailable"]
              and actual["occupied"] == 0 and actual["totalQuantity"] - actual["initialAvailable"] == 2,
              "excluded batches retain book inventory and reserve")
    first_page = page("cardbatches", owner, cardDesignId=SAVED["objects"]["main"]["cardDesignId"],
                      page=1, size=1)
    second_page = page("cardbatches", owner, cardDesignId=SAVED["objects"]["main"]["cardDesignId"],
                       page=2, size=1)
    check(first_page["total"] == second_page["total"] == 3
          and first_page["items"][0]["batchId"] != second_page["items"][0]["batchId"]
          and expected["items"][0]["creatable"] == 18,
          "stock summary spans batch pages and excludes disabled/deleted stock")

    STEP = "create, delete, release and dispatch cards"
    for index, name in enumerate(("loose", "awaiting", "sent", "received", "hidden", "released")):
        qso(owner, name + "Qso", f"{9 + index:02}:00")
        card(owner, name, "first" if index < 4 else "second", name + "Qso")
    expect_stock(owner, ["main"], [12])
    hidden = get_card(owner, "hidden")
    call("POST", path("cards", hidden["cardId"]) + "/soft-delete", owner,
         {"version": hidden["version"]}, label="soft delete occupied card")
    check(get_card(owner, "hidden")["deleted"], "soft delete retains Card")
    expect_stock(owner, ["main"], [12])
    released = get_card(owner, "released")
    released = call("POST", path("cards", released["cardId"]) + "/release", owner,
                    {"version": released["version"]}, label="release creation card")
    check(released["released"] and released["currentQsoIds"] == [],
          "release clears current QSO association")
    expect_stock(owner, ["main"], [13])
    current_batch = call("GET", path("cardbatches", SAVED["objects"]["second"]["batchId"]),
                         owner, label="read inventory after release")
    check(current_batch["occupied"] == 1 and current_batch["available"] == 7
          and current_batch["totalQuantity"] == 10 and current_batch["initialAvailable"] == 8,
          "release returns occupied stock without consuming reserve")
    qso(owner, "reserveQso", "15:00")
    card(owner, "reserve", "second", "reserveQso")
    expect_stock(owner, ["main"], [12])

    for name in ("awaiting", "sent", "received"):
        current = get_card(owner, name)
        made = call("POST", path("cards", current["cardId"]) + "/complete", owner,
                    {"version": current["version"], "method": "HANDWRITTEN"},
                    label="complete " + name)
        check(made["stage"] == "MADE", "completed " + name + " enters MADE")
        parcel(owner, name + "Parcel", name)
    for name in ("sent", "received"):
        item = SAVED["objects"][name + "Parcel"]
        dispatched = call("POST", path("parcels", item["parcelId"]) + "/dispatch", owner,
                          {"version": item["version"], "method": "POST",
                           "trackingNumber": "M404-" + name}, label="dispatch " + name)
        SAVED["objects"][name + "Parcel"] = dispatched
        save()
    item = SAVED["objects"]["receivedParcel"]
    link = call("GET", path("parcels", item["parcelId"]) + "/receipt-link", owner,
                label="read private receipt link")
    check(set(link) == {"path"}, "receipt link response has only path")
    fragment = link["path"].split("#", 1)[1].split("/")
    check(len(fragment) == 3 and fragment[0] == item["parcelId"],
          "receipt link identifies fixture parcel")
    receipt = call("POST", RECEIPT_API + "/receipt/confirm", None,
                   {"parcelId": fragment[0], "groupId": fragment[1],
                    "token": fragment[2], "acknowledgement": "ALL_RECEIVED"},
                   label="anonymous receipt confirmation")
    check(receipt["confirmedAt"] is not None, "anonymous receipt confirmed")

    STEP = "filtered list, validation and access checks"
    all_cards = listing(owner, size=2)
    later = listing(owner, page=2, size=2)
    check(all_cards["total"] == later["total"] == 6
          and len(all_cards["items"]) == len(later["items"]) == 2
          and {item["cardId"] for item in all_cards["items"]}.isdisjoint(
              {item["cardId"] for item in later["items"]}),
          "legacy Card list still pages with total and distinct second page")
    summary_fields = {"cardId", "version", "callsignId", "cardDesignId", "batchId",
                      "designName", "stage", "released", "deleted", "qsoCount",
                      "createdBy", "createdAt", "updatedBy", "updatedAt",
                      "auditPending", "production", "delivery"}
    check(all(set(item) == summary_fields for item in all_cards["items"])
          and "delivery" not in get_card(owner, "loose"),
          "Card list adds delivery to the existing summary; CardView stays unchanged")
    for delivery, names in (("UNPACKED", ("loose", "released", "reserve")),
                            ("AWAITING_DISPATCH", ("awaiting",)),
                            ("DISPATCHED", ("sent",)), ("RECEIVED", ("received",)),
                            ("RETURN_PENDING", ())):
        assert_ids(owner, names, delivery=delivery)
    main_id = SAVED["objects"]["main"]["cardDesignId"]
    first_id = SAVED["objects"]["first"]["batchId"]
    second_id = SAVED["objects"]["second"]["batchId"]
    assert_ids(owner, ("awaiting", "sent", "received"),
               cardDesignId=main_id, batchId=first_id, stage="MADE", released="false")
    assert_ids(owner, ("reserve",), cardDesignId=main_id, batchId=second_id,
               stage="CREATION", released="false", delivery="UNPACKED")
    assert_ids(owner, ("released",), batchId=second_id, released="true")
    assert_ids(owner, ("hidden",), "cards/deleted", batchId=second_id,
               released="false", delivery="UNPACKED")
    pending = listing(owner, "audit-pending", cardDesignId=main_id,
                      batchId=first_id, stage="MADE", released="false", delivery="RECEIVED")
    check(pending["total"] == 0, "audit-pending accepts combined Card filters")
    for key, value in (("delivery", "UNKNOWN"), ("stage", "UNKNOWN"),
                       ("released", "yes"), ("released", "TRUE"), ("released", "0")):
        call("GET", path("cards") + "?" + urlencode({key: value}), owner,
             statuses=(400,), label="reject invalid " + key)
    call("GET", path("cards/deleted") + "?released=unknown", owner,
         statuses=(400,), label="deleted list rejects invalid boolean")
    call("GET", path("audit-pending") + "?delivery=unknown", owner,
         statuses=(400,), label="pending list rejects invalid delivery")
    call("GET", path("cards", SAVED["objects"]["loose"]["cardId"]), operator,
         statuses=(403,), label="unshared operator cannot read new Card")
    call("GET", path("stock-summary") + "?cardDesignId=" + main_id, operator,
         statuses=(403,), label="unshared operator cannot read stock summary")
    for ids, status in (([], 400), ([main_id, main_id], 400), ([""], 400),
                        ([f"missing-{i}" for i in range(100)], 404),
                        ([f"missing-{i}" for i in range(101)], 400)):
        call("GET", path("stock-summary") + "?" + urlencode(
            [("cardDesignId", value) for value in ids]), owner, statuses=(status,),
             label="stock summary validates count, uniqueness and existence")
    paged = [listing(owner, page=index, size=1, delivery="UNPACKED") for index in (1, 2, 3, 4)]
    check(all(row["total"] == 3 for row in paged) and not paged[3]["items"]
          and len({row["items"][0]["cardId"] for row in paged[:3]}) == 3,
          "delivery filtering occurs before totals and page slicing")
    foreign = API + "/instances/" + foreign_id
    call("GET", foreign + "/cards/" + SAVED["objects"]["loose"]["cardId"], owner,
         statuses=(404,), label="foreign instance cannot resolve fixture Card")
    call("GET", foreign + "/stock-summary?cardDesignId=" + main_id, admin,
         statuses=(404,), label="foreign instance cannot resolve fixture design")
    for filters in ({"cardDesignId": main_id}, {"batchId": first_id}):
        foreign_list = call("GET", foreign + "/cards?" + urlencode(filters), admin,
                            label="read foreign instance filtered cards")
        check(foreign_list["total"] == 0 and foreign_list["items"] == [],
              "foreign design and batch filters reveal no fixture cards")
    grant = call("POST", path("grants"), owner, {
        "requestId": str(uuid.uuid4()), "username": operator["name"],
        "p01": "READ", "p02": "READ", "p03": "READ"}, (201,), "grant private fixture read access")
    call("GET", path("cards/deleted") + "?delivery=UNPACKED", operator,
         statuses=(403,), label="P03 READ cannot view deleted cards")
    call("PUT", path("grants", grant["grantId"]), owner,
         {"version": grant["version"], "active": True, "p01": "READ", "p02": "READ",
          "p03": "OPERATE"}, label="grant P03 OPERATE in private fixture")
    assert_ids(operator, ("hidden",), "cards/deleted", delivery="UNPACKED")
    call("GET", path("stock-summary") + "?cardDesignId=" + removed["cardDesignId"], operator,
         statuses=(403,), label="hidden design summary still requires P03 MANAGE")
    current = get_card(owner, "reserve")
    current = call("POST", path("cards", current["cardId"]) + "/complete", owner,
                   {"version": current["version"], "method": "HANDWRITTEN"},
                   label="complete unpacked rework fixture")
    call("POST", path("cards", current["cardId"]) + "/return-to-production", owner,
         {"version": current["version"], "requestId": str(uuid.uuid4())},
         label="return unpacked card into REWORK")
    assert_ids(owner, ("reserve",), stage="REWORK", released="false", delivery="UNPACKED")

    STEP = "freeze successful M4-04 fixture"
    expect_stock(owner, ["main", "both", "removed", "disabled", "eyeball"], [12, 3, 0, 0, 0])
    listing(owner, size=100)
    listing(owner, "cards/deleted", size=100)
    for name, obj in SAVED["objects"].items():
        for field, kind in (("cardId", "cards"), ("parcelId", "parcels"),
                            ("batchId", "cardbatches"), ("cardDesignId", "carddesigns")):
            if field in obj:
                call("GET", path(kind, obj[field]), owner, label="freeze final " + name)
                break
    SAVED["snapshot"] = {target: call("GET", target, owner, label="freeze final query result")
                         for target in SAVED["readTargets"]}
    SAVED["complete"] = True
    save()


def readback(owner):
    global STEP
    STEP = "read frozen fixture after ordinary-package restart"
    for target, expected in SAVED["snapshot"].items():
        actual = call("GET", target, owner, label="read back frozen final query")
        check(actual == expected, "complete frozen query result survives restart")


def main():
    global SAVED, FIXTURE, STEP, MODE
    sys.stdout.reconfigure(encoding="utf-8")
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=("smoke", "readback"))
    parser.add_argument("--run", required=True)
    args = parser.parse_args()
    MODE = args.mode
    if not re.fullmatch(r"[a-z0-9-]+", args.run):
        parser.error("--run must contain lowercase letters, digits or hyphens")
    FIXTURE = ROOT / ".dev" / f"m4-04-{args.run}-fixture.json"
    passed = False
    try:
        state, source = read(STATE), read(SOURCE)
        assert state["base"] == source["base"] == BASE == "http://127.0.0.1:8091"
        owner, operator = (source["users"][key] for key in ("owner", "operator"))
        assert source["instanceId"]
        if args.mode == "smoke":
            assert not FIXTURE.exists(), "run fixture exists; choose a new --run"
            SAVED = {"base": BASE, "run": args.run, "complete": False, "objects": {},
                     "ownerName": owner["name"], "readTargets": []}
            save()
            smoke(owner, operator, state["admin"], source["instanceId"])
        else:
            SAVED = read(FIXTURE)
            assert SAVED["base"] == BASE and SAVED["run"] == args.run and SAVED["complete"]
            readback(owner)
        passed = True
    except Exception as error:
        CHECKS.append({"check": "unexpected failure in " + STEP, "status": "fail", "passed": False})
        if MODE == "smoke" and SAVED is not None and not SAVED.get("complete"):
            SAVED["failure"] = {"step": STEP, "type": type(error).__name__, "message": str(error)}
            save()
        print("FAIL:", args.mode, type(error).__name__, "(details in private fixture)", flush=True)
    finally:
        passed = passed and bool(CHECKS) and all(item["passed"] for item in CHECKS)
        EVIDENCE.mkdir(parents=True, exist_ok=True)
        now = datetime.now(timezone.utc)
        output = EVIDENCE / f"m4-04-http-{args.mode}-{args.run}.json"
        if output.exists():
            output = output.with_name(output.stem + "-" + now.strftime("%Y%m%dT%H%M%S%fZ") + ".json")
        write_json(output, {"mode": args.mode, "run": args.run, "step": STEP,
                            "checks": CHECKS, "checkCount": len(CHECKS),
                            "passedCheckCount": sum(item["passed"] for item in CHECKS),
                            "passed": passed})
    if not passed:
        raise SystemExit(1)


if __name__ == "__main__":
    main()
