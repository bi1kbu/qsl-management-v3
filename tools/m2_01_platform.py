"""M2-01 real Grant failure probes and actual-restart recovery, isolated 8091 only.

Uses existing M0 sessions privately. Never installs or restarts Halo, changes account
roles, or writes existing business objects. Full results stay in ignored .dev files.
"""

import argparse
from datetime import datetime, timezone
import json
import sys
import urllib.error
import urllib.parse
import urllib.request

from m0_smoke import API, BASE, ROOT, STATE, request, session


PROBE = "/apis/console.api.qslgrantprobe.halo.run/v1alpha1"
PLATFORM = ROOT / ".dev/m2-01-platform.json"
CAPTURE = ROOT / ".dev/m2-01-platform-before-restart.json"
RESTART = ROOT / ".dev/m2-01-platform-restart.json"
ERROR = ROOT / ".dev/m2-01-platform-error.json"
CHECKS = []


def now():
    return datetime.now(timezone.utc).isoformat()


def write_json(path, value):
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def call(method, path, user, body=None, statuses=(200,), label="platform HTTP"):
    status, payload = request(method, path, body, user=user)
    CHECKS.append({"check": label, "status": status})
    # Do not include arbitrary HTTP bodies in stdout or exception messages.
    assert status in statuses, f"{label}: expected HTTP {statuses}, got {status}"
    return payload


def check(value, label):
    assert value, label
    CHECKS.append({"check": label, "passed": True})
    print("PASS:", label, flush=True)


def run_probe(state):
    opener = session(state["admin"])
    req = urllib.request.Request(BASE + PROBE + "/verify", method="POST", headers={
        "Accept": "application/json", "X-Requested-With": "XMLHttpRequest",
    })
    try:
        with opener.open(req, timeout=300) as response:
            status, raw = response.status, response.read()
    except urllib.error.HTTPError as error:
        status, raw = error.code, error.read()
    try:
        report = json.loads(raw)
    except (ValueError, UnicodeDecodeError):
        write_json(PLATFORM, {"status": status, "responseText": raw.decode("utf-8", errors="replace")})
        raise AssertionError("grant platform response was not JSON") from None
    write_json(PLATFORM, {"base": BASE, "receivedAt": now(), "status": status, "report": report})
    for result in report.get("checks", []):
        print("PASS:" if result.get("passed") else "FAIL:", result.get("label", "unknown-check"), flush=True)
    check(status == 200 and report.get("passed") is True
          and len(report.get("checks", [])) == 15, "15 real grant platform checks passed")
    capture(state)


def sample():
    saved = json.loads(PLATFORM.read_text(encoding="utf-8"))
    assert saved["base"] == BASE
    report = saved["report"]
    assert report["passed"] is True
    return next(item["evidence"] for item in report["checks"]
                if item["label"] == "revoked-pending-audit-left-for-actual-restart")


def grant_snapshot(base, owner, grant_id):
    listing = call("GET", base + "/grants?page=1&size=100", owner, label="grant history listing")
    assert listing["total"] == 1 and len(listing["items"]) == 1, "restart fixture must retain one grant"
    value = listing["items"][0]
    assert value["grantId"] == grant_id, "grant fixture identity changed"
    return value


def events(base, owner, fixture):
    query = urllib.parse.urlencode({"date": fixture["originalAt"][:10],
                                   "objectId": fixture["grantId"], "page": 1, "size": 100})
    listing = call("GET", base + "/audit?" + query, owner, label="instance-filtered grant audit")
    assert listing["total"] == len(listing["items"]), "fixture unexpectedly needs more audit pages"
    return sorted(listing["items"], key=lambda item: (item["occurredAt"], item["id"]))


def target_denied(base, target):
    call("GET", base, target, statuses=(403,), label="revoked target instance read denied")
    call("GET", base + "/qsos", target, statuses=(403,), label="revoked target QSO listing denied")


def capture(state):
    fixture = sample()
    assert fixture["ownerUsername"] == "m0-owner-a" and fixture["targetUsername"] == "m0-owner-b"
    owner, target = state[fixture["ownerUsername"]], state[fixture["targetUsername"]]
    base = API + "/instances/" + fixture["callsignId"]
    value = grant_snapshot(base, owner, fixture["grantId"])
    assert value["active"] is False and value["effective"] is False and value["auditPending"] is True
    assert value["updatedBy"] == fixture["originalActor"] and value["updatedAt"] == fixture["originalAt"]
    assert value["version"] == fixture["version"]
    before_events = events(base, owner, fixture)
    assert not any(item["id"] == fixture["pendingEventId"] for item in before_events)
    assert not any(item["action"] == "GRANT_REVOKE" for item in before_events)
    target_denied(base, target)
    instance = call("GET", base, owner, label="capture unchanged instance")
    write_json(CAPTURE, {"base": BASE, "capturedAt": now(), "fixture": fixture,
                         "grant": value, "instance": instance, "events": before_events})
    check(True, "captured committed revocation and missing audit for actual restart")


def verify_restart(state):
    saved = json.loads(CAPTURE.read_text(encoding="utf-8"))
    assert saved["base"] == BASE
    fixture = saved["fixture"]
    owner, target = state[fixture["ownerUsername"]], state[fixture["targetUsername"]]
    base = API + "/instances/" + fixture["callsignId"]
    value = grant_snapshot(base, owner, fixture["grantId"])
    check(value == saved["grant"], "actual restart retained revoked grant facts and exact version")
    check(call("GET", base, owner, label="instance after actual restart") == saved["instance"],
          "actual restart retained instance and owner permissions")
    check(events(base, owner, fixture) == saved["events"], "restart did not silently finish pending audit")
    target_denied(base, target)
    check(True, "actual restart kept revoked target out of private business")
    for group in ("qslprobe", "qslauditprobe", "qslqsoprobe", "qslstockprobe",
                  "qslproductionprobe", "qslparcelprobe", "qslreturnprobe", "qslgrantprobe"):
        call("GET", "/apis/console.api." + group + ".halo.run/v1alpha1/result",
             state["admin"], statuses=(404,), label="ordinary package excludes " + group)
    check(True, "ordinary package excludes all eight test endpoints")
    retry = base + "/grants/" + fixture["grantId"] + "/retry-audit"
    done = call("POST", retry, state["admin"], label="administrator retries original owner audit")
    assert done["active"] is False and done["effective"] is False and done["auditPending"] is False
    preserved = ("grantId", "callsignId", "username", "p01", "p02", "p03", "createdBy", "createdAt",
                 "updatedBy", "updatedAt")
    check(all(done[field] == saved["grant"][field] for field in preserved),
          "administrator audit recovery preserved original owner facts and timestamps")
    assert done["version"] > saved["grant"]["version"]
    check(call("POST", retry, state["admin"], label="repeat audit recovery") == done,
          "repeated audit recovery retained stable result")
    after_events = events(base, owner, fixture)
    prior = {item["id"]: item for item in saved["events"]}
    current = {item["id"]: item for item in after_events}
    assert all(current.get(identity) == item for identity, item in prior.items()), "prior grant audit changed"
    added = [item for item in after_events if item["id"] not in prior]
    assert len(added) == 1
    event = added[0]
    check(event["id"] == fixture["pendingEventId"] and event["action"] == "GRANT_REVOKE"
          and event["objectId"] == fixture["grantId"] and event["callsignId"] == fixture["callsignId"]
          and event["actor"] == fixture["originalActor"] and event["occurredAt"] == fixture["originalAt"],
          "original revocation audit was appended exactly once after actual restart")
    check(any(item["field"] == "active" and item["before"] == "true" and item["after"] == "false"
              for item in event["changes"]), "recovered audit retained the actual revocation change")
    target_denied(base, target)
    check(True, "grant actual-restart recovery completed without reactivating access")
    write_json(RESTART, {"base": BASE, "checkedAt": now(), "fixture": fixture,
                         "grantAfter": done, "eventsAfter": after_events, "checks": CHECKS})


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=("probe", "capture", "verify-restart"))
    args = parser.parse_args()
    try:
        state = json.loads(STATE.read_text(encoding="utf-8"))
        assert state["base"] == BASE == "http://127.0.0.1:8091"
        {"probe": run_probe, "capture": capture, "verify-restart": verify_restart}[args.command](state)
    except Exception as error:
        # Existing private login helpers may contain full HTTP responses in their exceptions.
        # Keep arbitrary exception text and all credentials out of command output.
        write_json(ERROR, {"base": BASE, "failedAt": now(), "command": args.command,
                           "errorType": type(error).__name__, "checks": CHECKS})
        print("FAIL:", args.command, type(error).__name__, "(see private platform artifacts)", flush=True)
        raise SystemExit(1) from None


if __name__ == "__main__":
    main()
