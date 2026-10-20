"""M1-05 actual Halo failure probes and persisted return recovery, isolated 8091 only."""

import argparse
from datetime import datetime, timezone
import json
import sys

from m0_smoke import API, BASE, ROOT, STATE, expect, request
from m1_01_smoke import object_events, write_json

PROBE = "/apis/console.api.qslreturnprobe.halo.run/v1alpha1"
PLATFORM = ROOT / ".dev/m1-05-platform.json"
PENDING = ROOT / ".dev/m1-05-pending-before-restart.json"


def now():
    return datetime.now(timezone.utc).isoformat()


def probe(state):
    status, report = request("POST", PROBE + "/verify", user=state["admin"])
    write_json(PLATFORM, report)
    for check in report.get("checks", []):
        print("PASS:" if check["passed"] else "FAIL:", check["name"])
        if not check["passed"]:
            print(check["failure"])
    assert status == 200 and report["passed"], "platform probe failed; see private report"
    fixture = next(check["evidence"] for check in report["checks"]
                   if check["name"] == "restart-pending-return")
    base = API + "/instances/" + fixture["callsignId"]
    owner = state[fixture["ownerUsername"]]
    snapshots = []
    for sample in fixture["samples"]:
        paths = [base + "/cards/" + sample["cardId"],
                 base + "/parcels/" + sample["parcelId"],
                 base + "/cardbatches/" + sample["batchId"],
                 base + "/qsos/" + sample["qsoId"]]
        snapshots.append({
            "sample": sample,
            "objects": [{"path": path, "value": expect(request("GET", path, user=owner),
                                                    [200], "capture pending")} for path in paths],
        })
    write_json(PENDING, {"base": BASE, "capturedAt": now(),
                         "callsignId": fixture["callsignId"],
                         "ownerUsername": fixture["ownerUsername"], "snapshots": snapshots})
    print("PASS: captured two pending return fixtures for actual restart")


def pending_restart(state):
    fixture = json.loads(PENDING.read_text(encoding="utf-8"))
    assert fixture["base"] == BASE
    base = API + "/instances/" + fixture["callsignId"]
    owner = state[fixture["ownerUsername"]]
    checks = []
    for snapshot in fixture["snapshots"]:
        sample = snapshot["sample"]
        for item in snapshot["objects"]:
            actual = expect(request("GET", item["path"], user=owner), [200], "persistent return object")
            assert actual == item["value"], "pending business facts changed across actual restart"
        parcel_path = base + "/parcels/" + sample["parcelId"]
        card_path = base + "/cards/" + sample["cardId"]
        pending = expect(request("GET", parcel_path + "/status", user=owner), [200], "pending status")
        assert pending["returnTask"] and not pending["returnTask"]["completed"]
        assert pending["returnTask"]["actor"] == sample["actor"]
        assert pending["returnTask"]["at"] == sample["at"]
        actions = expect(request("GET", card_path + "/actions", user=owner), [200], "persistent card lock")
        assert actions["returnPending"] and actions["allowed"] == ["RESUME_RETURN"]
        expect(request("POST", parcel_path + "/resume-return", user=state["m0-owner-b"]),
               [403, 404], "foreign owner cannot resume")
        expect(request("POST", parcel_path + "/dispatch",
                       {"version": pending["version"], "method": "不能交寄"}, owner),
               [409], "pending return forbids dispatch")
        # Separate audit recovery must not remove the durable task lock.
        expect(request("POST", parcel_path + "/retry-audit", user=owner), [200], "audit only recovery")
        expect(request("POST", card_path + "/retry-audit", user=owner), [200], "card audit only recovery")
        actions = expect(request("GET", card_path + "/actions", user=owner), [200], "lock survives audit recovery")
        assert actions["returnPending"] and actions["allowed"] == ["RESUME_RETURN"]
        done = expect(request("POST", parcel_path + "/resume-return", user=state["admin"]),
                      [200], "admin continues original owner return")
        assert done["terminated"] and done["returnTask"]["completed"] and not done["auditPending"]
        assert done["returnTask"]["actor"] == sample["actor"]
        assert done["returnTask"]["at"] == sample["at"]
        assert expect(request("POST", parcel_path + "/resume-return", user=owner),
                      [200], "repeat resume") == done
        card = expect(request("GET", card_path, user=owner), [200], "returned card")
        saved_card = snapshot["objects"][0]["value"]
        assert card["stage"] == "REWORK" and not card["auditPending"]
        for field in ("qsoSnapshots", "currentQsoIds", "image", "production"):
            assert card[field] == saved_card[field], "return recovery changed preserved card facts"
        assert card["updatedBy"] == sample["actor"] and card["updatedAt"] == sample["at"]
        for item in snapshot["objects"][2:]:
            assert expect(request("GET", item["path"], user=owner),
                          [200], "unchanged source and stock") == item["value"]
        date = sample["at"][:10]
        for object_id, action in ((sample["cardId"], "RETURN_TO_PRODUCTION"),
                                  (sample["parcelId"], "RETURN_CARD")):
            events = object_events(base, owner, [date], object_id)
            matched = [event for event in events if event["action"] == action]
            assert len(matched) == 1
            assert matched[0]["actor"] == sample["actor"] and matched[0]["occurredAt"] == sample["at"]
        checks.append({"parcelId": sample["parcelId"], "cardId": sample["cardId"],
                       "failedStep": sample["failedStep"], "originalActorAndTimePreserved": True,
                       "factsAndVersionsPersisted": True, "auditRetryRetainedTaskLock": True,
                       "returnCardEventCount": 1, "returnParcelEventCount": 1,
                       "stockAndQsoUnchanged": True})
    probe_statuses = {}
    for group in ("qslprobe", "qslauditprobe", "qslqsoprobe", "qslstockprobe",
                  "qslproductionprobe", "qslparcelprobe", "qslreturnprobe"):
        status, _ = request("GET", "/apis/console.api." + group + ".halo.run/v1alpha1/result",
                            user=state["admin"])
        assert status == 404, "ordinary package exposes a test probe"
        probe_statuses[group] = status
    write_json(ROOT / ".dev/m1-05-pending-restart.json", {
        "checkedAt": now(), "base": BASE, "checks": checks, "probeEndpointStatuses": probe_statuses,
    })
    print("PASS: actual restart preserved two pending phases; original returns completed exactly once")


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=["probe", "pending-restart"])
    args = parser.parse_args()
    state = json.loads(STATE.read_text(encoding="utf-8"))
    assert state["base"] == BASE == "http://127.0.0.1:8091"
    {"probe": probe, "pending-restart": pending_restart}[args.command](state)


if __name__ == "__main__":
    main()
