"""M2-04 real probes and ordinary-package recovery on 8091; never installs or restarts.

Run probe with the halo-test JAR. After the root workflow installs the ordinary JAR
and actually restarts Docker, run restart with real container/start timestamps in
.dev/m2-04-container-restart.json (containerIdBefore/After, startedAtBefore/After).
Full fixtures and API snapshots remain in ignored .dev; public evidence is bounded.
"""

import argparse
from datetime import datetime, timezone
from pathlib import Path
import sys
import urllib.error
import urllib.parse
import urllib.request
import json

from m0_smoke import API, BASE, ROOT, STATE, session
from m1_01_smoke import write_json
import m2_04_smoke as http
from m2_03_platform import instant


PROBES = {"bureau": "/apis/console.api.qslbureauprobe.halo.run/v1alpha1",
          "activity": "/apis/console.api.qslactivityprobe.halo.run/v1alpha1"}
LABELS = {"bureau": "pending-fixture-left-for-actual-halo-restart",
          "activity": "pending-fixture-left-for-actual-restart"}
PLATFORM = ROOT / ".dev/m2-04-platform.json"
CAPTURE = ROOT / ".dev/m2-04-pending-before-restart.json"
RESTART = ROOT / ".dev/m2-04-pending-restart.json"
DOCKER_RESTART = ROOT / ".dev/m2-04-container-restart.json"
SAFE_KEYS = set(("callsignId firstCallsignId secondCallsignId bureauId activityId defaultActivityId qsoId cardId "
                 "activeId disabledId restoredId pendingId operatorCreatedActivityId nativeGrantId "
                 "originalActor occurredAt eventId version createdAt preparedJvmStart "
                 "defaultCount defaultDeleteDenied templateEditable readOperateManageChecked crossInstanceRejected "
                 "indexedDeletionChecked qsoAndCardBytesUnchangedAfterActivityChanges "
                 "deletedActivityCreateReplayReturnsCurrentQso initialChoiceCount finalChoiceCount finalPendingCount "
                 "staleVersion currentVersion platformCasRejected afterAuditCommit auditCountBeforeRecovery "
                 "auditCountAfterRecovery createAuditCount auditPending pendingLeftForActualRestart "
                 "rolesResolvedFromHalo forgedRolesIgnored permissionScope recoveryScope actualJvmRestartVerified").split())
SCOPE = {"compared": ["controlled activity/bureau API values, versions and pending flags", "original UTC business audit",
                       "actual Docker start timestamps", "existing synthetic QSO/Card/parcel/receipt snapshots"],
         "limitation": "Raw Extension reads are forbidden; full internal object equality and cold restore are not claimed."}


def site_events(admin, object_id, occurred_at):
    query = urllib.parse.urlencode({"date": occurred_at[:10], "objectId": object_id, "page": 1, "size": 100})
    result = http.call("GET", API + "/audit?" + query, user=admin, label="controlled synthetic object audit")
    assert result["total"] == len(result["items"]), "synthetic audit unexpectedly requires pagination"
    rows = sorted(result["items"], key=lambda row: (row["occurredAt"], row["id"]))
    assert len({row["id"] for row in rows}) == len(rows), "duplicate business audit identity"
    return rows


def run_probe(kind, query, admin):
    req = urllib.request.Request(BASE + PROBES[kind] + "/verify?" + urllib.parse.urlencode(query),
        method="POST", headers={"Accept": "application/json", "X-Requested-With": "XMLHttpRequest"})
    try:
        with session(admin).open(req, timeout=600) as response:
            status, raw = response.status, response.read()
    except urllib.error.HTTPError as error:
        status, raw = error.code, error.read()
    try:
        report = json.loads(raw)
    except (ValueError, UnicodeDecodeError):
        raise AssertionError(kind + " probe response was not JSON") from None
    return {"status": status, "report": report}


def public_platform(reports):
    result = {}
    for kind, saved in reports.items():
        report = saved["report"]
        result[kind] = {"status": saved["status"], "passed": report.get("passed") is True,
                        "preparedJvmStart": report.get("jvmStart"), "checks": [
            {"label": row.get("label"), "passed": row.get("passed") is True,
             "evidence": {key: value for key, value in row.get("evidence", {}).items() if key in SAFE_KEYS}}
            for row in report.get("checks", [])]}
    return {"origin": BASE, "recordedAt": http.now(), "probes": result,
            "passed": len(result) == 2 and all(row["status"] == 200 and row["passed"] for row in result.values()),
            "verificationScope": SCOPE}


def probe(state, source):
    reports = {}
    users = source["users"]
    for kind, query, count in (
        ("bureau", {"admin": users["owner"]["name"], "operator": users["operator"]["name"],
                    "viewer": users["viewer"]["name"]}, 6),
        ("activity", {"owner": users["owner"]["name"], "operator": users["operator"]["name"]}, 5),
    ):
        saved = run_probe(kind, query, state["admin"])
        reports[kind] = saved
        http.write_json(PLATFORM, {"base": BASE, "receivedAt": http.now(), "probes": reports})
        http.write_json(ROOT / "docs/delivery/evidence/m2-04-platform.json", public_platform(reports))
        report = saved["report"]
        http.check(saved["status"] == 200 and report.get("passed") is True and len(report.get("checks", [])) == count
                   and all(row.get("passed") is True for row in report["checks"]),
                   kind + " real platform checks passed")
    capture(state, source)


def capture(state, source):
    reports = http.read_json(PLATFORM)
    assert reports["base"] == BASE
    samples = {}
    for kind in PROBES:
        saved = reports["probes"][kind]
        assert saved["status"] == 200 and saved["report"]["passed"] is True
        sample = next(row["evidence"] for row in saved["report"]["checks"] if row["label"] == LABELS[kind])
        assert sample["preparedJvmStart"] == saved["report"]["jvmStart"]
        assert sample["originalActor"] == source["users"]["owner"]["name"]
        path = (API + "/bureaus/" + sample["bureauId"] if kind == "bureau" else
                API + "/instances/" + sample["callsignId"] + "/activities/" + sample["activityId"])
        view = http.call("GET", path, user=source["users"]["owner"], label="capture durable pending " + kind)
        object_id = sample["bureauId"] if kind == "bureau" else sample["activityId"]
        events = site_events(state["admin"], object_id, sample["occurredAt"])
        http.check(view["auditPending"] and view["version"] == sample["version"] and events == []
                   and view["createdAt"] == sample["occurredAt"] and view["createdBy"] == sample["originalActor"],
                   kind + " durable pending and original identity captured before restart")
        samples[kind] = {"sample": sample, "path": path, "view": view, "events": events}
    write_json(CAPTURE, {"base": BASE, "capturedAt": http.now(), "samples": samples, "verificationScope": SCOPE})


def docker_evidence(path, samples):
    evidence = http.read_json(path)
    names = ("containerIdBefore", "containerIdAfter", "startedAtBefore", "startedAtAfter")
    assert all(isinstance(evidence.get(name), str) and evidence[name] for name in names), "actual Docker evidence incomplete"
    before, after = instant(evidence["startedAtBefore"]), instant(evidence["startedAtAfter"])
    for kind, row in samples.items():
        prepared = datetime.fromtimestamp(row["sample"]["preparedJvmStart"] / 1000, timezone.utc)
        http.check(before <= prepared <= instant(row["view"]["createdAt"]) < after,
                   kind + " pending record and original JVM precede actual Docker restart")
    return {name: evidence[name] for name in names}


def restart(state, source, restart_evidence):
    saved = http.read_json(CAPTURE)
    assert saved["base"] == BASE
    evidence = docker_evidence(restart_evidence, saved["samples"])
    admin, owner = state["admin"], source["users"]["owner"]
    for group in ("qslprobe", "qslauditprobe", "qslqsoprobe", "qslstockprobe", "qslproductionprobe", "qslparcelprobe",
                  "qslreturnprobe", "qslgrantprobe", "qslgovernanceprobe", "qslreferenceprobe", "qslbureauprobe", "qslactivityprobe"):
        http.call("GET", "/apis/console.api." + group + ".halo.run/v1alpha1/result", user=admin, statuses=(404,),
                  label="ordinary package excludes " + group)
    results = {}
    # Save the actual restart proof before issuing any recovery mutation.
    write_json(RESTART, {"base": BASE, "startedAt": http.now(), "dockerRestart": evidence,
                         "samples": saved["samples"], "verificationScope": SCOPE})
    for kind, row in saved["samples"].items():
        sample, path = row["sample"], row["path"]
        object_id = sample["bureauId"] if kind == "bureau" else sample["activityId"]
        before = http.call("GET", path, user=owner, label=kind + " pending record after real restart")
        http.check(before == row["view"] and site_events(admin, object_id, sample["occurredAt"]) == row["events"],
                   kind + " real restart preserves every controlled field and pending event absence")
        recovered = http.call("POST", path + "/retry-audit", user=admin, label="ordinary " + kind + " API recovery")
        http.check(not recovered["auditPending"] and recovered["version"] > before["version"]
                   and all(recovered[key] == value for key, value in before.items() if key not in ("version", "auditPending")),
                   kind + " ordinary recovery preserves content and original actor/UTC time")
        events = site_events(admin, object_id, sample["occurredAt"])
        http.check(len(events) == 1 and events[0]["id"] == sample["eventId"] and events[0]["action"] == "CREATE"
                   and events[0]["actor"] == sample["originalActor"] and events[0]["occurredAt"] == sample["occurredAt"]
                   and events[0].get("callsignId") == (sample["callsignId"] if kind == "activity" else None),
                   kind + " recovery appends exactly one original business audit")
        http.check(http.call("POST", path + "/retry-audit", user=admin) == recovered
                   and http.call("GET", path, user=owner) == recovered
                   and site_events(admin, object_id, sample["occurredAt"]) == events,
                   kind + " repeated ordinary recovery keeps version and audit unchanged")
        results[kind] = {"beforeResume": before, "afterResume": recovered, "events": events,
                         "objectId": object_id, "beforeVersion": before["version"], "afterVersion": recovered["version"],
                         "originalActor": sample["originalActor"], "occurredAt": sample["occurredAt"],
                         "eventId": sample["eventId"], "auditCount": len(events)}
        write_json(RESTART, {"base": BASE, "dockerRestart": evidence, "results": results, "verificationScope": SCOPE})
    http.restart(admin)
    write_json(RESTART, {"base": BASE, "completedAt": http.now(), "passed": True, "dockerRestart": evidence,
                         "results": results, "verificationScope": SCOPE, "checks": http.CHECKS})
    write_json(ROOT / "docs/delivery/evidence/m2-04-pending-restart.json", {
        "origin": BASE, "completedAt": http.now(), "passed": True, "dockerRestart": evidence,
        "results": {kind: {key: row[key] for key in ("objectId", "beforeVersion", "afterVersion", "originalActor",
                                                  "occurredAt", "eventId", "auditCount")}
                    for kind, row in results.items()}, "verificationScope": SCOPE, "checks": http.CHECKS})


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=("probe", "capture", "restart"))
    parser.add_argument("--restart-evidence", type=Path, default=DOCKER_RESTART)
    args = parser.parse_args()
    public_path = ROOT / ("docs/delivery/evidence/m2-04-pending-restart.json" if args.mode == "restart"
                          else "docs/delivery/evidence/m2-04-platform.json")
    if args.mode != "capture":
        write_json(public_path, {"origin": BASE, "recordedAt": http.now(), "mode": args.mode, "passed": False})
    try:
        state, source = http.read_json(STATE), http.read_json(http.SOURCE)
        assert state["base"] == source["base"] == BASE == "http://127.0.0.1:8091"
        if args.mode == "restart":
            restart(state, source, args.restart_evidence)
        else:
            {"probe": probe, "capture": capture}[args.mode](state, source)
        write_json(ROOT / (".dev/m2-04-platform-" + args.mode + ".json"),
                   {"base": BASE, "completedAt": http.now(), "passed": True, "checks": http.CHECKS})
    except Exception as error:
        write_json(ROOT / ".dev/m2-04-platform-error.json", {"mode": args.mode, "errorType": type(error).__name__,
                   "failedAt": http.now(), "checks": http.CHECKS})
        if args.mode == "restart":
            write_json(public_path, {"origin": BASE, "failedAt": http.now(), "passed": False,
                                    "errorType": type(error).__name__, "checks": http.CHECKS})
        print("FAIL:", args.mode, type(error).__name__, "(see private platform artifacts)", flush=True)
        raise SystemExit(1) from None


if __name__ == "__main__":
    main()
