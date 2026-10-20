"""M1-01 HTTP and restart checks for the existing isolated 127.0.0.1:8091 Halo."""

import argparse
from datetime import datetime, timezone
import json
import sys
import uuid

from m0_audit_smoke import audit_page, change_map
from m0_smoke import API, BASE, ROOT, STATE, STORE, expect, request, session


FIXTURE = ROOT / ".dev" / "m1-01-fixture.json"
PENDING_FIXTURE = ROOT / ".dev" / "m1-01-pending-fixture.json"
INCOMPLETE_FIXTURE = ROOT / ".dev" / "m1-01-incomplete-fixture.json"
PROBE = "/apis/console.api.qslqsoprobe.halo.run/v1alpha1"
PROFILE_FIELDS = ("grid", "address", "recipient", "postalCode", "country", "phone", "email")
QSO_FIELDS = ("qsoDate", "timeOn", "stationCallsign", "call", "mode", "band", "freq",
              "myCity", "myGridsquare", "qth", "address", "gridsquare")


def key():
    return str(uuid.uuid4())


def today():
    return datetime.now(timezone.utc).date().isoformat()


def write_json(path, value):
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def evidence(name, value):
    write_json(ROOT / (".dev/m1-01-" + name + ".json"), value)


def profile_values(instance):
    profile = instance["profile"]
    if profile is None:
        return {field: None for field in PROFILE_FIELDS}
    assert set(profile) == set(PROFILE_FIELDS), "profile response omits or invents supported fields"
    return profile


def profile_command(instance, **changes):
    return {"version": instance["version"], "callsign": instance["callsign"],
            **profile_values(instance), **changes}


def qso_command(qso, **changes):
    return {"version": qso["version"], **{field: qso[field] for field in QSO_FIELDS}, **changes}


def object_events(base, user, dates, object_id):
    events = []
    for date in sorted(dates):
        page = audit_page(base + "/audit", user, date, object_id)
        assert page["total"] == len(page["items"]), "fixture unexpectedly needs more audit pages"
        events.extend(page["items"])
    assert len({event["id"] for event in events}) == len(events), "duplicate audit event identity"
    return sorted(events, key=lambda event: (event["occurredAt"], event["id"]))


def one_update(before, after, resource, object_id, actor, occurred_at, changes):
    prior = {event["id"]: event for event in before}
    current = {event["id"]: event for event in after}
    assert all(current.get(event_id) == event for event_id, event in prior.items()), "old audit changed"
    added = [event for event in after if event["id"] not in prior]
    assert len(added) == 1, "a manual edit must create one business event"
    event = added[0]
    assert event["resource"] == resource and event["objectId"] == object_id
    assert event["action"] == "MANUAL_UPDATE" and event["actor"] == actor
    assert event["occurredAt"] == occurred_at, "edit audit does not use business occurrence time"
    assert change_map(event) == changes, "audit does not contain exactly the changed fields"


def smoke(state):
    owner, other, outsider, admin = [state[name] for name in
                                    ("m0-owner-a", "m0-owner-b", "m0-outsider", "admin")]
    for user in (owner, other, outsider, admin):
        session(user)
    checks = []
    dates = {today()}

    def check(condition, label):
        assert condition, label
        checks.append(label)
        print("PASS:", label)

    def events(object_id):
        dates.add(today())
        return object_events(base, owner, dates, object_id)

    body = {"requestId": key(), "callsign": "TEST-M101"}
    for callsign in ("", "TEST-M101/P"):
        expect(request("POST", API + "/instances", {"requestId": key(), "callsign": callsign}, owner),
               [400], "invalid main callsign creation")
    instance = expect(request("POST", API + "/instances", body, owner), [201], "create instance")
    iid = instance["callsignId"]
    base = API + "/instances/" + iid
    profile_path = base + "/profile"
    activity_id = instance["defaultActivity"]["activityId"]
    initial_events = events(iid)
    activity_events = events(activity_id)
    assert len(initial_events) == len(activity_events) == 1
    for event, resource, object_id in ((initial_events[0], "CallsignInstance", iid),
                                      (activity_events[0], "Activity", activity_id)):
        assert event["resource"] == resource and event["objectId"] == object_id
        assert event["action"] == "CREATE" and event["actor"] == owner["name"]
        assert event["callsignId"] == iid
    assert change_map(initial_events[0]) == {
        "callsign": (None, body["callsign"]), "ownerUsername": (None, owner["name"]),
        "defaultActivityId": (None, activity_id),
    }
    assert change_map(activity_events[0]) == {
        "name": (None, "默认活动"), "callsignId": (None, iid), "defaultActivity": (None, "true"),
    }
    retried = expect(request("POST", API + "/instances", body, owner), [201], "retry instance")
    check(retried == instance and events(iid) == initial_events and events(activity_id) == activity_events
          and all(value is None for value in profile_values(instance).values())
          and not instance["auditPending"],
          "main callsign validation, unique default activity, unknown profile and one creation audit per object")

    foreign = expect(request("POST", API + "/instances", {"requestId": key(), "callsign": body["callsign"]},
                             owner), [201], "same-name independent instance")
    foreign_base = API + "/instances/" + foreign["callsignId"]
    assert foreign["callsignId"] != iid and foreign["defaultActivity"]["activityId"] != activity_id
    contact = {"grid": "OM89EX", "address": "北京市测试路18号（通信地址）", "recipient": "测试收件人",
               "postalCode": "100000", "country": "中国 / 测试地区", "phone": "分机 010-1234 #8",
               "email": "m101@example.invalid"}
    before_profile = instance
    instance = expect(request("PUT", profile_path, profile_command(instance, **contact), owner),
                      [200], "save profile")
    assert profile_values(instance) == contact
    one_update(initial_events, events(iid), "CallsignInstance", iid, owner["name"],
               instance["updatedAt"], {field: (None, value) for field, value in contact.items()})
    profile_events = events(iid)
    unchanged = expect(request("PUT", profile_path, profile_command(instance), owner), [200], "same profile")
    assert unchanged == instance and events(iid) == profile_events
    expect(request("PUT", profile_path, profile_command(before_profile, recipient="过期写入"), owner),
           [409], "profile version conflict")
    for changes in ({"callsign": ""}, {"callsign": "TEST-M101/P"}, {"grid": "invalid"},
                    {"version": None}, {"version": 1.5}, {"version": "1"}):
        expect(request("PUT", profile_path, profile_command(instance, **changes), owner),
               [400], "invalid profile input")
    assert expect(request("GET", base, user=owner), [200], "profile after rejected edits") == instance
    untouched = expect(request("GET", foreign_base, user=owner), [200], "independent profile")
    assert untouched == foreign, "same-name instance was changed by another instance profile update"
    check(events(iid) == profile_events and instance["createdAt"] == before_profile["createdAt"]
          and instance["ownerUsername"] == owner["name"],
          "one current contact set preserves UTF-8 and free text; no-op, invalid input and stale version have no effects")

    qso_body = {"requestId": key(), "stationCallsign": "TEST-M101/P", "call": "TEST-DX/MM",
                "qsoDate": "2026-10-18", "timeOn": "23:34", "mode": "SSB", "band": "20m",
                "freq": "14.250000000000000001", "myCity": "北京·实际架台地点", "myGridsquare": None,
                "qth": None, "address": "对方邮寄地址（不是架台地点）", "gridsquare": None}
    qso = expect(request("POST", base + "/qsos", qso_body, owner), [201], "create QSO")
    original_qso = qso
    qid = qso["qsoId"]
    qso_path = base + "/qsos/" + qid
    qso_events = events(qid)
    assert len(qso_events) == 1 and qso_events[0]["resource"] == "Qso"
    assert qso_events[0]["action"] == "CREATE" and qso_events[0]["actor"] == owner["name"]
    assert qso_events[0]["occurredAt"] == qso["createdAt"] and not qso["auditPending"]
    check(all(qso[field] == qso_body[field] for field in QSO_FIELDS)
          and expect(request("GET", qso_path, user=owner), [200], "QSO detail") == qso
          and events(qid) == qso_events,
          "QSO detail preserves UTC minute precision, complete callsigns, exact frequency and nullable independent locations")

    design = expect(request("POST", base + "/carddesigns", {
        "requestId": key(), "name": "M1-01 快照测试卡款"}, owner), [201], "design")
    batch = expect(request("POST", base + "/cardbatches", {
        "requestId": key(), "cardDesignId": design["cardDesignId"], "name": "M1-01 快照测试批次",
        "totalQuantity": 2, "initialAvailable": 2}, owner), [201], "batch")
    card = expect(request("POST", base + "/cards", {
        "requestId": key(), "batchId": batch["batchId"], "qsoIds": [qid]}, owner), [201], "card before QSO edit")
    card_path = base + "/cards/" + card["cardId"]
    batch_path = base + "/cardbatches/" + batch["batchId"]
    inventory = expect(request("GET", batch_path, user=owner), [200], "stock after card")

    profile_events = events(iid)
    instance = expect(request("PUT", profile_path,
                              profile_command(instance, callsign="TEST-M101-EDIT", phone=None), admin),
                      [200], "superadmin profile correction")
    one_update(profile_events, events(iid), "CallsignInstance", iid, admin["name"], instance["updatedAt"], {
        "callsign": (body["callsign"], "TEST-M101-EDIT"), "phone": (contact["phone"], None),
    })
    check(instance["callsignId"] == iid and instance["ownerUsername"] == owner["name"]
          and instance["createdAt"] == before_profile["createdAt"]
          and instance["defaultActivity"] == before_profile["defaultActivity"]
          and expect(request("GET", qso_path, user=owner), [200], "QSO after profile correction") == qso,
          "main callsign correction and optional clearing retain identity, original ownership, default activity and historical QSO")

    changed_qth = "更正后的实际通联地点"
    qso = expect(request("PUT", qso_path, qso_command(qso, qth=changed_qth), admin), [200], "edit QSO as admin")
    one_update(qso_events, events(qid), "Qso", qid, admin["name"], qso["updatedAt"],
               {"qth": (None, changed_qth)})
    assert qso["createdBy"] == owner["name"] and qso["createdAt"] == original_qso["createdAt"]
    assert qso["updatedBy"] == admin["name"] and qso["callsignId"] == iid
    qso_events = events(qid)
    unchanged = expect(request("PUT", qso_path, qso_command(qso), owner), [200], "same QSO")
    assert unchanged == qso and events(qid) == qso_events
    expect(request("PUT", qso_path, qso_command(original_qso, call="STALE"), owner), [409], "QSO stale version")
    for changes in ({"call": None}, {"stationCallsign": None}, {"qsoDate": None}, {"timeOn": None},
                    {"mode": None}, {"band": None, "freq": None}, {"myCity": None, "myGridsquare": None},
                    {"qth": None, "address": None, "gridsquare": None}, {"qsoDate": "2026-02-30"},
                    {"timeOn": "24:01"}, {"freq": "0"}, {"version": None},
                    {"version": 1.5}, {"version": "1"}):
        expect(request("PUT", qso_path, qso_command(qso, **changes), owner), [400], "invalid QSO edit")
    assert expect(request("GET", qso_path, user=owner), [200], "QSO after rejected edits") == qso
    check(events(qid) == qso_events,
          "QSO editing enforces new-entry completeness and versions; no-op and rejected edits preserve data and audit")

    changes = {"timeOn": "23:34:56", "freq": None, "myCity": None, "myGridsquare": "OM89EX", "address": None}
    before_edit = qso
    qso = expect(request("PUT", qso_path, qso_command(qso, **changes), owner), [200], "edit nullable QSO fields")
    one_update(qso_events, events(qid), "Qso", qid, owner["name"], qso["updatedAt"],
               {field: (before_edit[field], value) for field, value in changes.items()})
    assert qso["qsoDate"] == "2026-10-18" and qso["timeOn"] == "23:34:56"
    assert all(qso[field] == value for field, value in changes.items())
    qso_events = events(qid)
    current = expect(request("POST", base + "/qsos", qso_body, owner), [201], "original creation after edit")
    expect(request("POST", base + "/qsos", {**qso_body, "call": "DIFFERENT"}, owner),
           [409], "creation request reused with different payload")
    check(current == qso and events(qid) == qso_events and qso["createdBy"] == original_qso["createdBy"]
          and qso["createdAt"] == original_qso["createdAt"] and qso["activityId"] == activity_id,
          "actual changed fields alone are audited; nullable edits preserve valid groups; original create retry returns current QSO")

    current_card = expect(request("GET", card_path, user=owner), [200], "original card after corrections")
    check(current_card == card and current_card["currentQsoIds"] == [qid]
          and all(current_card["qsoSnapshots"][0][field] == original_qso[field] for field in QSO_FIELDS)
          and expect(request("GET", batch_path, user=owner), [200], "inventory after corrections") == inventory,
          "profile and QSO corrections leave original Card snapshot, association, state, version and stock unchanged")

    # A later-created but chronologically older QSO must not silently change the established list ordering.
    second = expect(request("POST", base + "/qsos", {
        **qso_body, "requestId": key(), "qsoDate": "2020-01-02", "timeOn": "01:02",
    }, owner), [201], "second QSO for original pagination")
    page1 = expect(request("GET", base + "/qsos?page=1&size=1", user=owner), [200], "first page")
    page2 = expect(request("GET", base + "/qsos?page=2&size=1", user=owner), [200], "second page")
    check(page1["items"] == [second] and page2["items"] == [qso]
          and page1["total"] == page2["total"] == 2 and events(qid) == qso_events,
          "existing creation order and pagination remain unchanged, independent of edited or historical QSO time")

    baseline_profile_events = events(iid)
    assert expect(request("POST", base + "/complete", user=owner), [200], "complete ready instance") == instance
    assert expect(request("POST", base + "/complete", user=admin), [200], "repeat complete as admin") == instance
    visible = expect(request("GET", API + "/instances", user=owner), [200], "instance completion listing")
    assert any(item["callsignId"] == iid for item in visible["items"])
    assert all(item["callsignId"] != iid for item in visible["incompleteItems"])
    for user in (None, outsider, other):
        for path in (base, qso_path, base + "/qsos/audit-pending"):
            expect(request("GET", path, user=user), [401, 403], "unauthorized scoped read")
        for path, command in ((profile_path, profile_command(instance)), (qso_path, qso_command(qso))):
            expect(request("PUT", path, command, user), [401, 403], "unauthorized scoped update")
        for path in (base + "/retry-audit", base + "/complete", qso_path + "/retry-audit"):
            expect(request("POST", path, user=user), [401, 403], "unauthorized audit retry")
    for method, command in (("GET", None), ("PUT", qso_command(qso))):
        expect(request(method, foreign_base + "/qsos/" + qid, command, owner), [404], "foreign QSO identity")
    for resource, object_id in (("callsigninstances", iid), ("activities", activity_id), ("qsos", qid)):
        path = STORE + "/" + resource
        expect(request("POST", path, {}, admin), [403], "superadmin generic creation")
        expect(request("PUT", path + "/" + object_id, {}, admin), [403], "superadmin generic update")
        expect(request("PATCH", path + "/" + object_id, "[]", admin, "application/json-patch+json"),
               [403], "superadmin generic patch")
        expect(request("DELETE", path + "/" + object_id, user=admin), [403], "superadmin generic delete")
        expect(request("GET", path + "/" + object_id, user=owner), [403], "owner generic read")
    assert expect(request("POST", base + "/retry-audit", user=owner), [200], "completed profile audit retry") == instance
    assert expect(request("POST", qso_path + "/retry-audit", user=owner), [200], "completed QSO audit retry") == qso
    pending = expect(request("GET", base + "/qsos/audit-pending", user=owner), [200], "QSO pending page")
    check(pending["items"] == [] and pending["total"] == 0 and events(qid) == qso_events
          and events(iid) == baseline_profile_events,
          "scope, role and raw Extension protections cover new APIs; completed audit retries have no effects")

    objects = [iid, activity_id, qid, second["qsoId"]]
    saved = {"base": BASE, "callsignId": iid, "instance": instance, "qso": qso, "secondQso": second,
             "card": card, "inventory": inventory, "dates": sorted(dates),
             "events": {object_id: events(object_id) for object_id in objects}}
    saved["dates"] = sorted(dates)
    write_json(FIXTURE, saved)
    evidence("http", {"checkedAt": datetime.now(timezone.utc).isoformat(), "base": BASE,
                       "passed": checks, "callsignId": iid, "qsoId": qid, "cardId": card["cardId"],
                       "eventIds": {object_id: [event["id"] for event in rows]
                                    for object_id, rows in saved["events"].items()}})


def verify_restart(state):
    saved = json.loads(FIXTURE.read_text(encoding="utf-8"))
    assert saved["base"] == BASE, "fixture does not belong to isolated Halo"
    owner, admin = state["m0-owner-a"], state["admin"]
    base = API + "/instances/" + saved["callsignId"]
    actual = expect(request("GET", base, user=owner), [200], "instance after restart")
    assert actual == saved["instance"], "profile or default activity changed after restart"
    for expected in (saved["qso"], saved["secondQso"]):
        actual = expect(request("GET", base + "/qsos/" + expected["qsoId"], user=owner), [200], "QSO after restart")
        assert actual == expected, "QSO fields, versions or business actor/time changed after restart"
    for object_id, expected in saved["events"].items():
        assert object_events(base, owner, saved["dates"], object_id) == expected, "audit changed after restart"
    actual_card = expect(request("GET", base + "/cards/" + saved["card"]["cardId"], user=owner),
                         [200], "Card snapshot after restart")
    assert actual_card == saved["card"], "Card snapshot or business state changed after restart"
    inventory = expect(request("GET", base + "/cardbatches/" + saved["inventory"]["batchId"], user=owner),
                       [200], "stock after restart")
    assert inventory == saved["inventory"], "stock or batch changed after restart"
    for probe in ("qslauditprobe", "qslprobe", "qslqsoprobe"):
        expect(request("GET", "/apis/console.api." + probe + ".halo.run/v1alpha1/result", user=admin),
               [404], "ordinary JAR excludes testing endpoint")
    evidence("restart", {"checkedAt": datetime.now(timezone.utc).isoformat(), "base": BASE,
                          "callsignId": saved["callsignId"], "qsoId": saved["qso"]["qsoId"],
                          "profileAndDefaultActivityUnchanged": True, "qsoFieldsAndVersionsUnchanged": True,
                          "auditEventsUnchanged": True, "cardSnapshotAndStockUnchanged": True,
                          "probeEndpointStatus": 404})
    print("PASS: real restart preserves profile, default activity, QSO fields/versions/audits and independent Card/stock")


def probe(state):
    for user in (None, state["m0-owner-a"], state["m0-outsider"]):
        expect(request("POST", PROBE + "/verify", {}, user), [401, 403], "M1 probe access")
    result = expect(request("POST", PROBE + "/verify", {}, state["admin"]), [200], "real Halo M1 probes")
    assert result["passed"] and all(check["passed"] for check in result["checks"])
    fixture = next(check["evidence"] for check in result["checks"]
                   if check["name"] == "restart-pending-qso-fixture")
    assert fixture["pendingLeftForActualRestart"]
    write_json(PENDING_FIXTURE, fixture)
    incomplete = next(check["evidence"] for check in result["checks"]
                      if check["name"] == "restart-incomplete-instance-fixture")
    assert incomplete["pendingLeftForActualRestart"]
    write_json(INCOMPLETE_FIXTURE, incomplete)
    evidence("platform", result)
    print(json.dumps(result, ensure_ascii=False, indent=2))


def verify_pending_restart(state):
    fixture = json.loads(PENDING_FIXTURE.read_text(encoding="utf-8"))
    admin = state["admin"]
    base = API + "/instances/" + fixture["callsignId"]
    item = base + "/qsos/" + fixture["qsoId"]
    before = expect(request("GET", item, user=admin), [200], "durable pending QSO")
    assert before["auditPending"] and before["version"] == fixture["version"]
    for field in ("createdBy", "createdAt", "updatedBy", "updatedAt"):
        assert before[field] == fixture[field]
    pending = expect(request("GET", base + "/qsos/audit-pending", user=admin), [200], "discover pending QSO")
    assert pending["total"] == 1 and pending["items"] == [before]
    audit = lambda: audit_page(base + "/audit", admin, fixture["eventDate"], fixture["qsoId"])
    assert audit()["total"] == 0
    after = expect(request("POST", item + "/retry-audit", user=admin), [200], "repair QSO audit")
    assert not after["auditPending"] and after["version"] > before["version"]
    assert {k: v for k, v in after.items() if k not in ("version", "auditPending")} == {
        k: v for k, v in before.items() if k not in ("version", "auditPending")}
    saved = audit()
    assert saved["total"] == 1 and len(saved["items"]) == 1
    event = saved["items"][0]
    assert event["id"] == fixture["eventId"] and event["action"] == "CREATE"
    assert event["actor"] == fixture["createdBy"] and event["occurredAt"] == fixture["createdAt"]
    assert expect(request("POST", item + "/retry-audit", user=admin), [200], "repeat QSO audit repair") == after
    assert audit() == saved
    assert expect(request("GET", base + "/qsos/audit-pending", user=admin), [200], "cleared QSO pending")["total"] == 0
    evidence("pending-restart", {"checkedAt": datetime.now(timezone.utc).isoformat(), **fixture,
                                "discoveredAfterRestart": True, "originalActorAndTimePreserved": True,
                                "eventCountAfterRepeatedRetry": 1, "pendingAfterRetry": 0})
    print("PASS: QSO pending audit survives real restart and is repaired once with original actor/time")


def verify_incomplete_restart(state):
    # The real browser must first discover and complete this fixture after Halo restarts.
    fixture = json.loads(INCOMPLETE_FIXTURE.read_text(encoding="utf-8"))
    owner, other, outsider, admin = [state[name] for name in
                                    (fixture["ownerUsername"], "m0-owner-b", "m0-outsider", "admin")]
    iid, activity_id = fixture["callsignId"], fixture["defaultActivityId"]
    base = API + "/instances/" + iid
    current = expect(request("GET", base, user=owner), [200], "instance completed by real browser")
    assert current["callsignId"] == iid and current["ownerUsername"] == fixture["ownerUsername"]
    assert current["createdAt"] == current["updatedAt"] == fixture["createdAt"]
    assert current["updatedBy"] == fixture["createdBy"] and not current["auditPending"]
    assert current["defaultActivity"] == {"activityId": activity_id, "name": "默认活动"}
    for user in (owner, admin):
        listed = expect(request("GET", API + "/instances", user=user), [200], "completed instance listing")
        assert [item for item in listed["items"] if item["callsignId"] == iid] == [current]
        assert all(item["callsignId"] != iid for item in listed["incompleteItems"])
    other_list = expect(request("GET", API + "/instances", user=other), [200], "other owner listing")
    assert all(item["callsignId"] != iid for item in other_list["items"] + other_list["incompleteItems"])
    for user in (None, other, outsider):
        expect(request("GET", base, user=user), [401, 403], "completed instance access")
        expect(request("POST", base + "/complete", user=user), [401, 403], "completed instance authorization")

    raw_path = STORE + "/callsigninstances/" + iid
    raw = expect(request("GET", raw_path, user=admin), [200], "completed raw instance")
    assert raw["spec"]["ready"] and raw.get("pendingAudit") is None
    for field in ("createdBy", "updatedBy"):
        assert raw["spec"][field] == fixture["createdBy"]
    for field in ("createdAt", "updatedAt"):
        assert raw["spec"][field] == fixture["createdAt"]
    activities, page = [], 1
    while True:
        rows = expect(request("GET", STORE + f"/activities?page={page}&size=100", user=admin),
                      [200], "default activity uniqueness")
        activities.extend(rows["items"])
        if not rows["hasNext"]:
            break
        page += 1
    matches = [item for item in activities if item["spec"]["callsignId"] == iid]
    assert len(matches) == 1, "continued creation produced more than one activity"
    activity = matches[0]
    assert activity["metadata"]["name"] == activity_id and activity["spec"]["defaultActivity"]
    assert activity.get("pendingAudit") is None
    for field in ("createdBy", "updatedBy"):
        assert activity["spec"][field] == fixture["createdBy"]
    for field in ("createdAt", "updatedAt"):
        assert activity["spec"][field] == fixture["createdAt"]

    saved_events = {}
    for object_id, event_id, resource in ((iid, fixture["instanceCreateEventId"], "CallsignInstance"),
                                         (activity_id, fixture["eventId"], "Activity")):
        rows = object_events(base, owner, [fixture["eventDate"]], object_id)
        assert len(rows) == 1, "continued creation must retain exactly one original event per object"
        event = rows[0]
        assert event["id"] == event_id and event["resource"] == resource and event["action"] == "CREATE"
        assert event["actor"] == fixture["createdBy"] and event["occurredAt"] == fixture["createdAt"]
        saved_events[object_id] = rows
    for user in (owner, admin):
        assert expect(request("POST", base + "/complete", user=user), [200], "repeat completed creation") == current
    assert expect(request("GET", raw_path, user=admin), [200], "instance after repeated completion") == raw
    assert expect(request("GET", STORE + "/activities/" + activity_id, user=admin),
                  [200], "activity after repeated completion") == activity
    for object_id, expected in saved_events.items():
        assert object_events(base, owner, [fixture["eventDate"]], object_id) == expected
    evidence("incomplete-restart", {"checkedAt": datetime.now(timezone.utc).isoformat(), **fixture,
                                   "readyAfterBrowserCompletion": True, "incompleteListingCleared": True,
                                   "singleOriginalDefaultActivity": True, "originalActorAndTimePreserved": True,
                                   "eventCountPerObject": 1, "repeatedCompleteUnchanged": True,
                                   "unauthorizedAccessRejected": True})
    print("PASS: browser-completed instance retains one original default activity/audit and repeated completion is inert")


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=["test", "verify-restart", "probe", "verify-pending-restart",
                                            "verify-incomplete-restart"])
    args = parser.parse_args()
    state = json.loads(STATE.read_text(encoding="utf-8"))
    assert state["base"] == BASE, "only the existing isolated M0 development environment is supported"
    for account in ("m0-owner-a", "m0-owner-b", "m0-outsider", "admin"):
        assert account in state, "reuse provisioned M0 accounts; do not initialize or clear the environment"
    {"test": smoke, "verify-restart": verify_restart, "probe": probe,
     "verify-pending-restart": verify_pending_restart,
     "verify-incomplete-restart": verify_incomplete_restart}[args.command](state)


if __name__ == "__main__":
    main()
