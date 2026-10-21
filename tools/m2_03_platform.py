"""M2-03 real-Halo probes and ordinary-package pending recovery, isolated 8091 only.

Run ``probe`` with the halo-test package; it captures a durable pending QSO.
The root workflow installs the ordinary package and actually restarts Halo, then
runs ``restart``. This script never installs packages or restarts containers.

Before restart, the root workflow records Docker inspect evidence in
.dev/m2-03-container-restart.json with containerIdBefore, containerIdAfter,
startedAtBefore and startedAtAfter. Values must come from the actual container,
not a new Python object or freshly constructed Java service.

Credentials and full controlled-API snapshots remain in ignored .dev files.
Only bounded assertion summaries and synthetic IDs are published. Raw Extension
reads remain forbidden, so restart comparisons cover the supported API fields,
versions, pending flags and business audit; internal fields are not compared.
"""

import argparse
from collections import Counter
from datetime import datetime, timezone
import json
from pathlib import Path
import sys
import urllib.error
import urllib.parse
import urllib.request

from m0_smoke import API, BASE, ROOT, STATE, request, session


PROBE = "/apis/console.api.qslreferenceprobe.halo.run/v1alpha1"
FIXTURE = ROOT / ".dev/m2-03-fixture.json"
PLATFORM = ROOT / ".dev/m2-03-platform.json"
CAPTURE = ROOT / ".dev/m2-03-pending-before-restart.json"
RESTART = ROOT / ".dev/m2-03-pending-restart.json"
DOCKER_RESTART = ROOT / ".dev/m2-03-container-restart.json"
ERROR = ROOT / ".dev/m2-03-platform-error.json"
PUBLIC_PLATFORM = ROOT / "docs/delivery/evidence/m2-03-platform.json"
PUBLIC_RESTART = ROOT / "docs/delivery/evidence/m2-03-pending-restart.json"
CHECKS = []
PENDING_LABEL = "pending-reference-left-for-actual-halo-restart"
VERIFICATION_SCOPE = {
    "compared": ["controlled QSO/Profile/Proposal API snapshots", "object versions and pending flags",
                 "original actor/time business audit", "pre-restart probe pending-task evidence"],
    "limitation": "Raw Extension reads are forbidden; no full internal object equality is claimed.",
}
QSO_FIELDS = ("qsoId callsignId activityId qsoDate timeOn stationCallsign call mode band freq myCity myGridsquare qth "
              "address gridsquare callSubject myRig myAntenna myFeedline txPwr rig antenna "
              "feedline rxPwr createdBy createdAt updatedBy updatedAt").split()
SAFE_EVIDENCE_KEYS = {
    "callsignId", "qsoId", "qsoIds", "oldQsoId", "newQsoId", "modelId", "profileId", "candidateId",
    "version", "optimisticVersion", "subjectCount", "candidateCount", "persisted", "approvedMatches",
    "concurrentSuccesses", "concurrentUniqueConflicts", "partialIndexRollback", "sameNameDifferentCategory",
    "operatorSharedMaintenance", "operatorPrivateQsoDenied", "forgedViewerRolesDenied",
    "formalAliasDeduplicated", "repeatNoAdditionalWrite", "adoptKeptId", "oldUsageNotRetrofitted",
    "equivalentEditStaysUnknown", "newQsoAddsUsage", "softDeletePreserved", "manualRestoreSameId",
    "oldQsoUnchanged", "afterCommit", "persistedBeforeRecovery", "auditPendingBeforeRecovery",
    "referencePendingBeforeRecovery", "auditEventsAfterRecovery", "qsoAuditCount", "profileAuditCount",
    "recoveryScope", "rolesResolvedFromHalo", "jvmStart", "preparedJvmStart", "pendingLeftForActualRestart",
    "expectedProfileId", "expectedProfileAbsent", "auditPending", "referencePending", "frozenUnknownCount",
    "contributionId", "createdAt", "occurredAt", "originalActor",
}


def now():
    return datetime.now(timezone.utc).isoformat()


def read_json(path):
    return json.loads(path.read_text(encoding="utf-8"))


def write_json(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def call(method, path, user, body=None, statuses=(200,), label="platform HTTP"):
    status, value = request(method, path, body, user=user)
    CHECKS.append({"check": label, "status": status})
    # Keep arbitrary HTTP bodies and helper exception details out of stdout.
    assert status in statuses, f"{label}: expected HTTP {statuses}, got {status}"
    return value


def check(condition, label):
    assert condition, label
    CHECKS.append({"check": label, "passed": True})
    print("PASS:", label, flush=True)


def instant(value):
    parsed = datetime.fromisoformat(value.replace("Z", "+00:00"))
    assert parsed.tzinfo is not None, "evidence timestamp must include a timezone"
    return parsed.astimezone(timezone.utc)


def public_report(report, status):
    checks = []
    for item in report.get("checks", []):
        evidence = {name: value for name, value in item.get("evidence", {}).items()
                    if name in SAFE_EVIDENCE_KEYS}
        checks.append({"label": item.get("label"), "passed": item.get("passed") is True,
                       "evidence": evidence})
    return {"origin": BASE, "recordedAt": now(), "status": status,
            "passed": status == 200 and report.get("passed") is True,
            "preparedJvmStart": report.get("jvmStart"), "checks": checks}


def probe(state, fixture):
    query = urllib.parse.urlencode({name: fixture["users"][name]["name"]
                                    for name in ("owner", "operator", "viewer")})
    req = urllib.request.Request(BASE + PROBE + "/verify?" + query, method="POST", headers={
        "Accept": "application/json", "X-Requested-With": "XMLHttpRequest",
    })
    try:
        with session(state["admin"]).open(req, timeout=600) as response:
            status, raw = response.status, response.read()
    except urllib.error.HTTPError as error:
        status, raw = error.code, error.read()
    try:
        report = json.loads(raw)
    except (ValueError, UnicodeDecodeError):
        write_json(PLATFORM, {"base": BASE, "status": status, "responseBytes": len(raw), "json": False})
        raise AssertionError("shared platform response was not JSON") from None
    write_json(PLATFORM, {"base": BASE, "receivedAt": now(), "status": status, "report": report})
    write_json(PUBLIC_PLATFORM, public_report(report, status))
    for item in report.get("checks", []):
        print("PASS:" if item.get("passed") else "FAIL:", item.get("label", "unknown-check"), flush=True)
    check(status == 200 and report.get("passed") is True and len(report.get("checks", [])) == 29
          and all(item.get("passed") is True for item in report["checks"]),
          "29 real shared-reference platform checks passed")
    capture(state, fixture)


def site_events(admin, object_id, occurred_at):
    query = urllib.parse.urlencode({"date": occurred_at[:10], "objectId": object_id, "page": 1, "size": 100})
    listing = call("GET", API + "/audit?" + query, admin, label="site-filtered synthetic object audit")
    assert listing["total"] == len(listing["items"]), "fixture audit unexpectedly needs more pages"
    rows = sorted(listing["items"], key=lambda item: (item["occurredAt"], item["id"]))
    assert len({item["id"] for item in rows}) == len(rows), "duplicate audit event identity"
    return rows


def paths(sample):
    base = API + "/instances/" + sample["callsignId"]
    return base, base + "/qsos/" + sample["qsoId"]


def proposal_snapshot(admin, qso):
    name = qso["rig"]
    assert name, "restart fixture must contain one counterpart unknown equipment value"
    query = urllib.parse.urlencode({"query": name, "status": "PENDING", "page": 1, "size": 100})
    listing = call("GET", API + "/equipment-proposals?" + query, admin, label="frozen unknown proposal lookup")
    assert listing["total"] == 1 and len(listing["items"]) == 1, "frozen unknown proposal identity is not unique"
    value = listing["items"][0]
    assert value["status"] == "PENDING" and value["name"] == name
    return value


def capture(state, fixture):
    saved = read_json(PLATFORM)
    assert saved["base"] == BASE and saved["status"] == 200 and saved["report"]["passed"] is True
    sample = next(item["evidence"] for item in saved["report"]["checks"] if item["label"] == PENDING_LABEL)
    assert sample["preparedJvmStart"] == saved["report"]["jvmStart"]
    assert sample["originalActor"] == fixture["users"]["owner"]["name"]
    _, qso_path = paths(sample)
    admin, owner = state["admin"], fixture["users"]["owner"]
    view = call("GET", qso_path, owner, label="capture owner-visible pending QSO")
    pending_status = call("GET", PROBE + "/restart-status/" + sample["callsignId"] + "/" + sample["qsoId"],
                          admin, label="capture probe evidence of persistent pending task")
    assert pending_status["currentJvmStart"] == sample["preparedJvmStart"], "capture must precede the actual Halo restart"
    check(view["referencePending"] and not view["auditPending"]
          and pending_status["referencePending"] and not pending_status["auditPending"],
          "saved QSO retains only shared-reference work before actual restart")
    check(all(pending_status[field] == sample[field] for field in
              ("contributionId", "originalActor", "occurredAt", "subject", "version", "frozenUnknownCount")),
          "probe evidence confirms original pending actor, UTC time, subject and version")
    assert view["version"] == sample["version"] and view["createdAt"] == sample["createdAt"] == sample["occurredAt"]
    assert pending_status["frozenUnknownCount"] == 1 and view["myRig"] is None
    check(True, "pre-restart probe confirms frozen unknown equipment classification")
    call("GET", API + "/shared-profiles/" + sample["expectedProfileId"], admin, statuses=(404,),
         label="expected shared profile absent before actual restart")
    proposal = proposal_snapshot(admin, view)
    before_events = {
        "qso": site_events(admin, sample["qsoId"], sample["occurredAt"]),
        "profile": site_events(admin, sample["expectedProfileId"], sample["occurredAt"]),
        "proposal": site_events(admin, proposal["id"], sample["occurredAt"]),
    }
    assert len(before_events["qso"]) == 1 and len(before_events["proposal"]) == 1 and before_events["profile"] == []
    check(True, "pending fixture has original QSO/proposal audits and no premature profile audit")
    write_json(CAPTURE, {"base": BASE, "capturedAt": now(), "fixture": sample, "view": view,
                         "pendingProbeEvidence": pending_status, "proposal": proposal,
                         "events": before_events, "verificationScope": VERIFICATION_SCOPE})


def docker_restart_evidence(path, sample):
    evidence = read_json(path)
    for field in ("containerIdBefore", "containerIdAfter", "startedAtBefore", "startedAtAfter"):
        assert isinstance(evidence.get(field), str) and evidence[field], "actual Docker restart evidence is incomplete"
    before, after = instant(evidence["startedAtBefore"]), instant(evidence["startedAtAfter"])
    prepared = datetime.fromtimestamp(sample["preparedJvmStart"] / 1000, timezone.utc)
    created = instant(sample["createdAt"])
    check(before <= prepared <= created < after,
          "actual Docker start moved past captured pending QSO and its prior JVM start")
    return {field: evidence[field] for field in
            ("containerIdBefore", "containerIdAfter", "startedAtBefore", "startedAtAfter")}


def ordinary_package(admin):
    for group in ("qslprobe", "qslauditprobe", "qslqsoprobe", "qslstockprobe", "qslproductionprobe",
                  "qslparcelprobe", "qslreturnprobe", "qslgrantprobe", "qslgovernanceprobe", "qslreferenceprobe"):
        call("GET", "/apis/console.api." + group + ".halo.run/v1alpha1/result", admin, statuses=(404,),
             label="ordinary package excludes " + group)
    check(True, "ordinary package excludes all ten platform probe endpoints")


def restart(state, fixture, restart_evidence):
    saved = read_json(CAPTURE)
    assert saved["base"] == BASE
    sample, admin, owner = saved["fixture"], state["admin"], fixture["users"]["owner"]
    assert owner["name"] == sample["originalActor"]
    actual_restart = docker_restart_evidence(restart_evidence, sample)
    _, qso_path = paths(sample)
    view_before = call("GET", qso_path, owner, label="pending QSO after actual restart")
    check(view_before == saved["view"],
          "actual restart preserves every controlled QSO field, exact version and pending flag")
    check(proposal_snapshot(admin, view_before) == saved["proposal"],
          "actual restart preserves controlled pending proposal fields and original version")
    check(site_events(admin, sample["qsoId"], sample["occurredAt"]) == saved["events"]["qso"]
          and site_events(admin, sample["expectedProfileId"], sample["occurredAt"]) == [],
          "actual restart did not silently complete shared work or rewrite original audit")
    ordinary_package(admin)
    # Record the observable before-state before issuing the ordinary recovery action.
    write_json(RESTART, {"base": BASE, "startedAt": now(), "fixture": sample,
                         "dockerRestart": actual_restart, "beforeResume": {"qso": view_before},
                         "verificationScope": VERIFICATION_SCOPE, "checks": CHECKS})
    recovered = call("POST", qso_path + "/resume-reference", admin, label="ordinary API resumes persisted shared work")
    check(not recovered["referencePending"] and not recovered["auditPending"]
          and call("GET", qso_path, owner, label="controlled QSO reread after ordinary recovery") == recovered,
          "ordinary recovery clears pending flags and the saved QSO rereads consistently")
    check(all(recovered.get(field) == saved["view"].get(field) for field in QSO_FIELDS),
          "ordinary recovery preserves all controlled QSO content and original actors/times")
    assert recovered["version"] > sample["version"]
    check(recovered["contactProfileId"] == sample["expectedProfileId"], "recovery links the expected original target profile")
    profile_path = API + "/shared-profiles/" + recovered["contactProfileId"]
    profile = call("GET", profile_path, admin, label="shared profile after recovery")
    rows = profile["candidates"]
    counts = Counter(row["field"] for row in rows)
    check(counts == {"QTH": 1, "GRID": 1, "POWER": 1} and all(not row["deleted"] for row in rows)
          and all(row.get("modelId") is None for row in rows) and len({row["id"] for row in rows}) == 3,
          "recovery accumulates each known field exactly once and never adds unknown equipment usage")
    assert not profile["auditPending"]
    check(all(row["createdBy"] == sample["originalActor"] and row["updatedBy"] == sample["originalActor"]
              and row["createdAt"] == sample["occurredAt"] and row["updatedAt"] == sample["occurredAt"] for row in rows),
          "recovered candidates retain original triggering operator and UTC occurrence")
    check(profile["createdBy"] == sample["originalActor"] and profile["updatedBy"] == sample["originalActor"]
          and profile["createdAt"] == sample["occurredAt"] and profile["updatedAt"] == sample["occurredAt"],
          "recovered profile records original actor and time instead of administrator retry identity")
    proposal_after = proposal_snapshot(admin, saved["view"])
    check(proposal_after == saved["proposal"], "recovery reuses one unknown proposal without rewriting or adopting it")
    qso_events = site_events(admin, sample["qsoId"], sample["occurredAt"])
    profile_events = site_events(admin, sample["expectedProfileId"], sample["occurredAt"])
    proposal_events = site_events(admin, proposal_after["id"], sample["occurredAt"])
    check(qso_events == saved["events"]["qso"] and proposal_events == saved["events"]["proposal"],
          "ordinary recovery neither duplicates nor rewrites original QSO and proposal audit")
    check(len(profile_events) == 2
          and Counter(row["action"] for row in profile_events) == {"CREATE_FROM_QSO": 1, "SUPPLEMENT_FROM_QSO": 1}
          and all(row["actor"] == sample["originalActor"] and row["occurredAt"] == sample["occurredAt"]
                  and row.get("callsignId") is None and row["objectId"] == sample["expectedProfileId"] for row in profile_events),
          "shared audit appends one create and one supplement with original actor and UTC time")
    repeat = call("POST", qso_path + "/resume-reference", admin, label="repeat ordinary reference recovery")
    check(repeat == recovered and call("GET", qso_path, owner, label="controlled QSO after repeated recovery") == recovered
          and call("GET", profile_path, admin, label="controlled profile after repeated recovery") == profile
          and site_events(admin, sample["expectedProfileId"], sample["occurredAt"]) == profile_events,
          "repeated recovery preserves controlled versions, candidates and audit events")
    result = {"base": BASE, "finishedAt": now(), "fixture": sample, "dockerRestart": actual_restart,
              "beforeResume": {"qso": view_before},
              "afterResume": {"qso": recovered, "profile": profile,
                              "proposal": proposal_after, "qsoEvents": qso_events, "profileEvents": profile_events,
                              "proposalEvents": proposal_events}, "verificationScope": VERIFICATION_SCOPE, "checks": CHECKS}
    write_json(RESTART, result)
    write_json(PUBLIC_RESTART, {"origin": BASE, "completedAt": now(), "passed": True,
                               "callsignId": sample["callsignId"], "qsoId": sample["qsoId"],
                               "profileId": profile["id"], "preparedJvmStart": sample["preparedJvmStart"],
                               "dockerRestart": actual_restart, "beforeVersion": sample["version"],
                               "afterVersion": recovered["version"], "originalActor": sample["originalActor"],
                               "originalAt": sample["occurredAt"], "candidateCounts": dict(counts),
                               "unknownEquipmentUsage": 0, "profileAuditCount": len(profile_events),
                               "verificationScope": VERIFICATION_SCOPE, "checks": CHECKS})


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=("probe", "capture", "restart"))
    parser.add_argument("--restart-evidence", type=Path, default=DOCKER_RESTART,
                        help="JSON containing actual Docker container/start timestamps, supplied by root workflow")
    args = parser.parse_args()
    try:
        state, fixture = read_json(STATE), read_json(FIXTURE)
        assert state["base"] == fixture["base"] == BASE == "http://127.0.0.1:8091"
        if args.mode == "restart":
            restart(state, fixture, args.restart_evidence)
        else:
            {"probe": probe, "capture": capture}[args.mode](state, fixture)
        write_json(ROOT / (".dev/m2-03-platform-" + args.mode + ".json"),
                   {"base": BASE, "finishedAt": now(), "passed": True, "checks": CHECKS})
    except Exception as error:
        # Existing private login helpers may put HTTP bodies in exceptions. Never echo them.
        write_json(ERROR, {"base": BASE, "failedAt": now(), "mode": args.mode,
                           "errorType": type(error).__name__, "checks": CHECKS})
        print("FAIL:", args.mode, type(error).__name__, "(see private platform artifacts)", flush=True)
        raise SystemExit(1) from None


if __name__ == "__main__":
    main()
