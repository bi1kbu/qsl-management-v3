"""GET-only M4-05 frozen data verification after the final M5-01 package restart.

Usage: python tools/m5_01_legacy_readback.py --expected-version 3.0.0-m5.1.1
Normal content reads append their usual audits. No business writes are issued;
login may refresh the existing native Halo session. Frozen fixtures never change.
Public evidence contains check labels/statuses only; actual responses stay in .dev.
"""

import argparse
import base64
from datetime import datetime, timezone
import json
import sys
import traceback

import m4_05_smoke as legacy
from m0_smoke import BASE, ROOT, STATE, request
from m1_01_smoke import object_events, write_json

CHECKS = []
DETAILS = {}


def read(path):
    return json.loads(path.read_text(encoding="utf-8"))


def check(condition, label):
    CHECKS.append({"check": label, "status": "pass" if condition else "fail",
                   "passed": bool(condition)})
    if not condition:
        raise AssertionError(label)
    print("PASS:", label, flush=True)


def get(target, owner, label):
    status, value = request("GET", target, user=owner)
    if status != 200:
        DETAILS["httpFailure"] = {"target": target, "status": status, "response": value}
    check(status == 200, label + " HTTP 200")
    return value


def compare(actual, expected, label):
    # Exact JSON preserves added/removed properties, list order, nulls and numeric/boolean types.
    same = json.dumps(actual, sort_keys=True) == json.dumps(expected, sort_keys=True)
    if not same:
        DETAILS.setdefault("differences", []).append({"label": label, "expected": expected, "actual": actual})
    check(same, label + " preserves every frozen field and JSON type")


def run(expected_version):
    state = read(STATE)
    credentials = read(ROOT / ".dev/m2-03-fixture.json")
    fixture = read(ROOT / ".dev/m4-05-verified-fixture.json")
    check(state["base"] == credentials["base"] == fixture["base"] == BASE == "http://127.0.0.1:8091"
          and fixture["complete"] is True, "complete isolated M4-05 baseline is available")
    owner = credentials["users"]["owner"]
    plugin = get("/apis/plugin.halo.run/v1alpha1/plugins/qsl-management", state["admin"], "ordinary package")
    check(plugin["spec"]["version"] == expected_version and plugin["status"]["phase"] == "STARTED",
          "requested ordinary package has started")
    check(len(fixture["snapshot"]["cards"]) == 20 and len(fixture["snapshot"]["qsos"]) == 40,
          "frozen baseline contains twenty QSL cards and forty QSOs")

    def get_only(method, target, body=None, user=None, **kwargs):
        if method != "GET" or body is not None:
            raise AssertionError("legacy readback forbids business mutations")
        return get(target, user or owner, kwargs.get("label", "legacy resource"))

    legacy.MODE, legacy.SAVED, legacy.call = "readback", fixture, get_only
    actual = legacy.freeze(owner)
    DETAILS["actualSnapshot"] = actual
    expected = fixture["snapshot"]
    check(set(actual) == set(expected), "frozen top-level resource set is unchanged")
    check(set(actual["cards"]) == set(expected["cards"]), "all frozen card identities remain")
    for index, (card_id, frozen) in enumerate(expected["cards"].items(), 1):
        card = dict(actual["cards"][card_id])
        additions = {"type": "QSL", "eyeball": None, "currentExchangeId": None}
        check(all(key in card and card[key] == value for key, value in additions.items()),
              f"legacy card {index} exposes explicit QSL type and no eye relationship")
        check(not set(additions).intersection(frozen), "card baseline predates the allowed M5-01 fields")
        for key in additions:
            del card[key]
        compare(card, frozen, f"legacy card {index}")
    batch = dict(actual["batch"])
    check(type(batch.get("qslOccupied")) is int and batch["qslOccupied"] == expected["batch"]["occupied"]
          and type(batch.get("onlineEyeballOccupied")) is int and batch["onlineEyeballOccupied"] == 0,
          "legacy batch classifies its entire frozen occupancy as QSL and zero as online eye")
    for key in ("qslOccupied", "onlineEyeballOccupied"):
        check(key not in expected["batch"], "batch baseline predates allowed usage fields")
        del batch[key]
    compare(batch, expected["batch"], "legacy batch")
    for kind in ("qsos", "design", "tasks"):
        compare(actual[kind], expected[kind], "legacy " + kind)

    for index, image in enumerate(fixture["attachments"].values(), 1):
        check(legacy.image_bytes(image) == base64.b64decode(image["bytes"], validate=True),
              f"legacy image {index} preserves its complete original bytes")
    imports = [target for target, value in expected["tasks"].items()
               if "/imports/" in target and isinstance(value, dict) and "attachmentName" in value]
    check(len(imports) == 1, "frozen source has one original import attachment")
    original = get(imports[0] + "/original", owner, "legacy original import metadata")
    raw = base64.b64decode(fixture["importOriginal"], validate=True)
    check(original["attachmentExists"] is True and original["fileExists"] is True
          and original["attachmentName"] == expected["tasks"][imports[0]]["attachmentName"]
          and original["fileSize"] == len(raw), "legacy original import file is still available")
    check(legacy.image_bytes({"url": original["permalink"]}) == raw,
          "legacy import preserves its complete original bytes")
    for index, object_id in enumerate(sorted({event["objectId"] for event in fixture["audits"]}), 1):
        current = {event["id"]: event for event in object_events(legacy.base(), owner,
                   fixture["auditDates"], object_id)}
        historical = {event["id"]: event for event in fixture["audits"] if event["objectId"] == object_id}
        compare({key: current.get(key) for key in historical}, historical, f"legacy audit group {index}")
    compare(read(ROOT / ".dev/m4-05-verified-fixture.json"), fixture, "original private fixture")


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--expected-version", required=True)
    args = parser.parse_args()
    recorded_at = datetime.now(timezone.utc)
    stamp = recorded_at.strftime("%Y%m%dT%H%M%S%fZ")
    passed = False
    try:
        run(args.expected_version)
        passed = True
    except Exception as error:
        DETAILS["failure"] = {"type": type(error).__name__, "message": str(error), "traceback": traceback.format_exc()}
        CHECKS.append({"check": "legacy readback completed without unexpected failure", "status": "fail", "passed": False})
        print("FAIL: legacy readback; details saved privately", flush=True)
    finally:
        passed = passed and bool(CHECKS) and all(row["passed"] for row in CHECKS)
        output = ROOT / "docs/delivery/evidence" / ("m5-01-legacy-readback-" + stamp + ".json")
        output.parent.mkdir(parents=True, exist_ok=True)
        private = ROOT / ".dev" / ("m5-01-legacy-readback-" + stamp + ".json")
        private.parent.mkdir(parents=True, exist_ok=True)
        write_json(private, {"recordedAt": recorded_at.isoformat(), "passed": passed, **DETAILS})
        write_json(output, {"checks": CHECKS, "checkCount": len(CHECKS),
                            "passedCheckCount": sum(row["passed"] for row in CHECKS), "passed": passed})
        print("Evidence:", output.relative_to(ROOT), flush=True)
    if not passed:
        raise SystemExit(1)


if __name__ == "__main__":
    main()
