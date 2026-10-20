"""M1-04 platform probes and upgrade/pending checks, only for the existing isolated 8091 Halo."""

import argparse
from datetime import datetime, timezone
import json
import sys

from m0_smoke import API, BASE, ROOT, STATE, expect, request
from m1_01_smoke import object_events, write_json


PROBE = "/apis/console.api.qslparcelprobe.halo.run/v1alpha1"
BEFORE = ROOT / ".dev/m1-04-before-upgrade.json"
PLATFORM = ROOT / ".dev/m1-04-platform.json"


def now():
    return datetime.now(timezone.utc).isoformat()


def capture_existing(state):
    prior = json.loads((ROOT / ".dev/m1-03-fixture.json").read_text(encoding="utf-8"))
    paths = dict.fromkeys(item["path"] for item in prior["objects"] + prior["cards"])
    objects = [{"path": path, "value": expect(request("GET", path, user=state["m0-owner-a"]),
                [200], "capture existing business")} for path in paths]
    write_json(BEFORE, {"base": BASE, "capturedAt": now(), "objects": objects})
    print("PASS: captured", len(objects), "existing business objects before upgrade")


def verify_existing(state):
    saved = json.loads(BEFORE.read_text(encoding="utf-8"))
    assert saved["base"] == BASE
    for item in saved["objects"]:
        actual = expect(request("GET", item["path"], user=state["m0-owner-a"]), [200], "old business")
        assert actual == item["value"], "old business facts or version changed"
    write_json(ROOT / ".dev/m1-04-existing-upgrade.json", {
        "checkedAt": now(), "baselineCapturedAt": saved["capturedAt"],
        "base": BASE, "objectsChecked": len(saved["objects"]), "factsAndVersionsUnchanged": True,
    })
    print("PASS: all captured business facts and versions unchanged after upgrade")


def probe(state):
    status, report = request("POST", PROBE + "/verify", user=state["admin"])
    write_json(PLATFORM, report)
    for check in report.get("checks", []):
        print("PASS:" if check["passed"] else "FAIL:", check["name"])
        if not check["passed"]:
            print(check["failure"])
    assert status == 200 and report["passed"], "platform probe failed; see private result"


def pending_restart(state):
    report = json.loads(PLATFORM.read_text(encoding="utf-8"))
    fixture = next(item["evidence"] for item in report["checks"]
                   if item["name"] == "restart-pending-dispatch-and-receipt")
    assert fixture["pendingLeftForActualRestart"]
    base = API + "/instances/" + fixture["callsignId"]
    owner = state[fixture["ownerUsername"]]
    checked = []
    for kind in ("dispatch", "receipt"):
        saved = fixture[kind]
        path = base + "/parcels/" + saved["parcelId"]
        before = expect(request("GET", path + "/status", user=owner), [200], "persistent pending parcel")
        assert before["auditPending"], "this fixture has already been recovered; cannot reuse it as pending evidence"
        assert before["dispatch"]["at"] == saved["dispatchAt"]
        if kind == "receipt":
            assert before["groups"][0]["receipt"]["at"] == saved["receiptAt"]
        expect(request("POST", path + "/retry-audit", user=state["m0-owner-b"]),
               [403, 404], "other owner cannot recover")
        after = expect(request("POST", path + "/retry-audit", user=owner), [200], "recover pending")
        assert not after["auditPending"]
        assert {key: value for key, value in before.items() if key not in ("auditPending", "version")} == \
            {key: value for key, value in after.items() if key not in ("auditPending", "version")}
        assert expect(request("POST", path + "/retry-audit", user=owner),
                      [200], "repeat recovery") == after
        events = object_events(base, owner, [saved["eventDate"]], saved["parcelId"])
        matching = [event for event in events if event["id"] == saved["eventId"]]
        assert len(matching) == 1
        event = matching[0]
        assert event["actor"] == saved["actor"] and event["occurredAt"] == saved["occurredAt"]
        assert event["action"] == saved["action"]
        checked.append({"parcelId": saved["parcelId"], "action": saved["action"],
                        "eventId": event["id"], "originalTimeAndActorPreserved": True,
                        "businessFactsUnchangedByRecovery": True, "eventCount": 1})
    probe_status = {}
    for name in ("qslprobe", "qslauditprobe", "qslqsoprobe", "qslstockprobe",
                 "qslproductionprobe", "qslparcelprobe"):
        status, _ = request("GET", "/apis/console.api." + name + ".halo.run/v1alpha1/result",
                            user=state["admin"])
        assert status == 404, "ordinary package must not expose platform probes"
        probe_status[name] = status
    write_json(ROOT / ".dev/m1-04-pending-restart.json", {
        "checkedAt": now(), "base": BASE, "checks": checked, "probeEndpointStatuses": probe_status,
    })
    print("PASS: actual restart retained both pending facts; original events recovered exactly once")


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=["capture-existing", "verify-existing", "probe", "pending-restart"])
    args = parser.parse_args()
    state = json.loads(STATE.read_text(encoding="utf-8"))
    assert state["base"] == BASE
    {"capture-existing": capture_existing, "verify-existing": verify_existing,
     "probe": probe, "pending-restart": pending_restart}[args.command](state)


if __name__ == "__main__":
    main()
