"""M1-05 HTTP and actual-restart checks for the existing isolated Halo on 127.0.0.1:8091.

The script reuses only the provisioned M0 accounts and environment. It never initializes,
clears, installs, or restarts Halo. Private response data (including receipt tokens) is kept
only in ignored .dev fixtures and is never printed.
"""

import argparse
from datetime import datetime, timezone
import json
import sys
import uuid

from m0_smoke import API, BASE, ROOT, STATE, request, session
from m1_01_smoke import object_events, today, write_json


FIXTURE = ROOT / ".dev" / "m1-05-fixture.json"
EXISTING_BASELINE = ROOT / ".dev" / "m1-05-existing-before.json"
EXISTING_FIXTURE = ROOT / ".dev" / "m1-04-fixture.json"
QSO_FIELDS = ("qsoDate", "timeOn", "stationCallsign", "call", "mode", "band", "freq",
              "myCity", "myGridsquare", "qth", "address", "gridsquare")


def key():
    return str(uuid.uuid4())


def evidence(name, value):
    write_json(ROOT / (".dev/m1-05-" + name + ".json"), value)


def call(method, path, body=None, user=None, statuses=(200,), label="HTTP request"):
    status, payload = request(method, path, body, user)
    if status not in statuses:
        # Never include response bodies: private API errors can contain contact or token data.
        raise AssertionError(f"{label}: expected HTTP {statuses}, got {status}")
    return payload


def expect_status(method, path, body, user, statuses, label):
    status, _ = request(method, path, body, user)
    assert status in statuses, f"{label}: expected HTTP {statuses}, got {status}"
    return status


def audit_rows(base, owner, dates, object_id):
    # Complete-content reads deliberately add events during verification.
    return [event for event in object_events(base, owner, dates, object_id)
            if not event["action"].startswith("READ_")]


def qso_command(qso):
    return {field: qso[field] for field in QSO_FIELDS}


def make_stock(base, user, suffix):
    design = call("POST", base + "/carddesigns", {
        "requestId": key(), "name": "M1-05 " + suffix + " 卡款"}, user, (201,), "create design")
    batch = call("POST", base + "/cardbatches", {
        "requestId": key(), "cardDesignId": design["cardDesignId"],
        "name": "M1-05 " + suffix + " 批次", "totalQuantity": 30, "initialAvailable": 30},
        user, (201,), "create batch")
    return design, batch


def make_card(base, batch_id, user, suffix):
    qso = call("POST", base + "/qsos", {
        "requestId": key(), "qsoDate": "2026-10-20", "timeOn": "12:34:56",
        "stationCallsign": "TEST-M105/P", "call": "TEST-" + suffix,
        "mode": "SSB", "band": "20m", "freq": None, "myCity": "北京",
        "myGridsquare": None, "qth": "原始通联地点", "address": "卡片快照原始地址",
        "gridsquare": None}, user, (201,), "create QSO")
    command = {"requestId": key(), "batchId": batch_id, "qsoIds": [qso["qsoId"]]}
    card = call("POST", base + "/cards", command, user, (201,), "create Card")
    return qso, card


def actions(base, card, user):
    result = call("GET", base + "/cards/" + card["cardId"] + "/actions", user=user,
                  label="Card actions")
    assert set(result) == {"cardId", "version", "allowed", "blocking", "parcelId", "returnPending"}
    assert result["cardId"] == card["cardId"] and result["version"] == card["version"]
    return result


def create_parcel(base, card, user, recipient_suffix):
    return call("POST", base + "/parcels", {
        "requestId": key(), "cardId": card["cardId"], "cardVersion": card["version"],
        "recipientCallsign": "TEST-DX", "recipient": "M1-05 收件人" + recipient_suffix,
        "address": "M1-05 测试收件地址", "postalCode": "100000", "country": "中国",
        "phone": None, "email": None}, user, (201,), "create parcel")


def smoke(state):
    owner, other, outsider, admin = [state[name] for name in
                                    ("m0-owner-a", "m0-owner-b", "m0-outsider", "admin")]
    for user in (owner, other, outsider, admin):
        session(user)

    def check(condition, label):
        assert condition, label
        checks.append(label)

    checks = []
    dates = {today()}
    instance = call("POST", API + "/instances", {
        "requestId": key(), "callsign": "TEST-M105"}, owner, (201,), "create isolated instance")
    same_name = call("POST", API + "/instances", {
        "requestId": key(), "callsign": "TEST-M105"}, owner, (201,), "create same-name instance")
    iid, other_iid = instance["callsignId"], same_name["callsignId"]
    base, other_base = API + "/instances/" + iid, API + "/instances/" + other_iid
    check(iid != other_iid and instance["callsign"] == same_name["callsign"] == "TEST-M105",
          "same-name instances receive independent callsignId scopes")
    design, batch = make_stock(base, owner, "主实例")
    batch_path = base + "/cardbatches/" + batch["batchId"]
    stock_before = call("GET", batch_path, user=owner, label="initial inventory")

    # A newly created card cannot enter a parcel before manual production confirmation.
    _, unmade = make_card(base, batch["batchId"], owner, "UNMADE")
    check("COMPLETE" in actions(base, unmade, owner)["allowed"], "creation card exposes completion action")
    expect_status("POST", base + "/parcels", {
        "requestId": key(), "cardId": unmade["cardId"], "cardVersion": unmade["version"],
        "recipientCallsign": "TEST-DX", "recipient": "收件人", "address": "地址",
        "postalCode": None, "country": "中国", "phone": None, "email": None}, owner, [409],
        "unmade card cannot be packed")

    # No-parcel path: MADE -> REWORK -> CREATION -> release -> same-QSO recreation.
    q_linear, linear = make_card(base, batch["batchId"], owner, "LINEAR")
    made = call("POST", base + "/cards/" + linear["cardId"] + "/complete",
                {"version": linear["version"], "method": "HANDWRITTEN"}, owner, label="complete card")
    check(made["stage"] == "MADE", "manual completion produces MADE")
    a = actions(base, made, owner)
    check("RETURN_TO_PRODUCTION" in a["allowed"] and "RELEASE" not in a["allowed"],
          "unpacked MADE card can return to production but cannot release")
    expect_status("POST", base + "/cards/" + linear["cardId"] + "/release",
                  {"version": made["version"]}, owner, [409], "MADE card cannot be released")
    old_return_request = key()
    before_return_stock = call("GET", batch_path, user=owner, label="stock before return")
    rework = call("POST", base + "/cards/" + linear["cardId"] + "/return-to-production",
                  {"requestId": old_return_request, "version": made["version"]}, owner,
                  label="return to production")
    check(rework["stage"] == "REWORK", "return to production enters REWORK")
    to_creation_id = key()
    creation = call("POST", base + "/cards/" + linear["cardId"] + "/return-to-creation",
                    {"requestId": to_creation_id, "version": rework["version"]}, owner,
                    label="return to creation")
    check(creation["stage"] == "CREATION", "reworked Card can return to CREATION")
    check(call("GET", batch_path, user=owner, label="stock after two returns") == before_return_stock,
          "both return stages retain inventory occupancy")
    expect_status("POST", base + "/cards", {
        "requestId": key(), "batchId": batch["batchId"], "qsoIds": [q_linear["qsoId"]]},
        owner, [409], "returned Card still occupies the QSO")
    expect_status("POST", base + "/cards/" + linear["cardId"] + "/return-to-production",
                  {"requestId": key(), "version": creation["version"] - 1}, owner, [409],
                  "stale Card version rejected")
    for invalid in (None, -1, 1.5, "1", True):
        expect_status("POST", base + "/cards/" + linear["cardId"] + "/return-to-production",
                      {"requestId": key(), "version": invalid}, owner, [400], "invalid Card version")
    before_release_stock = call("GET", batch_path, user=owner, label="inventory before release")
    released = call("POST", base + "/cards/" + linear["cardId"] + "/release",
                    {"version": creation["version"]}, owner, label="release card")
    check(released["released"] and released["currentQsoIds"] == [], "release exits current QSO association")
    after_release_stock = call("GET", batch_path, user=owner, label="inventory after release")
    check(after_release_stock["available"] == before_release_stock["available"] + 1
          and after_release_stock["occupied"] == before_release_stock["occupied"] - 1,
          "one release changes derived inventory occupancy exactly once")
    re_created = call("POST", base + "/cards", {
        "requestId": key(), "batchId": batch["batchId"], "qsoIds": [q_linear["qsoId"]]},
        owner, (201,), "recreate card for released QSO")
    check(re_created["currentQsoIds"] == [q_linear["qsoId"]], "released QSO can receive a new Card")
    before_repeat_stock = call("GET", batch_path, user=owner, label="inventory after recreation")
    repeated_release = call("POST", base + "/cards/" + linear["cardId"] + "/release",
                            {"version": released["version"]}, owner, label="repeat release")
    check(repeated_release == released, "repeated release preserves the original release result")
    check(call("GET", batch_path, user=owner, label="inventory after repeated release") == before_repeat_stock,
          "repeated release does not change inventory again")

    # Soft deletion hides a card without releasing its QSO or inventory allocation.
    q_deleted, deleted_creation = make_card(base, batch["batchId"], owner, "DELETED")
    before_delete_stock = call("GET", batch_path, user=owner, label="inventory before soft delete")
    deleted = call("POST", base + "/cards/" + deleted_creation["cardId"] + "/soft-delete",
                   {"version": deleted_creation["version"]}, owner, label="soft delete Card")
    check(deleted["deleted"] and deleted["currentQsoIds"] == [q_deleted["qsoId"]],
          "soft deletion retains QSO association")
    check(call("GET", batch_path, user=owner, label="inventory after soft delete") == before_delete_stock,
          "soft deletion retains inventory occupancy")
    normal_cards = call("GET", base + "/cards?page=1&size=100", user=owner, label="normal Card list")
    deleted_cards = call("GET", base + "/cards/deleted?page=1&size=100", user=owner,
                         label="deleted Card list")
    check(all(item["cardId"] != deleted["cardId"] for item in normal_cards["items"])
          and any(item["cardId"] == deleted["cardId"] for item in deleted_cards["items"]),
          "soft-deleted Card is hidden from normal list and visible in controlled list")
    expect_status("POST", base + "/cards/" + deleted["cardId"] + "/release",
                  {"version": deleted["version"] - 1}, owner, [409], "soft deletion does not free QSO")
    expect_status("POST", base + "/cards", {
        "requestId": key(), "batchId": batch["batchId"], "qsoIds": [q_deleted["qsoId"]]}, owner,
        [409], "soft-deleted Card still occupies its QSO")

    # A soft-deleted MADE Card may leave its undelivered parcel, but never be edited/re-completed.
    q_pack_deleted, pack_deleted = make_card(base, batch["batchId"], owner, "PACK-DELETE")
    made_deleted = call("POST", base + "/cards/" + pack_deleted["cardId"] + "/complete",
                        {"version": pack_deleted["version"], "method": "HANDWRITTEN"}, owner,
                        label="complete card for delete/return")
    parcel_deleted = create_parcel(base, made_deleted, owner, "已软删")
    soft_made = call("POST", base + "/cards/" + made_deleted["cardId"] + "/soft-delete",
                     {"version": made_deleted["version"]}, owner, label="soft delete packed Card")
    expect_status("PUT", base + "/cards/" + soft_made["cardId"],
                  {"version": soft_made["version"], **qso_command(q_pack_deleted)}, owner, [409],
                  "soft-deleted Card cannot be edited")
    expect_status("POST", base + "/cards/" + soft_made["cardId"] + "/complete",
                  {"version": soft_made["version"], "method": "HANDWRITTEN"}, owner, [409],
                  "soft-deleted Card cannot be completed")
    before_unpack_stock = call("GET", batch_path, user=owner, label="inventory before unpack")
    task_request = key()
    parcel_returned = call("POST", base + "/parcels/" + parcel_deleted["parcelId"] + "/return-card", {
        "requestId": task_request, "version": parcel_deleted["version"],
        "cardId": soft_made["cardId"], "cardVersion": soft_made["version"]}, owner,
        label="return deleted Card from parcel")
    check(parcel_returned["terminated"] and parcel_returned["groups"][0]["cardIds"] == []
          and parcel_returned["returnTask"]["completed"], "returned single-card parcel terminates empty")
    check(parcel_returned["returnTask"]["requestId"] == task_request
          and parcel_returned["returnTask"]["actor"] == owner["name"]
          and parcel_returned["returnTask"]["at"], "completed return task retains original request, actor and time")
    deleted_rework = call("GET", base + "/cards/" + soft_made["cardId"], user=owner,
                          label="returned deleted Card")
    check(deleted_rework["stage"] == "REWORK" and deleted_rework["deleted"]
          and deleted_rework["currentQsoIds"] == [q_pack_deleted["qsoId"]],
          "returning deleted Card preserves deletion, occupancy and association")
    deleted_actions = actions(base, deleted_rework, owner)
    check("EDIT" not in deleted_actions["allowed"] and "COMPLETE" not in deleted_actions["allowed"],
          "deleted returned Card exposes no edit or completion action")
    for method, path, body, label in (
        ("PUT", base + "/parcels/" + parcel_deleted["parcelId"], {
            "version": parcel_returned["version"], "recipient": "x", "address": "x",
            "postalCode": None, "country": None, "phone": None, "email": None}, "terminated parcel cannot be edited"),
        ("POST", base + "/parcels/" + parcel_deleted["parcelId"] + "/dispatch", {
            "version": parcel_returned["version"], "method": "POST", "trackingNumber": None}, "terminated parcel cannot be dispatched"),
        ("GET", base + "/parcels/" + parcel_deleted["parcelId"] + "/receipt-link", None, "terminated parcel has no link"),
        ("POST", base + "/parcels", {
            "requestId": key(), "cardId": deleted_rework["cardId"],
            "cardVersion": deleted_rework["version"], "recipientCallsign": "TEST-DX",
            "recipient": "收件人", "address": "地址", "postalCode": None,
            "country": "中国", "phone": None, "email": None}, "deleted Card cannot be repacked"),
    ):
        expect_status(method, path, body, owner, [409], label)
    replay_return = call("POST", base + "/parcels/" + parcel_deleted["parcelId"] + "/return-card", {
        "requestId": task_request, "version": parcel_deleted["version"],
        "cardId": soft_made["cardId"], "cardVersion": soft_made["version"]}, owner,
        label="replay parcel return")
    check(replay_return == parcel_returned, "replaying original parcel return is inert")
    expect_status("POST", base + "/parcels/" + parcel_deleted["parcelId"] + "/resume-return",
                  {}, owner, [200], "completed return resume is idempotent")
    snapshot_after_return = call("GET", base + "/cards/" + soft_made["cardId"], user=owner,
                                 label="Card snapshot after parcel return")
    check(call("GET", batch_path, user=owner, label="inventory after unpack") == before_unpack_stock,
          "unpacking soft-deleted Card retains inventory occupancy")
    for field in ("qsoSnapshots", "image", "batchId", "cardDesignId", "designName", "createdAt", "createdBy"):
        assert snapshot_after_return.get(field) == soft_made.get(field), f"return changed Card snapshot field {field}"
    check(call("GET", base + "/qsos/" + q_pack_deleted["qsoId"], user=owner,
               label="QSO snapshot source") == q_pack_deleted, "Card return does not alter source QSO")
    deleted_creation = call("POST", base + "/cards/" + soft_made["cardId"] + "/return-to-creation",
                            {"requestId": key(), "version": snapshot_after_return["version"]}, owner,
                            label="deleted Card return to creation")
    deleted_release = call("POST", base + "/cards/" + soft_made["cardId"] + "/release",
                           {"version": deleted_creation["version"]}, owner,
                           label="release deleted Card after return to creation")
    check(deleted_release["released"] and deleted_release["deleted"]
          and deleted_release["currentQsoIds"] == [],
          "soft-deleted Card can be returned to creation and released without editing")

    # Non-deleted card returned from a parcel can be edited, completed and packed in a new parcel.
    q_repack, repack_card = make_card(base, batch["batchId"], owner, "REPACK")
    made_repack = call("POST", base + "/cards/" + repack_card["cardId"] + "/complete",
                       {"version": repack_card["version"], "method": "HANDWRITTEN"}, owner,
                       label="complete repack Card")
    old_parcel = create_parcel(base, made_repack, owner, "退包重制")
    old_parcel_version, old_card_version = old_parcel["version"], made_repack["version"]
    return_id = key()
    returned = call("POST", base + "/parcels/" + old_parcel["parcelId"] + "/return-card", {
        "requestId": return_id, "version": old_parcel_version,
        "cardId": made_repack["cardId"], "cardVersion": old_card_version}, owner,
        label="return Card for rework")
    returned_card = call("GET", base + "/cards/" + made_repack["cardId"], user=owner,
                         label="returned Card for edit")
    edits = {"version": returned_card["version"], **qso_command(q_repack), "address": "重制后新地址"}
    corrected = call("PUT", base + "/cards/" + returned_card["cardId"], edits, owner,
                     label="edit returned Card")
    completed = call("POST", base + "/cards/" + corrected["cardId"] + "/complete",
                     {"version": corrected["version"], "method": "HANDWRITTEN"}, owner,
                     label="complete reworked Card")
    new_parcel = create_parcel(base, completed, owner, "重新打包")
    replay_old = call("POST", base + "/parcels/" + old_parcel["parcelId"] + "/return-card", {
        "requestId": return_id, "version": old_parcel_version,
        "cardId": made_repack["cardId"], "cardVersion": old_card_version}, owner,
        label="replay old return after repacking")
    check(replay_old == returned and new_parcel["parcelId"] != old_parcel["parcelId"],
          "old return replay cannot affect reworked Card or newly created parcel")
    check(new_parcel["groups"][0]["cardIds"] == [completed["cardId"]]
          and new_parcel["parcelId"] != old_parcel["parcelId"], "reworked Card enters a new parcel")

    # A delivered Card remains frozen, even after soft deletion.
    q_delivered, delivered_card = make_card(base, batch["batchId"], owner, "DELIVERED")
    delivered_made = call("POST", base + "/cards/" + delivered_card["cardId"] + "/complete",
                          {"version": delivered_card["version"], "method": "HANDWRITTEN"}, owner,
                          label="complete delivery Card")
    delivered_parcel = create_parcel(base, delivered_made, owner, "已投递")
    dispatch = call("POST", base + "/parcels/" + delivered_parcel["parcelId"] + "/dispatch", {
        "version": delivered_parcel["version"], "method": "POST", "trackingNumber": "M105-TRACK"},
        owner, label="dispatch parcel")
    deleted_delivered = call("POST", base + "/cards/" + delivered_made["cardId"] + "/soft-delete",
                             {"version": delivered_made["version"]}, owner,
                             label="soft delete delivered Card")
    for method, path, body, label in (
        ("POST", base + "/parcels/" + delivered_parcel["parcelId"] + "/return-card", {
            "requestId": key(), "version": dispatch["version"], "cardId": delivered_made["cardId"],
            "cardVersion": deleted_delivered["version"]}, "delivered Card cannot return"),
        ("POST", base + "/cards/" + deleted_delivered["cardId"] + "/return-to-production", {
            "requestId": key(), "version": deleted_delivered["version"]}, "delivered Card cannot return directly"),
        ("POST", base + "/cards/" + deleted_delivered["cardId"] + "/release", {
            "version": deleted_delivered["version"]}, "delivered Card cannot release"),
        ("PUT", base + "/cards/" + deleted_delivered["cardId"], {
            "version": deleted_delivered["version"], **qso_command(q_delivered),
            "address": "不得更改"}, "delivered Card cannot edit"),
    ):
        expect_status(method, path, body, owner, [409], label)
    check(actions(base, deleted_delivered, owner)["blocking"] is not None,
          "delivered Card actions explain the blocking state")

    # Scope and role checks cover list, action reads and state-changing entry points.
    for user in (None, outsider):
        expect_status("GET", base + "/cards/deleted", None, user, [401, 403], "unauthorized deleted list")
        expect_status("GET", base + "/cards/" + delivered_card["cardId"] + "/actions", None,
                      user, [401, 403], "unauthorized action lookup")
        expect_status("POST", base + "/cards/" + delivered_card["cardId"] + "/soft-delete",
                      {"version": deleted_delivered["version"]}, user, [401, 403], "unauthorized mutation")
    for method, path, body in (
        ("GET", base + "/cards", None),
        ("GET", base + "/cards/" + delivered_card["cardId"] + "/actions", None),
        ("POST", base + "/cards/" + delivered_card["cardId"] + "/soft-delete",
         {"version": deleted_delivered["version"]}),
    ):
        expect_status(method, path, body, other, [403, 404], "other owner denied")
    expect_status("GET", other_base + "/cards/" + delivered_card["cardId"], None, owner,
                  [404], "same-name different instance cannot read Card")
    expect_status("GET", base + "/cards/" + delivered_card["cardId"], None, admin,
                  [200], "superuser can inspect Card")
    expect_status("POST", other_base + "/parcels", {
        "requestId": key(), "cardId": delivered_card["cardId"], "cardVersion": deleted_delivered["version"],
        "recipientCallsign": "TEST-DX", "recipient": "收件人", "address": "地址",
        "postalCode": None, "country": "中国", "phone": None, "email": None}, owner,
        [404], "same-name instance cannot pack foreign Card")

    # Lifecycle actions each get one auditable business event with the original actor and time.
    dates.add(today())
    tracked = [linear["cardId"], soft_made["cardId"], made_repack["cardId"], delivered_made["cardId"]]
    card_events = {card_id: audit_rows(base, owner, dates, card_id) for card_id in tracked}
    parcel_events = {item["parcelId"]: audit_rows(base, owner, dates, item["parcelId"])
                     for item in (parcel_deleted, old_parcel, new_parcel, delivered_parcel)}
    for card_id, rows in card_events.items():
        assert rows and len({event["id"] for event in rows}) == len(rows)
        assert all(event["actor"] == owner["name"] and event["occurredAt"] for event in rows)
    for parcel_id, rows in parcel_events.items():
        assert rows and len({event["id"] for event in rows}) == len(rows)
        assert all(event["actor"] == owner["name"] and event["occurredAt"] for event in rows)
    for card_id, expected_actions in {
        linear["cardId"]: ("RETURN_TO_PRODUCTION", "RETURN_TO_CREATION", "RELEASE"),
        soft_made["cardId"]: ("SOFT_DELETE", "RETURN_TO_CREATION", "RELEASE"),
        made_repack["cardId"]: ("RETURN_TO_PRODUCTION", "MANUAL_UPDATE", "COMPLETE"),
        delivered_made["cardId"]: ("SOFT_DELETE",),
    }.items():
        rows = card_events[card_id]
        for action in expected_actions:
            matches = [event for event in rows if event["action"] == action]
            expected_count = 2 if card_id == made_repack["cardId"] and action == "COMPLETE" else 1
            assert len(matches) == expected_count, f"{action} has incorrect business event count"
            assert all(event["actor"] == owner["name"] and event["occurredAt"] for event in matches)
            if expected_count == 2:
                assert {event["occurredAt"] for event in matches} == {
                    made_repack["production"]["at"], completed["production"]["at"]}
    for parcel_id in (parcel_deleted["parcelId"], old_parcel["parcelId"]):
        matches = [event for event in parcel_events[parcel_id] if event["action"] == "RETURN_CARD"]
        assert len(matches) == 1 and matches[0]["actor"] == owner["name"] and matches[0]["occurredAt"]

    stock_after = call("GET", batch_path, user=owner, label="final inventory")
    assert stock_after["batchId"] == stock_before["batchId"]
    assert stock_after["available"] <= stock_before["available"]
    # A released Card frees one allocation; the released QSO is the only one recreated above.
    source_after = call("GET", base + "/qsos/" + q_linear["qsoId"], user=owner,
                        label="released QSO after Card recreation")
    check(source_after == q_linear, "QSO facts remain unchanged by card lifecycle actions")

    saved = {
        "base": BASE, "callsignId": iid, "sameNameCallsignId": other_iid,
        "owner": owner["name"], "createdAt": instance["createdAt"],
        "instance": instance, "design": design, "batch": batch, "stock": stock_after,
        "sourceQsos": {q_linear["qsoId"]: q_linear, q_pack_deleted["qsoId"]: q_pack_deleted,
                       q_repack["qsoId"]: q_repack, q_delivered["qsoId"]: q_delivered},
        "cards": {card_id: call("GET", base + "/cards/" + card_id, user=owner,
                                label="final Card fixture") for card_id in tracked},
        "parcels": {parcel_id: call("GET", base + "/parcels/" + parcel_id, user=owner,
                                    label="final parcel fixture") for parcel_id in parcel_events},
        "cardEvents": card_events, "parcelEvents": parcel_events,
        "auditDates": sorted(dates),
    }
    write_json(FIXTURE, saved)
    evidence("http", {"checkedAt": datetime.now(timezone.utc).isoformat(), "base": BASE,
                       "callsignId": iid, "passed": checks,
                       "cardIds": tracked, "parcelIds": list(parcel_events),
                       "auditCounts": {"cards": {key: len(value) for key, value in card_events.items()},
                                       "parcels": {key: len(value) for key, value in parcel_events.items()}},
                       "inventoryAfter": stock_after})
    print("PASS: M1-05 HTTP lifecycle checks; fixture saved for actual-restart verification")


def verify_restart(state):
    saved = json.loads(FIXTURE.read_text(encoding="utf-8"))
    assert saved["base"] == BASE
    owner = state[saved["owner"]]
    base = API + "/instances/" + saved["callsignId"]
    for card_id, expected in saved["cards"].items():
        actual = call("GET", base + "/cards/" + card_id, user=owner, label="Card after restart")
        assert actual == expected, "Card lifecycle, snapshot or history changed after restart"
        assert audit_rows(base, owner, saved["auditDates"], card_id) == saved["cardEvents"][card_id]
    for parcel_id, expected in saved["parcels"].items():
        actual = call("GET", base + "/parcels/" + parcel_id, user=owner, label="parcel after restart")
        assert actual == expected, "parcel membership, termination or return task changed after restart"
        assert audit_rows(base, owner, saved["auditDates"], parcel_id) == saved["parcelEvents"][parcel_id]
    for qso_id, expected in saved["sourceQsos"].items():
        actual = call("GET", base + "/qsos/" + qso_id, user=owner, label="source QSO after restart")
        assert actual == expected, "source QSO values or version changed after restart"
    stock = call("GET", base + "/cardbatches/" + saved["batch"]["batchId"], user=owner,
                 label="inventory after restart")
    assert stock == saved["stock"], "derived inventory state changed after restart"
    result = {"checkedAt": datetime.now(timezone.utc).isoformat(), "base": BASE,
              "callsignId": saved["callsignId"], "cardsChecked": len(saved["cards"]),
              "parcelsChecked": len(saved["parcels"]), "sourceQsosChecked": len(saved["sourceQsos"]),
              "eventsStable": True, "inventoryStable": True}
    evidence("restart", result)
    print("PASS: actual restart preserves M1-05 Card, parcel, audit, QSO and inventory results")


def project_old_shape(expected, actual):
    """Compare only fields that existed in the M1-04 response, including nested objects."""
    if isinstance(expected, dict):
        assert isinstance(actual, dict) and set(expected).issubset(actual), "old response fields are missing"
        return {field: project_old_shape(value, actual[field]) for field, value in expected.items()}
    if isinstance(expected, list):
        assert isinstance(actual, list) and len(actual) == len(expected), "old response list changed"
        return [project_old_shape(old_item, new_item) for old_item, new_item in zip(expected, actual)]
    return actual


def capture_existing(state):
    old = json.loads(EXISTING_FIXTURE.read_text(encoding="utf-8"))
    assert old["base"] == BASE and old.get("callsignId")
    owner = state[old["owner"]]
    base = API + "/instances/" + old["callsignId"]
    paths = []
    for item in old["objects"]:
        path = item.get("path", "")
        if "/cards/" in path or "/parcels/" in path:
            if not path.startswith(base + "/"):
                continue
            if "/cards/" in path and path.endswith("/cards"):
                continue
            paths.append(path)
    assert paths, "M1-04 fixture has no existing Card/Parcel object paths"
    baseline = []
    for path in paths:
        value = call("GET", path, user=owner, label="capture existing M1-04 object")
        baseline.append({"path": path, "value": value})
    write_json(EXISTING_BASELINE, {"base": BASE, "callsignId": old["callsignId"],
                                   "owner": old["owner"], "objects": baseline})
    evidence("existing", {"checkedAt": datetime.now(timezone.utc).isoformat(),
                           "callsignId": old["callsignId"], "objectsCaptured": len(baseline)})
    print("PASS: captured stable M1-04 Card/Parcel fields for post-upgrade comparison")


def verify_existing(state):
    saved = json.loads(EXISTING_BASELINE.read_text(encoding="utf-8"))
    assert saved["base"] == BASE and saved.get("objects")
    owner = state[saved["owner"]]
    for item in saved["objects"]:
        actual = call("GET", item["path"], user=owner, label="existing object after upgrade")
        assert project_old_shape(item["value"], actual) == item["value"], \
            "M1-04 stable Card/Parcel fields changed after upgrade"
    evidence("existing-verify", {"checkedAt": datetime.now(timezone.utc).isoformat(),
                                  "callsignId": saved["callsignId"],
                                  "objectsCompared": len(saved["objects"]),
                                  "stableFieldsUnchanged": True})
    print("PASS: existing M1-04 Card/Parcel stable fields remain unchanged")


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=["test", "verify-restart", "capture-existing", "verify-existing"])
    args = parser.parse_args()
    state = json.loads(STATE.read_text(encoding="utf-8"))
    assert state["base"] == BASE == "http://127.0.0.1:8091", "only the isolated M0 8091 environment is supported"
    for account in ("m0-owner-a", "m0-owner-b", "m0-outsider", "admin"):
        assert account in state, "reuse existing M0 accounts; do not initialize or clear the environment"
    {"test": smoke, "verify-restart": verify_restart,
     "capture-existing": capture_existing, "verify-existing": verify_existing}[args.command](state)


if __name__ == "__main__":
    main()
