"""M2-05 controlled HTTP checks on isolated Halo 8091 (stdlib only).

capture: save existing m2.4.1 business and original receipt views before upgrade.
smoke: create dedicated business fixtures and verify audit query permissions/results.
resume: continue the audit/succession checks of an incomplete existing smoke fixture.
seed-probe: call the separately deployed probe and save its private synthetic fixture.
probe: read the private report saved by seed-probe and verify controlled HTTP queries.
restart: compare persisted business, permissions and audit results after a real restart.

Never installs, deploys, restarts, writes generic Extensions or changes reused users'
native roles. Credentials, receipt tokens and controlled views stay in ignored .dev;
public evidence contains labels/statuses only, never whole audit-day documents.
"""

import argparse
from datetime import date, datetime, timedelta, timezone
import json
import sys
from urllib.parse import urlencode
import uuid

from m0_smoke import API, BASE, ROOT, STATE, STORE, request
from m1_01_smoke import write_json
from m2_03_smoke import edit_command, qso_input


SOURCE = ROOT / ".dev/m2-03-fixture.json"
FIXTURE = ROOT / ".dev/m2-05-fixture.json"
CAPTURE = ROOT / ".dev/m2-05-upgrade-before.json"
PROBE = ROOT / ".dev/m2-05-probe-fixture.json"
GOV = API + "/instance-governance"
CHECKS = []


def read_json(path):
    return json.loads(path.read_text(encoding="utf-8"))


def key():
    return str(uuid.uuid4())


def now():
    return datetime.now(timezone.utc).isoformat()


def call(method, path, body=None, user=None, statuses=(200,), label="controlled HTTP"):
    status, result = request(method, path, body, user=user)
    CHECKS.append({"check": label, "status": status, "passed": status in statuses})
    assert status in statuses, f"{label}: expected HTTP {statuses}, got {status}"
    return result


def check(condition, label):
    CHECKS.append({"check": label, "passed": bool(condition)})
    assert condition, label
    print("PASS:", label, flush=True)


def query(user, instance_id=None, **params):
    path = API + ("/instances/" + instance_id if instance_id else "") + "/audit"
    return call("GET", path + "?" + urlencode(params), user=user, label="controlled audit query")


def range_query(user, start, end, instance_id=None, **filters):
    return query(user, instance_id, **{"from": start, "to": end, **filters})


def all_rows(user, start, end, instance_id=None, **filters):
    first = range_query(user, start, end, instance_id, page=1, size=100, **filters)
    check(set(first) == {"from", "to", "zone", "items", "page", "size", "total"}
          and first["from"] == start and first["to"] == end and first["zone"] == "UTC",
          "range response has explicit inclusive UTC bounds and pagination")
    rows = list(first["items"])
    for page in range(2, (first["total"] + 99) // 100 + 1):
        response = range_query(user, start, end, instance_id, page=page, size=100, **filters)
        check(response["total"] == first["total"], "read-only audit pagination has stable total")
        rows.extend(response["items"])
    check(len(rows) == first["total"] and len({row["id"] for row in rows}) == len(rows),
          "range count matches all pages without duplicate events")
    check(rows == sorted(rows, key=event_order, reverse=True), "range orders occurredAt and event ID descending")
    return rows


def event_order(row):
    # Parse Instants: lexical ordering differs for fractional/nonfractional UTC values.
    return datetime.fromisoformat(row["occurredAt"].replace("Z", "+00:00")), row["id"]


def legacy_snapshot(admin):
    current, old = read_json(ROOT / ".dev/m2-04-fixture.json"), read_json(ROOT / ".dev/m2-02-fixture.json")
    base = API + "/instances/" + current["instanceId"]
    old_base = API + "/instances/" + old["instanceId"]
    return {
        "instance": call("GET", base, user=admin),
        "activity": call("GET", base + "/activities/" + current["activityId"], user=admin),
        "qso": call("GET", base + "/qsos/" + current["qsoId"], user=admin),
        "card": call("GET", base + "/cards/" + current["cardId"], user=admin),
        "bureau": call("GET", API + "/bureaus/" + current["bureauId"], user=admin),
        "oldQso": call("GET", old_base + "/qsos/" + old["qsoId"], user=admin),
        "oldParcel": call("GET", old_base + "/parcels/" + old["parcelId"], user=admin),
        "oldCard": call("GET", old_base + "/cards/" + old["cardId"] + "/status", user=admin),
        "originalReceipt": call("POST", "/apis/api.qsl.halo.run/v1alpha1/receipt/view", old["receipt"]),
    }


def capture(admin):
    snapshot = legacy_snapshot(admin)
    if CAPTURE.exists():
        check(snapshot == read_json(CAPTURE)["snapshot"], "existing pre-upgrade capture is preserved and still matches")
    else:
        write_json(CAPTURE, {"base": BASE, "recordedAt": now(), "snapshot": snapshot})
        check(True, "m2.4.1 controlled business and original receipt views captured privately")
    check(legacy_snapshot(admin) == snapshot,
          "controlled reads preserve business versions and modification fields; card content reads may add READ_CONTENT")


def compare_legacy(admin):
    check(legacy_snapshot(admin) == read_json(CAPTURE)["snapshot"],
          "upgrade/restart preserves m2.4.1 business fields, versions and original receipt result")


def grants(base, owner, target, level, current=None):
    values = {"p01": level, "p02": level, "p03": level}
    if current is None:
        return call("POST", base + "/grants", {"requestId": key(), "username": target["name"], **values},
                    owner, (201,), "create grant only on dedicated M205 instance")
    return call("PUT", base + "/grants/" + current["grantId"],
                {"version": current["version"], "active": True, **values}, owner,
                label="adjust grant only on dedicated M205 instance")


def block(admin, instance_id, blocked):
    path = GOV + "/" + instance_id
    current = call("GET", path, user=admin)
    return call("PUT", path + "/block", {"version": current["version"], "blocked": blocked}, admin,
                label="block state changes only dedicated M205 instance")


def assign(admin, instance_id, username):
    path = GOV + "/" + instance_id
    current = call("GET", path, user=admin)
    target = call("POST", path + "/owner-target", {"username": username}, admin)
    return call("PUT", path + "/owner", {"version": current["version"], "username": username,
                "accountCreatedAt": target["accountCreatedAt"]}, admin,
                label="owner succession changes only dedicated M205 instance")


def denied_audit(actor, instance_id, start, end, label):
    for params in ({"from": start, "to": end}, {"date": start}):
        call("GET", API + "/instances/" + instance_id + "/audit?" + urlencode(params),
             user=actor, statuses=(401, 403), label=label)


def verify_queries(admin, owner, fixture):
    start, end = fixture["from"], fixture["to"]
    instance_id, other_id = fixture["instanceId"], fixture["otherInstanceId"]
    own = all_rows(owner, start, end, instance_id)
    super_own = all_rows(admin, start, end, instance_id)
    site_own = all_rows(admin, start, end, callsignId=instance_id)
    check(own == super_own == site_own and all(row["callsignId"] == instance_id for row in own),
          "owner and superadmin see identical instance events and filtered totals")
    other = all_rows(admin, start, end, other_id)
    check(bool(own) and bool(other) and not ({row["id"] for row in own} & {row["id"] for row in other}),
          "same UTC day has separate instance events and totals")
    target = next(row for row in own if row["objectId"] == fixture["qsoId"] and row["action"] == "MANUAL_UPDATE")
    for field in ("actor", "resource", "action", "objectId"):
        filtered = all_rows(owner, start, end, instance_id, **{field: target[field]})
        expected = [row for row in own if row[field] == target[field]]
        check(filtered == expected, "exact " + field + " filter applies before count and pagination")
        check(not all_rows(owner, start, end, instance_id, **{field: target[field] + "-absent"}),
              "nonmatching " + field + " returns no approximate matches")
    filters = {field: target[field] for field in ("actor", "resource", "action", "objectId")}
    check(all_rows(owner, start, end, instance_id, **filters) == [target],
          "combined exact filters identify the original QSO edit event")
    page = range_query(owner, start, end, instance_id, size=1, page=1)
    next_page = range_query(owner, start, end, instance_id, size=1, page=2)
    check(page["total"] == next_page["total"] == len(own) and page["items"] == own[:1]
          and next_page["items"] == own[1:2], "small pages preserve filtered total and descending order")
    day = query(owner, instance_id, date=start, objectId=fixture["qsoId"], size=100)
    check("date" in day and "from" not in day and day["zone"] == "UTC"
          and day["items"] == sorted(day["items"], key=event_order),
          "published legacy single-day protocol retains ascending order and date shape")
    for days in (7, 30, 45):
        beginning = (date.fromisoformat(end) - timedelta(days=days - 1)).isoformat()
        range_query(owner, beginning, end, instance_id, objectId=fixture["qsoId"])
    check(True, "last seven/thirty days and custom range beyond thirty-one days accepted")
    before = range_query(owner, start, end, instance_id, objectId=fixture["qsoId"])
    after = range_query(owner, start, end, instance_id, objectId=fixture["qsoId"])
    check(before == after, "audit query is read-only and does not generate new business audit events")
    for params in ({"from": "2026-02-30", "to": end}, {"from": end}, {"to": end},
                   {"from": "9999-12-31", "to": "0001-01-01"},
                   {"from": start, "to": end, "page": 0}, {"from": start, "to": end, "size": 101}):
        call("GET", API + "/audit?" + urlencode(params), user=admin, statuses=(400,),
             label="invalid range or pagination rejected")
    range_query(admin, "0001-01-01", "9999-12-31", objectId=fixture["qsoId"])
    check(True, "full legal UTC date range has no arbitrary span limit")
    return {"qsoEvents": all_rows(owner, start, end, instance_id, objectId=fixture["qsoId"]),
            "otherQsoEvents": all_rows(admin, start, end, other_id, objectId=fixture["otherQsoId"])}


def smoke(admin, source):
    assert CAPTURE.exists(), "Run capture on m2.4.1 before upgrading"
    assert not FIXTURE.exists(), "M205 fixture already exists; use restart or inspect the private partial fixture"
    owner, operator, viewer = [source["users"][name] for name in ("owner", "operator", "viewer")]
    successor = read_json(ROOT / ".dev/m2-02-fixture.json")["users"]["new"]
    fixture = {"base": BASE, "from": datetime.now(timezone.utc).date().isoformat(), "successor": successor}
    first = call("POST", API + "/instances", {"requestId": key(), "callsign": "BI1M205"}, owner, (201,))
    second = call("POST", API + "/instances", {"requestId": key(), "callsign": "BI1M205"}, owner, (201,))
    fixture.update(instanceId=first["callsignId"], otherInstanceId=second["callsignId"])
    write_json(FIXTURE, fixture)
    base = API + "/instances/" + fixture["instanceId"]
    for actor in (owner, operator, viewer, None):
        for path in ("/audit", "/audit/instances"):
            call("GET", API + path + "?" + urlencode({"from": fixture["from"], "to": fixture["from"]}),
                 user=actor, statuses=(401, 403), label="all-site audit and selector require superadmin")
    check(call("GET", API + "/audit/instances", user=admin) == call("GET", API + "/instances", user=admin),
          "superadmin audit selector retains existing controlled instance list shape")
    for target in (operator, successor):
        grant = None
        for level in ("READ", "OPERATE", "MANAGE"):
            grant = grants(base, owner, target, level, grant)
            permissions = call("GET", base, user=target)["permissions"]
            check(not permissions["readAudit"], "shared " + level + " has no audit permission regardless of native role")
            denied_audit(target, fixture["instanceId"], fixture["from"], fixture["from"],
                         "shared " + level + " cannot access old or range instance audit")
    for actor in (viewer, None):
        denied_audit(actor, fixture["instanceId"], fixture["from"], fixture["from"], "anonymous/visitor audit denied")
    qso = call("POST", base + "/qsos", qso_input("BG4M205", stationCallsign="BI1M205"), owner, (201,))
    qso = call("PUT", base + "/qsos/" + qso["qsoId"], edit_command(qso, qth="M205审计更正地点"), operator)
    second_base = API + "/instances/" + fixture["otherInstanceId"]
    other_qso = call("POST", second_base + "/qsos", qso_input("BH4M205", stationCallsign="BI1M205"), owner, (201,))
    fixture.update(qsoId=qso["qsoId"], otherQsoId=other_qso["qsoId"], to=datetime.now(timezone.utc).date().isoformat())
    write_json(FIXTURE, fixture)
    for actor in (admin, owner, operator, successor, viewer, None):
        for suffix in ("", "/audit-" + fixture["from"], "?watch=true"):
            for method in ("GET", "HEAD"):
                call(method, STORE + "/dailyaudits" + suffix, user=actor, statuses=(401, 403),
                     label="generic DailyAudit collection/item/watch cannot bypass visibility")
    for actor in (admin, owner):
        for method, suffix in (("POST", ""), ("PUT", "/audit-" + fixture["from"])):
            call(method, STORE + "/dailyaudits" + suffix, {}, actor, (403,),
                 "generic DailyAudit write cannot bypass controlled APIs")
    finish_smoke(admin, source, fixture)


def finish_smoke(admin, source, fixture):
    owner = source["users"]["owner"]
    successor = fixture["successor"]
    base = API + "/instances/" + fixture["instanceId"]
    second_base = API + "/instances/" + fixture["otherInstanceId"]
    current = call("GET", GOV + "/" + fixture["instanceId"], user=admin)
    assert current["ownerUsername"] == owner["name"] and not current["blocked"], "Inspect partial governance state before continuing"
    qso = call("GET", base + "/qsos/" + fixture["qsoId"], user=admin)
    other_qso = call("GET", second_base + "/qsos/" + fixture["otherQsoId"], user=admin)
    fixture["auditSnapshot"] = verify_queries(admin, owner, fixture)
    check(call("GET", base + "/qsos/" + fixture["qsoId"], user=admin) == qso
          and call("GET", second_base + "/qsos/" + fixture["otherQsoId"], user=admin) == other_qso,
          "audit filtering and pagination preserve QSO content, versions and modification fields")
    # Transfer only the new test instance. Reused accounts and older fixtures stay intact.
    assign(admin, fixture["instanceId"], successor["name"])
    denied_audit(owner, fixture["instanceId"], fixture["from"], fixture["to"], "former owner loses audit after succession")
    check(bool(all_rows(successor, fixture["from"], fixture["to"], fixture["instanceId"], objectId=qso["qsoId"])),
          "current eligible owner reads historical instance audit after succession")
    block(admin, fixture["instanceId"], True)
    try:
        denied_audit(successor, fixture["instanceId"], fixture["from"], fixture["to"], "blocked instance denies ordinary owner audit")
        check(bool(all_rows(admin, fixture["from"], fixture["to"], fixture["instanceId"], objectId=qso["qsoId"])),
              "superadmin retains read-only audit access to blocked instance")
    finally:
        block(admin, fixture["instanceId"], False)
    assign(admin, fixture["instanceId"], owner["name"])
    denied_audit(successor, fixture["instanceId"], fixture["from"], fixture["to"],
                 "later succession does not restore old shared audit permission")
    check(not call("GET", base + "/grants", user=owner)["items"][0]["effective"],
          "succession preserves ineffective historical shared grants")
    fixture["businessSnapshot"] = {"instance": call("GET", base, user=admin),
        "qso": call("GET", base + "/qsos/" + fixture["qsoId"], user=admin),
        "otherQso": call("GET", second_base + "/qsos/" + fixture["otherQsoId"], user=admin)}
    fixture["complete"] = True
    compare_legacy(admin)
    write_json(FIXTURE, fixture)


def resume(admin, source):
    fixture = read_json(FIXTURE)
    assert fixture["base"] == BASE and not fixture.get("complete"), "Only incomplete dedicated fixtures may resume"
    assert all(name in fixture for name in ("instanceId", "otherInstanceId", "qsoId", "otherQsoId", "from", "to", "successor")), "Business fixture is incomplete; inspect without rebuilding"
    finish_smoke(admin, source, fixture)


def probe(admin, source):
    report = read_json(PROBE)
    fixture = report.get("fixture", report)
    start, end, events = fixture["from"], fixture["to"], fixture["events"]
    check(bool(events) and any(row.get("callsignId") is None for row in events), "platform probe supplied cross-day public audit fixture")
    # Every read is narrowed to a probe object; never copy unrelated audit-day documents.
    all_events = []
    for object_id in sorted({row["objectId"] for row in events}):
        all_events.extend(all_rows(admin, start, end, objectId=object_id))
    bounded = [row for row in events if start <= row["occurredAt"][:10] <= end]
    expected_ids = {row["id"] for row in bounded}
    actual = {row["id"]: row for row in all_events}
    check(expected_ids == actual.keys() and all(actual[row["id"]] == row for row in bounded),
          "real platform cross-day audit fixtures survive controlled HTTP without changed values")
    expected_page = sorted(bounded, key=event_order, reverse=True)
    small_page = range_query(admin, start, end, objectId=fixture["objectId"], page=2, size=2)
    check(small_page["total"] == len(bounded) and small_page["items"] == expected_page[2:4],
          "cross-day HTTP pagination keeps tie order and complete filtered total")
    eligible_instances = 0
    for instance_id in sorted({row["callsignId"] for row in events if row.get("callsignId") is not None}):
        for object_id in sorted({row["objectId"] for row in events}):
            result = all_rows(admin, start, end, instance_id, objectId=object_id)
            expected = sorted([row for row in bounded if row.get("callsignId") == instance_id
                               and row["objectId"] == object_id], key=event_order, reverse=True)
            check(result == expected, "cross-day instance filter excludes public and other-instance events before total")
            check(all_rows(admin, start, end, callsignId=instance_id, objectId=object_id) == expected,
                  "all-site callsign filter matches exact cross-day instance rows and total")
        owner = source["users"]["owner"]
        status, instance = request("GET", API + "/instances/" + instance_id, user=owner)
        check(status in (200, 403), "probe ordinary-owner visibility has explicit controlled status")
        if status == 200 and instance["permissions"]["readAudit"]:
            eligible_instances += 1
            for object_id in sorted({row["objectId"] for row in events}):
                check(all_rows(owner, start, end, instance_id, objectId=object_id)
                      == all_rows(admin, start, end, instance_id, objectId=object_id),
                      "eligible owner has the same cross-day bounded results as superadmin")
        else:
            denied_audit(owner, instance_id, start, end, "other probe instance remains private to its owner")
    check(eligible_instances > 0, "cross-day fixture includes an eligible ordinary owner instance")
    for field in ("actor", "resource", "action", "objectId"):
        for value in sorted({row[field] for row in bounded}):
            expected = sorted([row for row in bounded if row[field] == value], key=event_order, reverse=True)
            # Unique probe object keeps filtering independent from unrelated site business.
            filters = {"objectId": fixture["objectId"], field: value}
            check(all_rows(admin, start, end, **filters) == expected,
                  "cross-day exact " + field + " filter precedes pagination and total")
    for day in sorted({row["occurredAt"][:10] for row in events}):
        for object_id in sorted({row["objectId"] for row in events}):
            actual_day = all_rows(admin, day, day, objectId=object_id)
            expected = sorted([row for row in events if row["occurredAt"][:10] == day
                               and row["objectId"] == object_id], key=event_order, reverse=True)
            check(actual_day == expected, "inclusive UTC single-day bounds keep midnight and end-of-day events")


def seed_probe(admin, source):
    assert not PROBE.exists(), "Probe fixture already exists; use probe for read-only verification"
    path = "/apis/console.api.qslauditqueryprobe.halo.run/v1alpha1/verify?" + urlencode({
        "owner": source["users"]["owner"]["name"],
    })
    status, report = request("POST", path, user=admin)
    CHECKS.append({"check": "explicit platform probe creates isolated synthetic events", "status": status,
                   "passed": status == 200})
    if status == 500:
        report = call("GET", "/apis/console.api.qslauditqueryprobe.halo.run/v1alpha1/result", user=admin,
                      label="retrieve failed platform probe report for private diagnosis")
    # Save the synthetic fixture even when a probe assertion fails, so root can investigate.
    write_json(PROBE, report)
    check(status == 200 and report.get("passed") and bool(report.get("checks"))
          and all(row.get("passed") for row in report["checks"]),
          "real audit platform probe assertions passed")
    probe(admin, source)


def restart(admin, source):
    fixture = read_json(FIXTURE)
    assert fixture.get("complete"), "Smoke fixture is incomplete"
    base, other = [API + "/instances/" + fixture[name] for name in ("instanceId", "otherInstanceId")]
    actual = {"instance": call("GET", base, user=admin),
              "qso": call("GET", base + "/qsos/" + fixture["qsoId"], user=admin),
              "otherQso": call("GET", other + "/qsos/" + fixture["otherQsoId"], user=admin)}
    check(actual == fixture["businessSnapshot"], "real restart preserves dedicated business versions and modification fields")
    check(verify_queries(admin, source["users"]["owner"], fixture) == fixture["auditSnapshot"],
          "real restart preserves original QSO audit IDs, values, filters and totals")
    denied_audit(fixture["successor"], fixture["instanceId"], fixture["from"], fixture["to"],
                 "restart preserves revoked former-owner/shared audit access")
    call("GET", "/apis/console.api.qslauditqueryprobe.halo.run/v1alpha1/result", user=admin,
         statuses=(404,), label="ordinary package excludes the audit query platform probe")
    compare_legacy(admin)
    if PROBE.exists():
        probe(admin, source)


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=("capture", "smoke", "resume", "seed-probe", "probe", "restart"))
    args = parser.parse_args()
    passed = False
    try:
        state, source = read_json(STATE), read_json(SOURCE)
        assert state["base"] == source["base"] == BASE == "http://127.0.0.1:8091"
        if args.mode == "capture":
            capture(state["admin"])
        else:
            globals()[args.mode.replace("-", "_")](state["admin"], source)
        passed = True
    except Exception as error:
        # Avoid exception text: authentication/tool errors can embed sensitive response values.
        write_json(ROOT / ".dev/m2-05-http-error.json", {"mode": args.mode,
                   "errorType": type(error).__name__, "checks": CHECKS})
        print("FAIL:", args.mode, type(error).__name__, "(see private HTTP artifacts)", flush=True)
    finally:
        report = {"origin": BASE, "recordedAt": now(), "mode": args.mode, "passed": passed, "checks": CHECKS}
        for prefix in (".dev/", "docs/delivery/evidence/"):
            write_json(ROOT / (prefix + "m2-05-http-" + args.mode + ".json"), report)
    if not passed:
        raise SystemExit(1)


if __name__ == "__main__":
    main()
