"""M0-04 audit checks; only the isolated 127.0.0.1:8091 Halo is supported."""

import argparse
from datetime import datetime, timezone
import json
import sys
from urllib.parse import urlencode
import uuid

from m0_smoke import API, BASE, ROOT, STATE, STORE, expect, request, save, session


ZONE = "UTC"
PROBE = "/apis/console.api.qslauditprobe.halo.run/v1alpha1"


def key():
    return str(uuid.uuid4())


def today():
    return datetime.now(timezone.utc).date().isoformat()


def evidence(name, result):
    (ROOT / (".dev/m0-audit-" + name + ".json")).write_text(
        json.dumps(result, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def audit_page(path, user, date, object_id=None, page=1, size=100):
    params = {"date": date, "page": page, "size": size}
    if object_id is not None:
        params["objectId"] = object_id
    result = expect(request("GET", path + "?" + urlencode(params), user=user), [200], "audit page")
    assert result["date"] == date and result["zone"] == ZONE, "audit day or zone differs"
    assert result["page"] == page and result["size"] == size, "audit pagination differs"
    return result


def change_map(event):
    changes = event["changes"]
    result = {item["field"]: (item["before"], item["after"]) for item in changes}
    assert len(result) == len(changes), "duplicate audit field changes"
    return result


def unchanged_except(before, after, fields):
    assert {key: value for key, value in before.items() if key not in fields} == {
        key: value for key, value in after.items() if key not in fields
    }, "unrelated card business values changed"


def smoke(state):
    a, b = state["m0-owner-a"], state["m0-owner-b"]
    admin, outsider = state["admin"], state["m0-outsider"]
    for user in (a, b, admin, outsider):
        session(user)
    checks = []
    date = today()

    def check(condition, label):
        assert condition, label
        checks.append(label)
        print("PASS:", label)

    def fixture():
        instance = expect(request("POST", API + "/instances", {
            "requestId": key(), "callsign": "TEST-M004",
        }, a), [201], "audit instance")
        base = API + "/instances/" + instance["callsignId"]
        design = expect(request("POST", base + "/carddesigns", {
            "requestId": key(), "name": "M0-04 审计测试卡款",
        }, a), [201], "audit design")
        batch = expect(request("POST", base + "/cardbatches", {
            "requestId": key(), "cardDesignId": design["cardDesignId"],
            "name": "M0-04 审计测试批次", "totalQuantity": 2, "initialAvailable": 2,
        }, a), [201], "audit batch")
        qso = expect(request("POST", base + "/qsos", {
            "requestId": key(), "stationCallsign": "TEST-M004/P", "call": "TEST-DX/P",
            "qsoDate": date, "timeOn": "03:21", "mode": "SSB", "band": "20m",
            "freq": None, "myCity": "北京", "myGridsquare": None, "qth": None,
            "address": "审计测试邮寄地址（非通联地点）", "gridsquare": None,
        }, a), [201], "audit QSO")
        body = {"requestId": key(), "batchId": batch["batchId"], "qsoIds": [qso["qsoId"]]}
        card = expect(request("POST", base + "/cards", body, a), [201], "audited create")
        return base, card, body

    base, card, command = fixture()
    foreign_base, foreign_card, _ = fixture()
    iid, card_id = card["callsignId"], card["cardId"]
    item = base + "/cards/" + card_id
    audit_path = base + "/audit"

    def events():
        result = audit_page(audit_path, a, date, card_id)
        assert result["total"] == len(result["items"]), "fixture unexpectedly needs multiple pages"
        return result["items"]

    def read_added(previous):
        current = events()
        previous_by_id = {event["id"]: event for event in previous}
        current_by_id = {event["id"]: event for event in current}
        assert len(current_by_id) == len(current) == len(previous) + 1, "content response must add exactly one read event"
        assert all(current_by_id.get(event_id) == event for event_id, event in previous_by_id.items()), \
            "content read changed an existing audit event"
        added = [event for event in current if event["id"] not in previous_by_id]
        assert len(added) == 1 and added[0]["action"] == "READ_CONTENT"
        assert added[0]["actor"] == a["name"] and added[0]["changes"] == []
        return current

    initial = events()
    assert len(initial) == 1 and initial[0]["action"] == "CREATE", "create audit missing or duplicated"
    created_event = initial[0]
    check(not card["auditPending"] and created_event["actor"] == a["name"]
          and created_event["occurredAt"] == card["createdAt"]
          and created_event["resource"] == "Card"
          and created_event["objectId"] == card_id and created_event["callsignId"] == iid
          and change_map(created_event) == {
              "cardDesignId": (None, card["cardDesignId"]), "batchId": (None, card["batchId"]),
              "qsoIds": (None, command["qsoIds"][0]), "stage": (None, "CREATION"),
              "released": (None, "false"), "deleted": (None, "false"),
          }, "create records original actor, business time and field values in the UTC day")
    retried = expect(request("POST", base + "/cards", command, a), [201], "same create retry")
    after_retry = read_added(initial)
    summary = expect(request("GET", item + "/status", user=a), [200], "card status")
    acknowledged = expect(request("POST", item + "/retry-audit", user=a), [200], "completed audit retry")
    check(retried == card and acknowledged == summary and events() == after_retry
          and [event for event in after_retry if event["action"] == "CREATE"] == initial,
          "same create keeps one business event, audits returned content, and summary-only audit retry leaves version and events unchanged")

    listing = expect(request("GET", base + "/cards", user=a), [200], "summary list")
    pending = expect(request("GET", base + "/audit-pending", user=a), [200], "pending audit summaries")
    check(listing["total"] == 1 and listing["items"] == [summary]
          and "qsoSnapshots" not in summary and "currentQsoIds" not in summary
          and summary["qsoCount"] == 1 and not summary["auditPending"]
          and pending["items"] == [] and pending["total"] == 0 and events() == after_retry,
          "normal list and status expose summaries without QSO content or read-audit side effects")
    first_read = expect(request("GET", item, user=a), [200], "important content read")
    after_first_read = read_added(after_retry)
    second_read = expect(request("GET", item, user=a), [200], "second important content read")
    after_reads = read_added(after_first_read)
    check(first_read == card and second_read == card
          and expect(request("GET", item + "/status", user=a), [200], "status after reads") == summary,
          "each complete-content read is audited while card business time and version remain unchanged")

    deleted = expect(request("POST", item + "/soft-delete", {"version": card["version"]}, a),
                     [200], "audited soft delete")
    unchanged_except(card, deleted, {"version", "deleted", "deletion", "updatedBy", "updatedAt"})
    assert deleted["deleted"] and deleted["version"] > card["version"] and not deleted["auditPending"]
    after_delete = events()
    assert len(after_delete) == len(after_reads) + 1, "new soft deletion must add only its business audit"
    delete_event = [event for event in after_delete if event["action"] == "SOFT_DELETE"]
    assert len(delete_event) == 1 and change_map(delete_event[0]) == {"deleted": ("false", "true")}
    assert delete_event[0]["occurredAt"] == deleted["updatedAt"] == deleted["deletion"]["at"]
    assert delete_event[0]["actor"] == deleted["updatedBy"] == deleted["deletion"]["actor"] == a["name"]
    released = expect(request("POST", item + "/release", {"version": deleted["version"]}, a),
                      [200], "audited release")
    unchanged_except(deleted, released,
                     {"version", "released", "release", "currentQsoIds", "updatedBy", "updatedAt"})
    after_release = events()
    assert len(after_release) == len(after_delete) + 1, "new release must add only its business audit"
    release_event = [event for event in after_release if event["action"] == "RELEASE"]
    check(released["released"] and released["currentQsoIds"] == [] and not released["auditPending"]
          and released["version"] > deleted["version"] and len(release_event) == 1
          and change_map(release_event[0]) == {
              "released": ("false", "true"), "currentQsoIds": (command["qsoIds"][0], ""),
          } and release_event[0]["occurredAt"] == released["updatedAt"] == released["release"]["at"]
          and release_event[0]["actor"] == released["updatedBy"] == released["release"]["actor"] == a["name"],
          "soft delete and release record only changed fields and retain unrelated snapshots and metadata")
    assert expect(request("POST", item + "/soft-delete", {"version": card["version"]}, a),
                  [200], "repeat soft delete") == released
    after_delete_retry = read_added(after_release)
    assert expect(request("POST", item + "/release", {"version": deleted["version"]}, a),
                  [200], "repeat release") == released
    after_release_retry = read_added(after_delete_retry)
    assert expect(request("POST", base + "/cards", command, a), [201], "old create after release") == released
    all_events = read_added(after_release_retry)
    check([event for event in all_events if event["action"] != "READ_CONTENT"]
          == [event for event in after_release if event["action"] != "READ_CONTENT"]
          and expect(request("GET", item + "/status", user=a), [200], "status after replay")["version"] == released["version"],
          "repeated soft delete, release and old create each audit returned content without duplicating business events or changing card version")

    scoped = audit_page(audit_path, a, date)
    foreign = audit_page(foreign_base + "/audit", a, date)
    foreign_id = foreign_card["callsignId"]
    # M1 also audits instance, default-activity and QSO creation in this scope.
    assert [event for event in scoped["items"] if event["objectId"] == card_id] == all_events
    assert scoped["total"] == len(scoped["items"]) and scoped["total"] > len(all_events)
    assert audit_page(foreign_base + "/audit", a, date, foreign_card["cardId"])["total"] == 1
    assert foreign["total"] == len(foreign["items"]) and all(
        event["callsignId"] == foreign_id for event in foreign["items"])
    assert all(event["callsignId"] == iid for event in scoped["items"])
    assert audit_page(audit_path, a, date, foreign_card["cardId"])["total"] == 0
    paged = []
    for page in range(1, (len(all_events) + 1) // 2 + 1):
        result = audit_page(audit_path, a, date, card_id, page=page, size=2)
        assert result["total"] == len(all_events)
        paged.extend(result["items"])
    assert paged == all_events
    end = audit_page(audit_path, a, date, card_id, page=100, size=2)
    assert end["items"] == [] and end["total"] == len(all_events)
    site = audit_page(API + "/audit", admin, date, card_id)
    check(site["items"] == all_events and site["total"] == len(all_events)
          and audit_page(audit_path, admin, date) == scoped,
          "shared daily audit filters instance and object before pagination and totals; superuser can review both scopes")

    for query in ("date=2026-02-30", "date=2026-1-01", "date=not-a-date", "date=", "page=1",
                  "date=" + date + "&page=0", "date=" + date + "&size=0",
                  "date=" + date + "&size=101", "date=" + date + "&page=1.5"):
        expect(request("GET", audit_path + "?" + query, user=a), [400], "invalid audit input")
    expect(request("GET", foreign_base + "/cards/" + card_id, user=a), [404], "foreign card content")
    expect(request("GET", foreign_base + "/cards/" + card_id + "/status", user=a), [404], "foreign card status")
    expect(request("POST", foreign_base + "/cards/" + card_id + "/retry-audit", user=a), [404], "foreign card retry")
    check(events() == all_events, "invalid dates, pagination and foreign-object requests fail without audit side effects")

    for user in (None, outsider, b):
        for path in (audit_path + "?date=" + date, item, item + "/status",
                     base + "/cards", base + "/audit-pending"):
            expect(request("GET", path, user=user), [401, 403], "private audit or card read")
        expect(request("POST", item + "/retry-audit", user=user), [401, 403], "private audit retry")
    for user in (None, outsider, b, a):
        expect(request("GET", API + "/audit?date=" + date, user=user), [401, 403], "site audit privilege")
    raw = STORE + "/dailyaudits"
    raw_item = raw + "/audit-" + date
    for user in (None, outsider, b, a, admin):
        for method, path, body, media in (
                ("POST", raw, {}, "application/json"),
                ("PUT", raw_item, {}, "application/json"),
                ("PATCH", raw_item, "[]", "application/json-patch+json"),
                ("DELETE", raw_item, None, "application/json")):
            expect(request(method, path, body, user, media), [401, 403], "raw audit write denied")
        if user != admin:
            for path in (raw, raw_item):
                expect(request("GET", path, user=user), [401, 403], "raw daily audit read denied")
    raw_day = expect(request("GET", raw_item, user=admin), [200], "superuser native audit storage read")
    check(raw_day["spec"]["date"] == date and events() == all_events,
          "owner, another owner, outsider, anonymous and superuser enforce audit scope; raw audit writes are blocked for all")
    for user in (None, outsider, b, a, admin):
        for path in (STORE + "/cards", STORE + "/cards/" + card_id, STORE + "/cards?watch=true"):
            expect(request("GET", path, user=user), [401, 403], "raw card read cannot bypass important-read audit")
        expect(request("HEAD", STORE + "/cards/" + card_id, user=user), [401, 403], "raw card HEAD denied")
    check(events() == all_events,
          "generic card get, list, watch and HEAD are blocked even for superuser to prevent unaudited snapshot access")

    assert today() == date, "test crossed the UTC day boundary; rerun to keep one-day fixture assertions"
    final_summary = expect(request("GET", item + "/status", user=a), [200], "restart summary fixture")
    state["auditPersistence"] = {"date": date, "callsignId": iid, "card": released,
                                 "summary": final_summary, "events": all_events,
                                 "foreignCallsignId": foreign_id, "foreignCardId": foreign_card["cardId"]}
    save(state)
    evidence("http", {"checkedAt": datetime.now(timezone.utc).isoformat(), "base": BASE,
                      "passed": checks, "date": date, "zone": ZONE, "callsignId": iid,
                      "cardId": card_id, "eventIds": [event["id"] for event in all_events]})


def verify_restart(state):
    expected = state["auditPersistence"]
    owner, admin = state["m0-owner-a"], state["admin"]
    base = API + "/instances/" + expected["callsignId"]
    item = base + "/cards/" + expected["card"]["cardId"]
    actual = expect(request("GET", item + "/status", user=owner), [200], "restart card summary")
    assert actual == expected["summary"], "card business state or version changed after restart"
    page = audit_page(base + "/audit", owner, expected["date"])
    assert page["items"] == expected["events"] and page["total"] == len(expected["events"]), \
        "daily audit events changed after restart"
    content = expect(request("GET", item, user=owner), [200], "restart card content")
    assert content == expected["card"], "card content, snapshots or business timestamps changed after restart"
    for path in (PROBE, "/apis/console.api.qslprobe.halo.run/v1alpha1"):
        expect(request("GET", path + "/result", user=admin), [404], "normal package excludes probe")
    plugin = expect(request("GET", "/apis/plugin.halo.run/v1alpha1/plugins/qsl-management", user=admin),
                    [200], "installed plugin version")
    result = {"checkedAt": datetime.now(timezone.utc).isoformat(), "base": BASE,
              "version": plugin["spec"]["version"], "callsignId": expected["callsignId"],
              "cardId": expected["card"]["cardId"], "cardUnchanged": True,
              "auditEventsUnchangedBeforeContentRead": True,
              "eventIds": [event["id"] for event in expected["events"]], "probeEndpointStatus": 404}
    if "auditPendingFixture" in state:
        result["pendingRecovery"] = recover_pending(state["auditPendingFixture"], admin)
        # The deliberately failed fixture is consumed only after verified recovery.
        del state["auditPendingFixture"]
        save(state)
    evidence("restart", result)
    print("PASS: real restart preserves daily audit events and card snapshots, state, version and business time")


def recover_pending(fixture, admin):
    base = API + "/instances/" + fixture["callsignId"]
    item = base + "/cards/" + fixture["cardId"]
    before = expect(request("GET", item + "/status", user=admin), [200], "restart pending status")
    assert before["auditPending"] and before["version"] == fixture["version"], "pending audit was lost after restart"
    for field in ("createdBy", "createdAt", "updatedBy", "updatedAt"):
        assert before[field] == fixture[field], "pending business actor/time changed after restart"
    pending = expect(request("GET", base + "/audit-pending", user=admin), [200], "discover pending audit")
    assert pending["total"] == 1 and pending["items"] == [before], "pending audit not discoverable after restart"
    assert "qsoSnapshots" not in before and "currentQsoIds" not in before
    audit_path = base + "/audit"
    assert audit_page(audit_path, admin, fixture["eventDate"], fixture["cardId"])["total"] == 0
    repaired = expect(request("POST", item + "/retry-audit", user=admin), [200], "restart audit recovery")
    assert not repaired["auditPending"] and repaired["version"] > before["version"]
    unchanged_except(before, repaired, {"version", "auditPending"})
    saved = audit_page(audit_path, admin, fixture["eventDate"], fixture["cardId"])
    assert saved["total"] == 1 and len(saved["items"]) == 1
    event = saved["items"][0]
    assert event["id"] == fixture["eventId"] and event["action"] == "CREATE"
    assert event["actor"] == fixture["createdBy"] and event["occurredAt"] == fixture["createdAt"], \
        "audit retry replaced original business actor or occurrence time"
    assert expect(request("POST", item + "/retry-audit", user=admin), [200], "repeat recovered audit") == repaired
    assert audit_page(audit_path, admin, fixture["eventDate"], fixture["cardId"]) == saved
    pending = expect(request("GET", base + "/audit-pending", user=admin), [200], "pending audit cleared")
    assert pending["items"] == [] and pending["total"] == 0
    print("PASS: durable pending audit is discoverable after real restart and repaired once with original actor/time")
    return {"callsignId": fixture["callsignId"], "cardId": fixture["cardId"],
            "eventId": fixture["eventId"], "eventDate": fixture["eventDate"],
            "discoveredAfterRestart": True, "originalActorAndTimePreserved": True,
            "eventCountAfterRepeatedRetry": 1, "pendingAfterRetry": 0}


def probe(state):
    for user in (None, state["m0-owner-a"], state["m0-outsider"]):
        expect(request("POST", PROBE + "/verify", {}, user), [401, 403], "audit probe access")
    result = expect(request("POST", PROBE + "/verify", {}, state["admin"]), [200], "real Halo audit probes")
    fixture = next(check["evidence"] for check in result["checks"] if check["name"] == "restart-pending-fixture")
    assert fixture["pendingLeftForActualRestart"]
    state["auditPendingFixture"] = fixture
    save(state)
    evidence("platform", result)
    print(json.dumps(result, ensure_ascii=False, indent=2))


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=["test", "verify-restart", "probe"])
    args = parser.parse_args()
    state = json.loads(STATE.read_text(encoding="utf-8"))
    assert state["base"] == BASE, "Only the independent M0 environment is supported"
    {"test": smoke, "verify-restart": verify_restart, "probe": probe}[args.command](state)


if __name__ == "__main__":
    main()
