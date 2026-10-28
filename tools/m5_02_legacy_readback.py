"""Read frozen M5-01 facts after the ordinary M5-02 package actually restarts.

Usage: python tools/m5_02_legacy_readback.py [--expected-version 3.0.0-m5.2.1]
Only GET and anonymous receipt/view POST are used for business reads. Native Halo
login may refresh its session. Existing fixtures/reports are never overwritten;
new normal read-audit entries are expected. Responses and receipt tokens stay in
an independent private .dev trace; public evidence contains check labels/statuses.
"""

import argparse
import base64
from contextlib import redirect_stdout
from copy import deepcopy
from datetime import datetime, timezone
import io
import json
import sys
import traceback
from urllib.parse import urlsplit

import m5_01_smoke as legacy
from m0_smoke import BASE, ROOT, STATE, request
from m1_01_smoke import write_json

CHECKS = []
DETAILS = {"trace": []}
FIXTURE = ROOT / ".dev/m5-01-verified-fixture.json"


def check(condition, label):
    CHECKS.append({"check": label, "status": "pass" if condition else "fail", "passed": bool(condition)})
    if not condition:
        raise AssertionError(label)
    print("PASS:", label, flush=True)


def same(actual, expected):
    # Preserve all JSON properties, array order, nulls, and number/boolean/string distinctions.
    return json.dumps(actual, sort_keys=True) == json.dumps(expected, sort_keys=True)


def compare(actual, expected, label):
    if not same(actual, expected):
        DETAILS.setdefault("differences", []).append({"label": label, "expected": expected, "actual": actual})
    check(same(actual, expected), label + " retains all frozen fields and JSON types")


def read_only_call(method, target, body=None, user=None, statuses=(200,), label="legacy read"):
    allowed = (method == "GET" and body is None) or (
        method == "POST" and target == legacy.PUBLIC + "/view" and user is None)
    if not allowed:
        raise AssertionError("legacy readback refused a business mutation")
    with redirect_stdout(io.StringIO()):
        status, value = request(method, target, body, user=user)
    DETAILS["trace"].append({"method": method, "target": target, "body": body,
                             "status": status, "response": value})
    check(status in statuses, label + " returns expected HTTP status")
    return value


def remove_additions(actual, frozen, additions, label):
    for key, expected in additions.items():
        check(key not in frozen and key in actual and type(actual[key]) is type(expected)
              and actual[key] == expected, label + " exposes correct added " + key)
        del actual[key]


def normalize(target, value, frozen):
    result = deepcopy(value)
    prefix = legacy.base()
    check(target == prefix or target.startswith(prefix + "/"), "snapshot target belongs to its original instance")
    parts = urlsplit(target[len(prefix):]).path.strip("/").split("/")
    if parts[0] == "cards" and (len(parts) == 2 or len(parts) == 3 and parts[2] == "status"):
        remove_additions(result, frozen, {"handover": None}, "legacy card")
        if frozen.get("eyeball") is not None:
            remove_additions(result["eyeball"], frozen["eyeball"],
                             {"kind": "ONLINE", "occasion": None}, "legacy online snapshot")
    elif parts[0] == "cards" and len(parts) == 1:
        check(len(result["items"]) == len(frozen["items"]), "frozen card summary page keeps its row count")
        for actual, expected in zip(result["items"], frozen["items"]):
            remove_additions(actual, expected, {"handover": None}, "legacy card summary")
    elif parts[0] == "eyeball-exchanges" and len(parts) == 2:
        remove_additions(result, frozen, {"kind": "ONLINE", "offline": None}, "legacy exchange")
    elif parts[0] == "eyeball-exchanges" and len(parts) == 1:
        # This branch runs only if an exchange-summary page exists in the frozen snapshot.
        check(len(result["items"]) == len(frozen["items"]), "frozen exchange summary page keeps its row count")
        for actual, expected in zip(result["items"], frozen["items"]):
            remove_additions(actual, expected, {"kind": "ONLINE", "occasion": None,
                             "ownGiving": None, "partnerGiving": None}, "legacy exchange summary")
    elif parts[0] == "cardbatches" and len(parts) == 2:
        remove_additions(result, frozen, {"offlineEyeballOccupied": 0}, "legacy batch")
    return result


def run(expected_version):
    original_bytes = FIXTURE.read_bytes()
    fixture = json.loads(original_bytes.decode("utf-8"))
    state, credentials = legacy.read(STATE), legacy.read(legacy.SOURCE)
    check(state["base"] == credentials["base"] == fixture["base"] == BASE == "http://127.0.0.1:8091"
          and fixture["complete"] is True, "complete isolated M5-01 baseline is available")
    owner = credentials["users"]["owner"]
    plugin = read_only_call("GET", "/apis/plugin.halo.run/v1alpha1/plugins/qsl-management",
                            user=state["admin"], label="ordinary package")
    check(plugin["spec"]["version"] == expected_version and plugin["status"]["phase"] == "STARTED",
          "requested ordinary M5-02 package has started")
    legacy.MODE, legacy.SAVED, legacy.call, legacy.check = "readback", fixture, read_only_call, check
    check(len(fixture["targets"]) == len(set(fixture["targets"]))
          and set(fixture["targets"]) == set(fixture["snapshot"]), "all dynamic frozen targets have unique baselines")
    current = legacy.freeze(owner)
    check(set(current) == set(fixture["snapshot"]), "all original frozen resources remain present")
    for index, (target, frozen) in enumerate(fixture["snapshot"].items(), 1):
        compare(normalize(target, current[target], frozen), frozen, f"frozen resource {index}")
    check(legacy.image_bytes(fixture["image"]) == base64.b64decode(fixture["image"]["bytes"], validate=True),
          "original card image preserves its complete original bytes")
    check(len(fixture["publicBodies"]) == len(fixture["publicConfirmed"]) > 0,
          "every frozen public receipt has a complete comparison baseline")
    for index, (body, expected) in enumerate(zip(fixture["publicBodies"], fixture["publicConfirmed"]), 1):
        check(expected["confirmedAt"] is not None, "original public confirmation is already recorded")
        actual = read_only_call("POST", legacy.PUBLIC + "/view", body, label="anonymous receipt view")
        compare(actual, expected, f"public confirmation and permitted summary {index}")
    for index, (object_id, frozen) in enumerate(fixture["audits"].items(), 1):
        rows = legacy.audits(owner, object_id)
        current_events = {event["id"]: event for event in rows}
        old_events = {event["id"]: event for event in frozen}
        check(len(old_events) == len(frozen), "frozen audit baseline has unique event identities")
        compare({key: current_events.get(key) for key in old_events}, old_events, f"frozen audit group {index}")
    check(FIXTURE.read_bytes() == original_bytes, "original M5-01 fixture bytes remain unchanged")


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--expected-version", default="3.0.0-m5.2.1")
    args = parser.parse_args()
    now = datetime.now(timezone.utc)
    stamp = now.strftime("%Y%m%dT%H%M%S%fZ")
    passed = False
    try:
        run(args.expected_version)
        passed = True
    except Exception as error:
        DETAILS["failure"] = {"type": type(error).__name__, "message": str(error), "traceback": traceback.format_exc()}
        CHECKS.append({"check": "legacy readback completed without unexpected failure", "status": "fail", "passed": False})
        print("FAIL: M5-01 legacy readback; details saved privately", flush=True)
    finally:
        passed = passed and bool(CHECKS) and all(row["passed"] for row in CHECKS)
        public = ROOT / "docs/delivery/evidence" / ("m5-02-legacy-readback-" + stamp + ".json")
        private = ROOT / ".dev" / ("m5-02-legacy-readback-" + stamp + ".json")
        public.parent.mkdir(parents=True, exist_ok=True)
        private.parent.mkdir(parents=True, exist_ok=True)
        write_json(private, {"recordedAt": now.isoformat(), "passed": passed, **DETAILS})
        write_json(public, {"checks": CHECKS, "checkCount": len(CHECKS),
                            "passedCheckCount": sum(row["passed"] for row in CHECKS), "passed": passed})
        print("Evidence:", public.relative_to(ROOT), flush=True)
    if not passed:
        raise SystemExit(1)


if __name__ == "__main__":
    main()
