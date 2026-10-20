"""M1-03 checks for the existing isolated 127.0.0.1:8091 Halo; never reset its data."""

import argparse
from datetime import datetime, timezone
import json
import sys

from m0_audit_smoke import change_map, unchanged_except
from m0_smoke import API, BASE, ROOT, STATE, STORE, expect, request, session
from m1_01_smoke import QSO_FIELDS, key, object_events, qso_command, today, write_json


FIXTURE = ROOT / ".dev" / "m1-03-fixture.json"
EXISTING = ROOT / ".dev" / "m1-03-before-upgrade.json"
PENDING_FIXTURE = ROOT / ".dev" / "m1-03-pending-production-fixture.json"
PROBE = "/apis/console.api.qslproductionprobe.halo.run/v1alpha1"
PROBES = ("qslprobe", "qslauditprobe", "qslqsoprobe", "qslstockprobe", "qslproductionprobe")


def evidence(name, value):
    write_json(ROOT / (".dev/m1-03-" + name + ".json"), value)


def fields(card):
    assert len(card["qsoSnapshots"]) == 1, "this slice edits one existing QSO snapshot"
    return {name: card["qsoSnapshots"][0][name] for name in QSO_FIELDS}


def edit_command(card, **changes):
    return {"version": card["version"], **fields(card), **changes}


def page(path, user):
    return expect(request("GET", path + "?page=1&size=100", user=user), [200], "Card collection")


def ordinary_package(state):
    for name in PROBES:
        expect(request("GET", "/apis/console.api." + name + ".halo.run/v1alpha1/result",
                       user=state["admin"]), [404], "ordinary package excludes test probes")
    return {name: 404 for name in PROBES}


def smoke(state):
    owner, other, outsider, admin = [state[name] for name in
                                    ("m0-owner-a", "m0-owner-b", "m0-outsider", "admin")]
    for user in (owner, other, outsider, admin):
        session(user)
    checks, dates = [], {today()}

    def check(condition, label):
        assert condition, label
        checks.append(label)
        print("PASS:", label)

    def instance():
        return expect(request("POST", API + "/instances", {
            "requestId": key(), "callsign": "TEST-M103"}, owner), [201], "independent instance")

    current, foreign = instance(), instance()
    iid, base = current["callsignId"], API + "/instances/" + current["callsignId"]
    foreign_base = API + "/instances/" + foreign["callsignId"]

    def events(object_id):
        dates.add(today())
        return object_events(base, owner, dates, object_id)

    design = expect(request("POST", base + "/carddesigns", {
        "requestId": key(), "name": "M1-03 人工制卡卡款"}, owner), [201], "design")
    batch = expect(request("POST", base + "/cardbatches", {"requestId": key(),
        "cardDesignId": design["cardDesignId"], "name": "M1-03 验证批次",
        "totalQuantity": 10, "initialAvailable": 8}, owner), [201], "batch")
    batch_path = base + "/cardbatches/" + batch["batchId"]
    qso_body = {"qsoDate": "2026-10-18", "timeOn": "23:45:56", "stationCallsign": "TEST-M103/P",
                "call": "TEST-DX/P", "mode": "SSB", "band": "20m", "freq": None,
                "myCity": "北京原地点", "myGridsquare": None, "qth": None,
                "address": "上海原邮寄地址\n原楼层", "gridsquare": None}

    def new_card(label):
        qso = expect(request("POST", base + "/qsos", {"requestId": key(), **qso_body,
            "call": label}, owner), [201], "source QSO")
        command = {"requestId": key(), "batchId": batch["batchId"], "qsoIds": [qso["qsoId"]]}
        card = expect(request("POST", base + "/cards", command, owner), [201], "Card")
        assert card["production"] is None and card["stage"] == "CREATION"
        return qso, card, command

    qso, card, creation = new_card("TEST-DX/P")
    qso_path, card_path = base + "/qsos/" + qso["qsoId"], base + "/cards/" + card["cardId"]
    initial_inventory = expect(request("GET", batch_path, user=owner), [200], "stock before editing")
    before_reads = events(card["cardId"])
    for _ in range(2):
        assert expect(request("GET", card_path, user=owner), [200], "same source content API") == card
    added_reads = [row for row in events(card["cardId"]) if row["id"] not in {e["id"] for e in before_reads}]
    assert len(added_reads) == 2 and all(row["action"] == "READ_CONTENT" for row in added_reads)
    check(set(fields(card)) == set(QSO_FIELDS) and fields(card) == {name: qso[name] for name in QSO_FIELDS}
          and expect(request("GET", batch_path, user=owner), [200], "stock after reads") == initial_inventory,
          "full content reads expose the saved supported fields, audit each read and never alter Card facts or stock")

    changed_qso = expect(request("PUT", qso_path, qso_command(qso, mode="CW", qth="QSO更正地点"), owner),
                         [200], "independent source edit")
    assert expect(request("GET", card_path, user=owner), [200], "Card after source edit") == card
    edit_input = edit_command(card, mode="FM", myCity="卡片独立地点", address="卡片独立邮寄地址\n二层")
    edited = expect(request("PUT", card_path, edit_input, owner), [200], "independent Card edit")
    unchanged_except(card, edited, {"version", "qsoSnapshots", "updatedBy", "updatedAt"})
    assert edited["qsoSnapshots"][0]["qsoId"] == qso["qsoId"]
    assert edited["qsoSnapshots"][0]["activityId"] == card["qsoSnapshots"][0]["activityId"]
    assert fields(edited) == {name: edit_input[name] for name in QSO_FIELDS}
    update_events = [row for row in events(card["cardId"]) if row["action"] == "MANUAL_UPDATE"]
    assert len(update_events) == 1 and update_events[0]["id"] == card["cardId"] + ":edit:" + str(card["version"])
    assert update_events[0]["actor"] == owner["name"] and update_events[0]["occurredAt"] == edited["updatedAt"]
    audit_prefix = "qsoSnapshots[" + qso["qsoId"] + "]."
    assert change_map(update_events[0]) == {
        audit_prefix + "mode": ("SSB", "FM"), audit_prefix + "myCity": ("北京原地点", "卡片独立地点"),
        audit_prefix + "address": ("上海原邮寄地址\n原楼层", "卡片独立邮寄地址\n二层")}
    check(expect(request("GET", qso_path, user=owner), [200], "source after Card edit") == changed_qso
          and expect(request("GET", batch_path, user=owner), [200], "stock after edit") == initial_inventory,
          "QSO and Card edits are independent; exact field audit preserves creation, associations, image and inventory")

    expect(request("PUT", card_path, edit_input, owner), [409], "stale edit cannot overwrite")
    expect(request("POST", card_path + "/complete", {"version": card["version"], "method": "HANDWRITTEN"}, owner),
           [409], "stale review cannot confirm changed content")
    invalid_changes = ({"qsoDate": ""}, {"timeOn": "25:00"}, {"stationCallsign": ""}, {"call": ""},
                       {"mode": "INVALID"}, {"band": None, "freq": None}, {"freq": "-1"},
                       {"myCity": None, "myGridsquare": None},
                       {"qth": None, "address": None, "gridsquare": None}, {"gridsquare": "INVALID"})
    for changes in invalid_changes:
        expect(request("PUT", card_path, edit_command(edited, **changes), owner), [400], "invalid Card content")
    for version in (None, -1, 1.5, "1"):
        expect(request("PUT", card_path, edit_command(edited, version=version), owner), [400], "invalid edit version")
        expect(request("POST", card_path + "/complete", {"version": version, "method": "HANDWRITTEN"}, owner),
               [400], "invalid completion version")
    for method in (None, "", "AUTO", "handwritten", 0, 1, 1.0, True):
        expect(request("POST", card_path + "/complete", {"version": edited["version"], "method": method}, owner),
               [400], "invalid production method")
    assert expect(request("PUT", card_path, edit_command(edited), owner), [200], "no change edit") == edited
    assert expect(request("POST", base + "/cards", creation, owner), [201], "original creation after editing") == edited
    check(expect(request("GET", card_path, user=owner), [200], "unchanged after rejected input") == edited
          and len([row for row in events(card["cardId"]) if row["action"] == "MANUAL_UPDATE"]) == 1,
          "minimum completeness and strict versions reject invalid or stale requests; no-op and original create preserve edited content")

    for user in (None, other, outsider):
        expect(request("GET", card_path, user=user), [401, 403], "private Card content")
        expect(request("PUT", card_path, edit_command(edited), user), [401, 403], "private Card edit")
        expect(request("POST", card_path + "/complete", {"version": edited["version"], "method": "HANDWRITTEN"}, user),
               [401, 403], "private completion")
    for method, body, suffix in (("GET", None, ""), ("PUT", edit_command(edited), ""),
                                 ("POST", {"version": edited["version"], "method": "HANDWRITTEN"}, "/complete")):
        expect(request(method, foreign_base + "/cards/" + card["cardId"] + suffix, body, owner),
               [404], "same-name foreign instance cannot target Card")
    for user in (owner, admin):
        for method, body in (("GET", None), ("PUT", {})):
            expect(request(method, STORE + "/cards/" + card["cardId"], body, user), [403], "raw Card bypass")
    check(expect(request("GET", card_path, user=admin), [200], "admin controlled content") == edited,
          "owner/admin controlled access remains scoped; anonymous, other owners and raw Extension bypasses are rejected")

    completion = {"version": edited["version"], "method": "HANDWRITTEN"}
    made = expect(request("POST", card_path + "/complete", completion, owner), [200], "manual completion")
    assert made["stage"] == "MADE" and made["production"] == {
        "method": "HANDWRITTEN", "actor": owner["name"], "at": made["updatedAt"]}
    unchanged_except(edited, made, {"version", "stage", "production", "updatedBy", "updatedAt"})
    complete_events = [row for row in events(card["cardId"]) if row["id"] == card["cardId"] + ":complete:" + str(edited["version"])]
    assert len(complete_events) == 1
    first_complete = complete_events[0]
    assert first_complete["action"] == "COMPLETE" and first_complete["actor"] == owner["name"]
    assert first_complete["occurredAt"] == made["production"]["at"]
    assert change_map(first_complete)["stage"] == ("CREATION", "MADE")
    for user in (owner, admin):
        assert expect(request("POST", card_path + "/complete", completion, user), [200], "same-method completion retry") == made
    expect(request("POST", card_path + "/complete", {"version": made["version"], "method": "EXTERNAL_PRINT"}, owner),
           [409], "different completion method")
    expect(request("PUT", card_path, edit_command(made, mode="CW"), owner), [409], "made content frozen until return")
    expect(request("POST", card_path + "/release", {"version": made["version"]}, owner), [409], "made Card cannot release directly")
    assert expect(request("POST", base + "/cards", creation, owner), [201], "original create after completion") == made
    summary = expect(request("GET", card_path + "/status", user=owner), [200], "production summary")
    assert summary["production"] == made["production"] and summary["stage"] == "MADE" and "qsoSnapshots" not in summary
    assert page(base + "/cards", owner)["items"][0]["production"] == made["production"]
    check(expect(request("GET", batch_path, user=owner), [200], "stock after completion and retries") == initial_inventory
          and [row for row in events(card["cardId"]) if row["action"] == "COMPLETE"] == complete_events,
          "manual completion stores one original fact and audit; repeat, original create and forbidden post-completion actions never consume stock")

    print_qso, print_card, _ = new_card("TEST-PRINT-DX")
    print_path = base + "/cards/" + print_card["cardId"]
    printed = expect(request("POST", print_path + "/complete", {"version": print_card["version"],
        "method": "EXTERNAL_PRINT"}, owner), [200], "external print manual completion")
    assert printed["production"]["method"] == "EXTERNAL_PRINT" and printed["stage"] == "MADE"
    check(expect(request("GET", print_path, user=owner), [200], "printed card read") == printed,
          "external printing also requires an explicit human completion and uses the same saved content API")

    released_qso, release_card, _ = new_card("TEST-RELEASED-DX")
    release_path = base + "/cards/" + release_card["cardId"]
    released = expect(request("POST", release_path + "/release", {"version": release_card["version"]}, owner),
                      [200], "release creation sample")
    deleted_qso, delete_card, _ = new_card("TEST-DELETED-DX")
    delete_path = base + "/cards/" + delete_card["cardId"]
    deleted = expect(request("POST", delete_path + "/soft-delete", {"version": delete_card["version"]}, owner),
                     [200], "soft delete creation sample")
    for path, value in ((release_path, released), (delete_path, deleted)):
        expect(request("PUT", path, edit_command(value, mode="CW"), owner), [409], "inactive Card edit")
        expect(request("POST", path + "/complete", {"version": value["version"], "method": "HANDWRITTEN"}, owner),
               [409], "inactive Card completion")
    inventory = expect(request("GET", batch_path, user=owner), [200], "final stock")
    check((inventory["occupied"], inventory["available"]) == (3, 5)
          and released["production"] is None and deleted["production"] is None,
          "released and deleted Cards cannot be edited or made; only release changes derived stock and no completion is invented")

    cards = [{"path": path, "value": value} for path, value in
             ((card_path, made), (print_path, printed), (release_path, released), (delete_path, deleted))]
    objects = [{"path": qso_path, "value": changed_qso}, {"path": batch_path, "value": inventory}]
    objects.extend({"path": base + "/qsos/" + value["qsoId"], "value": value}
                   for value in (print_qso, released_qso, deleted_qso))
    saved_events = {value["cardId"]: events(value["cardId"]) for value in (made, printed, released, deleted)}
    write_json(FIXTURE, {"base": BASE, "callsignId": iid, "objects": objects, "cards": cards,
                        "dates": sorted(dates), "events": saved_events})
    evidence("http", {"checkedAt": datetime.now(timezone.utc).isoformat(), "base": BASE,
                      "callsignId": iid, "passed": checks, "cardIds": list(saved_events),
                      "completion": made["production"], "inventory": inventory,
                      "eventIds": {oid: [row["id"] for row in rows] for oid, rows in saved_events.items()}})


def verify_restart(state):
    saved = json.loads(FIXTURE.read_text(encoding="utf-8"))
    assert saved["base"] == BASE
    base, owner = API + "/instances/" + saved["callsignId"], state["m0-owner-a"]
    for object_id, rows in saved["events"].items():
        assert object_events(base, owner, saved["dates"], object_id) == rows, "audit changed on restart"
    for item in saved["objects"] + saved["cards"]:
        assert expect(request("GET", item["path"], user=owner), [200], "business after real restart") == item["value"], "business facts/version changed"
    evidence("restart", {"checkedAt": datetime.now(timezone.utc).isoformat(), "base": BASE,
                         "callsignId": saved["callsignId"], "contentProductionVersionsUnchanged": True,
                         "qsoAndStockUnchanged": True, "auditsUnchanged": True,
                         "probeEndpointStatuses": ordinary_package(state)})
    print("PASS: real restart preserves Card content, production facts, versions, stock and audits; test endpoints absent")


def verify_existing_upgrade(state):
    saved = json.loads(EXISTING.read_text(encoding="utf-8"))
    assert saved["base"] == BASE
    for item in saved["objects"]:
        assert expect(request("GET", item["path"], user=state["m0-owner-a"]), [200], "old business sample") == item["value"]
    for item in saved["cards"]:
        actual = expect(request("GET", item["path"], user=state["m0-owner-a"]), [200], "old Card sample")
        expected = {**item["value"], "production": None}
        assert actual == expected and actual["stage"] == "CREATION", "old Card changed or acquired synthetic production"
    evidence("existing-upgrade", {"checkedAt": datetime.now(timezone.utc).isoformat(), "base": BASE,
                                  "baselineCheckedAt": saved["checkedAt"], "callsignId": saved["callsignId"],
                                  "businessOriginalFieldsUnchanged": True, "oldCardsKeepNullProduction": True,
                                  "objectsChecked": len(saved["objects"]), "cardsChecked": len(saved["cards"])})
    print("PASS: old business and Card fields/versions survive upgrade; no historical production is invented")


def probe(state):
    for user in (None, state["m0-owner-a"], state["m0-outsider"]):
        expect(request("POST", PROBE + "/verify", {}, user), [401, 403], "private production probe")
        expect(request("GET", PROBE + "/result", user=user), [401, 403], "private production report")
    response = request("POST", PROBE + "/verify", {}, state["admin"])
    result = expect(response, [200, 500], "real Halo production probe")
    evidence("platform", result)
    assert response[0] == 200 and result["passed"] and result["checks"] and all(row["passed"] for row in result["checks"])
    matches = [row["evidence"] for row in result["checks"] if row["name"] == "restart-pending-production-fixture"]
    assert len(matches) == 1
    fixture = matches[0]
    assert fixture["pendingLeftForActualRestart"] and fixture["ownerUsername"] == "m0-owner-a"
    owner, base = state[fixture["ownerUsername"]], API + "/instances/" + fixture["callsignId"]
    before = {}
    for name in ("edit", "complete"):
        expected = fixture[name]
        value = expect(request("GET", base + "/cards/" + expected["objectId"], user=owner), [200], "durable pending content")
        assert value["auditPending"] and value["updatedBy"] == expected["actor"] and value["updatedAt"] == expected["occurredAt"]
        assert all(row["id"] != expected["eventId"] for row in object_events(base, owner, [expected["eventDate"]], expected["objectId"]))
        before[name] = value
    assert {item["cardId"] for item in page(base + "/audit-pending", owner)["items"]} == {
        fixture["edit"]["objectId"], fixture["complete"]["objectId"]}
    write_json(PENDING_FIXTURE, {"base": BASE, "fixture": fixture, "before": before,
                                "capturedAt": datetime.now(timezone.utc).isoformat()})
    print(f"PASS: {len(result['checks'])} real Halo production probes; edit and completion pending facts kept for actual restart")


def verify_pending_restart(state):
    """Run once after a genuine restart with the ordinary package; consumes the two pending samples."""
    saved = json.loads(PENDING_FIXTURE.read_text(encoding="utf-8"))
    assert saved["base"] == BASE
    fixture = saved["fixture"]
    owner, base = state[fixture["ownerUsername"]], API + "/instances/" + fixture["callsignId"]
    outcomes = {}
    for name in ("edit", "complete"):
        expected = fixture[name]
        path = base + "/cards/" + expected["objectId"]
        before = expect(request("GET", path, user=owner), [200], "pending after actual restart")
        assert before == saved["before"][name] and before["auditPending"], "pending fixture changed or was already consumed"
        assert expected["objectId"] in {row["cardId"] for row in page(base + "/audit-pending", owner)["items"]}
        for user in (None, state["m0-owner-b"], state["m0-outsider"]):
            expect(request("POST", path + "/retry-audit", user=user), [401, 403], "unauthorized production audit repair")
        expect(request("PUT", path, edit_command(before, mode="AM"), owner), [409], "pending cannot be overwritten by edit")
        if name == "edit":
            expect(request("POST", path + "/complete", {"version": before["version"], "method": "HANDWRITTEN"}, owner),
                   [409], "pending edit blocks completion")
        original = lambda: [row for row in object_events(base, owner, [expected["eventDate"]], expected["objectId"])
                            if row["id"] == expected["eventId"]]
        assert original() == [], "pending original event already delivered before recovery"
        summary = expect(request("POST", path + "/retry-audit", user=owner), [200], "repair production audit")
        assert summary["auditPending"] is False and summary["version"] > before["version"]
        after = expect(request("GET", path, user=owner), [200], "recovered full content")
        unchanged_except(before, after, {"version", "auditPending"})
        rows = original()
        assert len(rows) == 1 and rows[0]["actor"] == expected["actor"] and rows[0]["occurredAt"] == expected["occurredAt"]
        for user in (owner, state["admin"]):
            assert expect(request("POST", path + "/retry-audit", user=user), [200], "repeat repaired audit") == summary
        assert original() == rows
        outcomes[name] = {"objectId": expected["objectId"], "eventId": expected["eventId"],
                          "originalActorAndTimePreserved": True, "contentAndProductionUnchanged": True,
                          "eventCountAfterRepeatedRetry": 1, "unauthorizedRecoveryRejected": True}
    assert page(base + "/audit-pending", owner)["items"] == []
    evidence("pending-restart", {"checkedAt": datetime.now(timezone.utc).isoformat(), "base": BASE,
                                 "callsignId": fixture["callsignId"], "objects": outcomes,
                                 "probeEndpointStatuses": ordinary_package(state)})
    print("PASS: actual restart preserves edit/completion pending facts; original events recover exactly once")


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=["test", "probe", "verify-restart", "verify-pending-restart", "verify-existing-upgrade"])
    args = parser.parse_args()
    state = json.loads(STATE.read_text(encoding="utf-8"))
    assert state["base"] == BASE, "only the existing isolated development environment is supported"
    for account in ("m0-owner-a", "m0-owner-b", "m0-outsider", "admin"):
        assert account in state, "reuse provisioned accounts; never initialize or clear the environment"
    {"test": smoke, "probe": probe, "verify-restart": verify_restart,
     "verify-pending-restart": verify_pending_restart, "verify-existing-upgrade": verify_existing_upgrade}[args.command](state)


if __name__ == "__main__":
    main()
