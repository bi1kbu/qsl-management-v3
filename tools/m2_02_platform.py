"""Governance fault injection and real-restart verification on isolated Halo 8091."""

import argparse
import json
import urllib.error
import urllib.request

from m0_smoke import API, BASE, ROOT, STATE, session
from m1_01_smoke import object_events, write_json
from m2_02_smoke import CHECKS, GOV, call, check


PROBE = "/apis/console.api.qslgovernanceprobe.halo.run/v1alpha1"
RESULT = ROOT / ".dev/m2-02-platform.json"
CAPTURE = ROOT / ".dev/m2-02-pending-before-restart.json"


def probe(state):
    req = urllib.request.Request(BASE + PROBE + "/verify", method="POST",
                                 headers={"Accept": "application/json", "X-Requested-With": "XMLHttpRequest"})
    try:
        with session(state["admin"]).open(req, timeout=300) as response:
            status, raw = response.status, response.read()
    except urllib.error.HTTPError as error:
        status, raw = error.code, error.read()
    result = json.loads(raw)
    write_json(RESULT, {"base": BASE, "status": status, "report": result})
    for item in result.get("checks", []):
        print("PASS:" if item["passed"] else "FAIL:", item["label"], flush=True)
    check(status == 200 and result["passed"] and len(result["checks"]) == 13,
          "13 real governance platform checks passed")
    fixture = next(item["evidence"] for item in result["checks"]
                   if item["label"] == "owner-pending-audit-left-for-actual-restart")
    base = API + "/instances/" + fixture["callsignId"]
    owner = state[fixture["ownerUsername"]]
    snapshot = {
        "governance": call("GET", GOV + "/" + fixture["callsignId"], user=state["admin"]),
        "instance": call("GET", base, user=owner),
        "events": object_events(base, owner, {fixture["originalAt"][:10]}, fixture["callsignId"]),
    }
    check(snapshot["governance"]["auditPending"], "committed assignment remains pending before restart")
    write_json(CAPTURE, {"base": BASE, "fixture": fixture, "snapshot": snapshot})


def restart(state):
    saved = json.loads(CAPTURE.read_text(encoding="utf-8"))
    fixture, before = saved["fixture"], saved["snapshot"]
    assert saved["base"] == BASE
    base = API + "/instances/" + fixture["callsignId"]
    governance = GOV + "/" + fixture["callsignId"]
    owner, old = state[fixture["ownerUsername"]], state[fixture["previousOwnerUsername"]]
    check(call("GET", governance, user=state["admin"]) == before["governance"],
          "pending assignment survives actual restart unchanged")
    check(call("GET", base, user=owner) == before["instance"],
          "new owner permissions and historical instance survive restart")
    call("GET", base, user=old, statuses=(403,), label="former owner remains denied after restart")
    result = call("POST", governance + "/retry-audit", user=state["admin"])
    check(not result["auditPending"], "ordinary package restores pending governance audit")
    rows = object_events(base, owner, {fixture["originalAt"][:10]}, fixture["callsignId"])
    matches = [row for row in rows if row["id"] == fixture["pendingEventId"]]
    check(len(matches) == 1 and matches[0]["actor"] == fixture["originalActor"]
          and matches[0]["occurredAt"] == fixture["originalAt"],
          "restored audit appears exactly once with original actor and UTC time")
    check(call("POST", governance + "/retry-audit", user=state["admin"]) == result,
          "repeated audit recovery does not replay assignment")
    call("GET", base, user=old, statuses=(403,), label="audit recovery never restores former ownership")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("mode", choices=("probe", "restart"))
    args = parser.parse_args()
    state = json.loads(STATE.read_text(encoding="utf-8"))
    try:
        globals()[args.mode](state)
    finally:
        write_json(ROOT / (".dev/m2-02-platform-" + args.mode + ".json"), {"base": BASE, "checks": CHECKS})
