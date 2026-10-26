"""M4-03 isolated HTTP lifecycle smoke for Halo at 127.0.0.1:8091.

Run ``python tools/m4_03_smoke.py smoke --run <name>`` once. Existing fixtures,
including incomplete ones, are preserved and cannot be reused; choose a new
``--run`` name for another smoke. Run ``readback --run <name>`` only after the
ordinary package has actually restarted and the smoke fixture is complete.
The script creates one BI1M403 instance, reuses M2-03 owner/operator accounts,
and keeps private API responses in ignored .dev fixtures. Public evidence stores
check labels and HTTP statuses only.
"""

import argparse
from datetime import datetime, timezone
import json
import re
import sys
import uuid

from m0_smoke import API, BASE, ROOT, STATE, request
from m1_01_smoke import object_events, today, write_json
from m1_02_smoke import png_fixture, upload_fixture


M2_FIXTURE = ROOT / ".dev" / "m2-03-fixture.json"
EVIDENCE = ROOT / "docs" / "delivery" / "evidence"
FIXTURE = None
SAVED = None
CHECKS = []
STEP = "initialization"
WRITE_BASE = None

CARD_FIELDS = (
    "qsoDate", "timeOn", "stationCallsign", "call", "mode", "band", "freq",
    "myCity", "myGridsquare", "qth", "address", "gridsquare", "callSubject",
    "myRig", "myAntenna", "myFeedline", "txPwr", "rig", "antenna", "feedline",
    "rxPwr", "details",
)
RECEIPT_API = "/apis/api.qsl.halo.run/v1alpha1"
GOVERNANCE_API = API + "/instance-governance"


def read(path):
    return json.loads(path.read_text(encoding="utf-8"))


def save():
    write_json(FIXTURE, SAVED)


def check(condition, label):
    CHECKS.append({"check": label, "status": "pass" if condition else "fail",
                   "passed": bool(condition)})
    if not condition:
        raise AssertionError(label)
    print("PASS:", label, flush=True)


def call(method, target, body=None, user=None, statuses=(200,), label="M4-03 HTTP"):
    if method != "GET":
        create_instance = (method == "POST" and target == API + "/instances"
                           and isinstance(body, dict) and body.get("callsign") == "BI1M403")
        own_business = WRITE_BASE is not None and target.startswith(WRITE_BASE + "/")
        own_upload = target.startswith("/apis/uc.api.storage.halo.run/v1alpha1/attachments/")
        own_governance = (WRITE_BASE is not None
                          and target == GOVERNANCE_API + "/" + SAVED["instance"]["callsignId"] + "/block")
        assert create_instance or own_business or own_upload or own_governance, \
            "M4-03 smoke refuses writes outside its new BI1M403 instance"
    status, value = request(method, target, body, user=user)
    CHECKS.append({"check": label, "status": status, "passed": status in statuses})
    if status not in statuses:
        if SAVED is not None and not SAVED.get("complete"):
            SAVED["failure"] = {"step": STEP, "check": label, "status": status}
            save()
        raise AssertionError(f"{label}: expected HTTP {statuses}, got {status}")
    return value


def expect_status(method, target, body, user, statuses, label):
    if method != "GET" and WRITE_BASE is not None and not target.startswith(WRITE_BASE + "/"):
        foreign_target = (statuses == (404,) and SAVED is not None
                          and target.startswith(API + "/instances/" + SAVED["foreignInstanceId"] + "/")
                          and target.endswith("/note"))
        assert foreign_target, "M4-03 smoke refuses writes outside its new BI1M403 instance"
    status, _ = request(method, target, body, user=user)
    CHECKS.append({"check": label, "status": status, "passed": status in statuses})
    if status not in statuses:
        raise AssertionError(f"{label}: expected HTTP {statuses}, got {status}")
    return status


def request_id(name):
    if name not in SAVED["requests"]:
        SAVED["requests"][name] = str(uuid.uuid4())
        save()
    return SAVED["requests"][name]


def base():
    return API + "/instances/" + SAVED["instance"]["callsignId"]


def path(kind, object_id=None):
    value = base() + "/" + kind
    return value if object_id is None else value + "/" + object_id


def create_once(name, target, body, owner):
    if name not in SAVED["objects"]:
        result = call("POST", target, {**body, "requestId": request_id(name)}, owner,
                      (201,), "create " + name)
        SAVED["objects"][name] = result
        save()
    return SAVED["objects"][name]


def current_card(owner, name, persist=True):
    card_id = SAVED["objects"][name]["cardId"]
    value = call("GET", path("cards", card_id), user=owner, label="read " + name)
    if persist:
        SAVED["objects"][name] = value
        save()
    return value


def current_parcel(owner, name, persist=True):
    parcel_id = SAVED["objects"][name]["parcelId"]
    value = call("GET", path("parcels", parcel_id), user=owner, label="read " + name)
    if persist:
        SAVED["objects"][name] = value
        save()
    return value


def stock(owner):
    return call("GET", path("cardbatches", SAVED["objects"]["batch"]["batchId"]),
                user=owner, label="read derived batch inventory")


def set_blocked(admin, blocked):
    instance_id = SAVED["instance"]["callsignId"]
    current = call("GET", GOVERNANCE_API + "/" + instance_id, user=admin,
                   label="read instance governance")
    if current["blocked"] != blocked:
        current = call("PUT", GOVERNANCE_API + "/" + instance_id + "/block",
                       {"version": current["version"], "blocked": blocked}, admin,
                       label="set instance blocked state")
    return current


def note(owner, card_id):
    value = call("GET", path("cards", card_id) + "/note", user=owner,
                 label="read independent Card note")
    check(set(value) == {"cardId", "version", "text", "updatedBy", "updatedAt", "auditPending"},
          "independent note response has only its declared fields")
    check(value["cardId"] == card_id, "independent note belongs to the requested Card")
    return value


def put_note(owner, card_id, text, label):
    before = note(owner, card_id)
    card_before = call("GET", path("cards", card_id), user=owner,
                       label="read Card before note update")
    inventory_before = stock(owner)
    dates = set(SAVED.get("auditDates", []))
    dates.add(today())
    SAVED["auditDates"] = sorted(dates)
    save()
    result = call("PUT", path("cards", card_id) + "/note",
                  {"version": before["version"], "text": text}, owner,
                  label=label)
    check(set(result) == {"cardId", "version", "text", "updatedBy", "updatedAt", "auditPending"},
          "saved independent note response has only its declared fields")
    check(result["cardId"] == card_id, "saved independent note belongs to the requested Card")
    card_after = call("GET", path("cards", card_id), user=owner,
                      label="read Card after note update")
    check(result["version"] == card_after["version"] > card_before["version"],
          "note audit advances the shared object version")
    check({key: value for key, value in card_after.items() if key != "version"}
          == {key: value for key, value in card_before.items() if key != "version"}
          and card_after["updatedBy"] == card_before["updatedBy"]
          and card_after["updatedAt"] == card_before["updatedAt"],
          "note changes do not alter CardView business or modification fields")
    expected_text = None if text is None or not text.strip() else text
    serialized_card = json.dumps(card_after, ensure_ascii=False)
    content_not_exposed = (not expected_text or len(expected_text.strip()) < 8
                           or expected_text not in serialized_card)
    check("note" not in card_after and content_not_exposed,
          "CardView and full content response do not expose the independent note")
    check(result["text"] == expected_text and note(owner, card_id) == result,
          "independent note readback matches its saved normalized text")
    dates = set(SAVED.get("auditDates", []))
    dates.add(today())
    SAVED["auditDates"] = sorted(dates)
    check(stock(owner) == inventory_before, "note update does not affect derived inventory")
    save()
    return result


def note_audit(owner, card_id):
    dates = sorted(SAVED.get("auditDates", []))
    rows = object_events(base(), owner, dates, card_id)
    return [row for row in rows if row["action"] == "MANUAL_NOTE"]


def make_qso(owner, name, station_call, other_call, time_on):
    return create_once(name, path("qsos"), {
        "activityId": SAVED["instance"]["defaultActivity"]["activityId"],
        "qsoDate": "2026-10-23", "timeOn": time_on,
        "stationCallsign": station_call, "call": other_call, "mode": "SSB",
        "band": "20m", "freq": "14.250", "myCity": "M403 我方地点",
        "qth": "M403 对方地点", "address": "M403 原始地址",
        "myRig": "M403 原始设备", "rig": "M403 对方设备",
    }, owner)


def create_card(owner, name, qso_names):
    if name not in SAVED["objects"]:
        qso_ids = [SAVED["objects"][qso_name]["qsoId"] for qso_name in qso_names]
        card = call("POST", path("cards"), {
            "requestId": request_id(name), "batchId": SAVED["objects"]["batch"]["batchId"],
            "qsoIds": qso_ids,
        }, owner, (201,), "create " + name)
        SAVED["objects"][name] = card
        SAVED["qsoNames"][name] = list(qso_names)
        save()
    return SAVED["objects"][name]


def image_attachment(owner):
    if "imageAttachmentName" not in SAVED:
        uploaded = upload_fixture(owner, png_fixture(25, 93, 171), "image/png", "png")
        check(uploaded["spec"]["mediaType"] == "image/png",
              "M4-03 fixture image is a local 8091 attachment")
        SAVED["imageAttachmentName"] = uploaded["metadata"]["name"]
        save()
    return SAVED["imageAttachmentName"]


def complete_card(owner, card_name):
    card = current_card(owner, card_name)
    if card["stage"] == "CREATION":
        card = call("POST", path("cards", card["cardId"]) + "/complete",
                    {"version": card["version"], "method": "HANDWRITTEN"}, owner,
                    label="manually complete " + card_name)
        SAVED["objects"][card_name] = card
        save()
    return card


def create_parcel(owner, card_name, parcel_name):
    if parcel_name not in SAVED["objects"]:
        card = current_card(owner, card_name)
        parcel = call("POST", path("parcels"), {
            "requestId": request_id(parcel_name), "cardId": card["cardId"],
            "cardVersion": card["version"], "recipientCallsign": "TEST-DX-M403",
            "recipient": "M403 合成收件人", "address": "M403 合成收件地址",
            "postalCode": "100000", "country": "中国", "phone": None, "email": None,
        }, owner, (201,), "create " + parcel_name)
        SAVED["objects"][parcel_name] = parcel
        save()
    return SAVED["objects"][parcel_name]


def soft_delete(owner, card_name):
    card = current_card(owner, card_name)
    if not card["deleted"]:
        card = call("POST", path("cards", card["cardId"]) + "/soft-delete",
                    {"version": card["version"]}, owner, label="soft delete " + card_name)
        SAVED["objects"][card_name] = card
        save()
    return card


def return_to_creation(owner, card_name):
    card = current_card(owner, card_name)
    if card["stage"] == "REWORK":
        card = call("POST", path("cards", card["cardId"]) + "/return-to-creation", {
            "requestId": request_id("return-creation-" + card_name), "version": card["version"],
        }, owner, label="return " + card_name + " to creation")
        SAVED["objects"][card_name] = card
        save()
    return card


def return_from_parcel(owner, card_name, parcel_name):
    parcel = current_parcel(owner, parcel_name)
    if not parcel["terminated"]:
        card = current_card(owner, card_name)
        parcel = call("POST", path("parcels", parcel["parcelId"]) + "/return-card", {
            "requestId": request_id("return-parcel-" + parcel_name), "version": parcel["version"],
            "cardId": card["cardId"], "cardVersion": card["version"],
        }, owner, label="return " + card_name + " from " + parcel_name)
        SAVED["objects"][parcel_name] = parcel
        save()
    return parcel


def release(owner, card_name):
    card = current_card(owner, card_name)
    if not card["released"]:
        card = call("POST", path("cards", card["cardId"]) + "/release",
                    {"version": card["version"]}, owner, label="release " + card_name)
        SAVED["objects"][card_name] = card
        save()
    return card


def edit_body(snapshot, version):
    return {"version": version, "confirmIncomplete": True,
            **{field: snapshot.get(field) for field in CARD_FIELDS}}


def setup(owner):
    global WRITE_BASE
    if "instance" not in SAVED:
        instance = call("POST", API + "/instances", {
            "requestId": request_id("instance"), "callsign": "BI1M403",
        }, owner, (201,), "create isolated BI1M403 instance")
        SAVED["instance"] = instance
        save()
    WRITE_BASE = API + "/instances/" + SAVED["instance"]["callsignId"]

    if "imageAttachmentName" not in SAVED:
        image_attachment(owner)
    if "design" not in SAVED["objects"]:
        design = create_once("design", path("carddesigns"), {
            "name": "M403 多QSO与生命周期卡款", "purpose": "QSL",
            "designVersion": "M403-v1", "enabled": True, "qsoCapacity": 2,
            "imageAttachmentName": SAVED["imageAttachmentName"],
        }, owner)
        SAVED["objects"]["design"] = design
        save()
    if "batch" not in SAVED["objects"]:
        batch = create_once("batch", path("cardbatches"), {
            "cardDesignId": SAVED["objects"]["design"]["cardDesignId"],
            "name": "M403 生命周期批次", "totalQuantity": 20, "initialAvailable": 20,
        }, owner)
        SAVED["objects"]["batch"] = batch
        save()


def lifecycle_checks(owner, admin):
    pair = ["linearA", "linearB"]
    card = create_card(owner, "linearCard", pair)
    qso_ids = [SAVED["objects"][name]["qsoId"] for name in pair]
    check(card["currentQsoIds"] == qso_ids or set(card["currentQsoIds"]) == set(qso_ids),
          "capacity-two Card keeps both QSO associations")
    check(len(card["qsoSnapshots"]) == 2 and card["image"]["attachmentName"] == SAVED["imageAttachmentName"],
          "multi-QSO Card freezes both snapshots and original image reference")
    initial_note = note(owner, card["cardId"])
    check(initial_note["text"] is None, "new Card starts without an independent note")
    boundary_note = put_note(owner, card["cardId"], "M" * 2000,
                             "write note at the 2000-character limit")
    check(len(boundary_note["text"]) == 2000,
          "independent note accepts exactly 2000 characters")
    put_note(owner, card["cardId"], "", "clear note at the 2000-character limit")
    saved_note = put_note(owner, card["cardId"], "M403 创建阶段独立说明", "write creation-stage note")
    expect_status("PUT", path("cards", card["cardId"]) + "/note",
                  {"version": saved_note["version"] - 1, "text": "过期版本"}, owner,
                  (409,), "stale note version is rejected")
    expect_status("PUT", path("cards", card["cardId"]) + "/note",
                  {"version": saved_note["version"], "text": "M" * 2001}, owner,
                  (400,), "note longer than 2000 characters is rejected")
    put_note(owner, card["cardId"], "   ", "clear note with whitespace")
    stock_before = stock(owner)
    if "linearInitialStock" not in SAVED:
        SAVED["linearInitialStock"] = stock_before
        save()

    made = complete_card(owner, "linearCard")
    put_note(owner, made["cardId"], "M403 已制卡说明", "write note after production")
    parcel = create_parcel(owner, "linearCard", "linearParcel")
    deleted = soft_delete(owner, "linearCard")
    check(deleted["deleted"] and set(deleted["currentQsoIds"]) == set(qso_ids),
          "soft-deleted two-QSO Card retains both current associations")
    check(stock(owner)["occupied"] == stock_before["occupied"],
          "soft deletion retains one inventory occupancy")
    normal = call("GET", path("cards") + "?page=1&size=100", user=owner,
                  label="read normal card list")
    hidden = call("GET", path("cards/deleted") + "?page=1&size=100", user=owner,
                  label="read controlled deleted-card list")
    check(all(item["cardId"] != deleted["cardId"] for item in normal["items"])
          and any(item["cardId"] == deleted["cardId"] for item in hidden["items"]),
          "soft-deleted multi-QSO Card is hidden normally and visible in controlled list")
    put_note(owner, deleted["cardId"], "M403 软删阶段仍可维护说明", "write note while soft-deleted")

    returned = return_from_parcel(owner, "linearCard", "linearParcel")
    rework = current_card(owner, "linearCard")
    check(returned["terminated"] and returned["groups"][0]["cardIds"] == [],
          "single-card parcel terminates after returning its Card")
    check(rework["stage"] == "REWORK" and rework["deleted"]
          and set(rework["currentQsoIds"]) == set(qso_ids),
          "parcel return enters REWORK while retaining deletion and both associations")
    check(stock(owner)["occupied"] == stock_before["occupied"],
          "parcel return retains one inventory occupancy")
    put_note(owner, rework["cardId"], "M403 退回重制说明", "write note in REWORK")

    creation = return_to_creation(owner, "linearCard")
    check(creation["stage"] == "CREATION" and set(creation["currentQsoIds"]) == set(qso_ids),
          "second return enters CREATION and retains both associations")
    check(stock(owner)["occupied"] == stock_before["occupied"],
          "return to creation still retains one inventory occupancy")
    put_note(owner, creation["cardId"], "M403 再次创建阶段说明", "write note after return to creation")
    released = release(owner, "linearCard")
    after_release = stock(owner)
    check(released["released"] and released["deleted"] and released["currentQsoIds"] == [],
          "release clears every current QSO association while retaining soft deletion")
    check(after_release["occupied"] == stock_before["occupied"] - 1
          and after_release["available"] == stock_before["available"] + 1,
          "one released multi-QSO Card restores exactly one derived inventory unit")
    check(released["qsoSnapshots"] == card["qsoSnapshots"]
          and released["image"] == card["image"]
          and len(released["returnHistory"]) >= 2,
          "release retains original snapshots, image reference and return history")
    put_note(owner, released["cardId"], "M403 释放后仍可维护说明", "write note after release")
    put_note(owner, released["cardId"], "", "clear note after release")

    for index, qso_name in enumerate(pair):
        replacement = create_card(owner, "replacement" + str(index), [qso_name])
        check(replacement["currentQsoIds"] == [SAVED["objects"][qso_name]["qsoId"]],
              "released QSO can be assigned to a new Card: " + qso_name)
    check(stock(owner)["occupied"] == stock_before["occupied"] + 1,
          "recreating both released QSOs occupies two new Cards")

    delivered_pair = ["deliveredA", "deliveredB"]
    delivered = create_card(owner, "deliveredCard", delivered_pair)
    delivered_made = complete_card(owner, "deliveredCard")
    delivered_parcel = create_parcel(owner, "deliveredCard", "deliveredParcel")
    current_parcel(owner, "deliveredParcel")
    if SAVED["objects"]["deliveredParcel"].get("dispatch") is None:
        dispatched = call("POST", path("parcels", delivered_parcel["parcelId"]) + "/dispatch", {
            "version": SAVED["objects"]["deliveredParcel"]["version"],
            "method": "POST", "trackingNumber": "M403-TRACK",
        }, owner, label="dispatch delivered multi-QSO Card")
        SAVED["objects"]["deliveredParcel"] = dispatched
        save()
    put_note(owner, delivered["cardId"], "M403 已交付说明", "write note after dispatch")
    delivered_deleted = soft_delete(owner, "deliveredCard")
    check(delivered_deleted["deleted"] and delivered_deleted["stage"] == "MADE",
          "delivered multi-QSO Card is soft-deleted without changing its stage")
    put_note(owner, delivered_deleted["cardId"], "M403 软删后的投递说明",
             "write note after delivery and soft deletion")

    frozen_card = current_card(owner, "deliveredCard")
    frozen_parcel = current_parcel(owner, "deliveredParcel")
    card_snapshot = frozen_card["qsoSnapshots"]
    image_snapshot = frozen_card["image"]
    group_snapshot = frozen_parcel["groups"]
    stock_snapshot = stock(owner)
    for snapshot in card_snapshot:
        target = path("cards", frozen_card["cardId"]) + "/qsos/" + snapshot["qsoId"]
        expect_status("PUT", target, edit_body(snapshot, frozen_card["version"]), owner,
                      (409,), "delivered Card snapshot edit is rejected")
    for suffix, body in (
        ("/return-to-production", {"requestId": request_id("delivered-direct-return"),
                                     "version": frozen_card["version"]}),
        ("/return-to-creation", {"requestId": request_id("delivered-creation-return"),
                                   "version": frozen_card["version"]}),
        ("/release", {"version": frozen_card["version"]}),
    ):
        expect_status("POST", path("cards", frozen_card["cardId"]) + suffix,
                      body, owner, (409,), "delivered Card " + suffix.rsplit("/", 1)[-1] + " is rejected")
    expect_status("POST", path("parcels", frozen_parcel["parcelId"]) + "/return-card", {
        "requestId": request_id("delivered-parcel-return"), "version": frozen_parcel["version"],
        "cardId": frozen_card["cardId"], "cardVersion": frozen_card["version"],
    }, owner, (409,), "delivered parcel return is rejected")

    after_rejections = current_card(owner, "deliveredCard")
    parcel_after_rejections = current_parcel(owner, "deliveredParcel")
    check(after_rejections["qsoSnapshots"] == card_snapshot
          and after_rejections["image"] == image_snapshot
          and set(after_rejections["currentQsoIds"]) == {
              SAVED["objects"][name]["qsoId"] for name in delivered_pair},
          "rejected delivered-card actions preserve snapshots, image and associations")
    check(parcel_after_rejections["dispatch"] == frozen_parcel["dispatch"]
          and parcel_after_rejections["groups"] == group_snapshot
          and parcel_after_rejections["terminated"] == frozen_parcel["terminated"],
          "rejected return preserves dispatch facts and confirmation-group membership")
    check(stock(owner) == stock_snapshot,
          "rejected delivered-card actions preserve derived inventory")

    note_target = path("cards", frozen_card["cardId"]) + "/note"
    frozen_note = note(owner, frozen_card["cardId"])
    expect_status("GET", note_target, None, SAVED["users"]["operator"], (403,),
                  "unshared operator cannot read independent note")
    expect_status("PUT", note_target, {"version": frozen_note["version"], "text": "未授权"},
                  SAVED["users"]["operator"], (403,),
                  "unshared operator cannot write independent note")

    foreign_id = SAVED["foreignInstanceId"]
    expect_status("GET", API + "/instances/" + foreign_id + "/cards/" + frozen_card["cardId"],
                  None, owner, (404,), "foreign instance cannot resolve this Card")
    foreign_note_target = API + "/instances/" + foreign_id + "/cards/" + frozen_card["cardId"] + "/note"
    expect_status("GET", foreign_note_target, None, owner, (404,),
                  "foreign instance cannot resolve independent note")
    expect_status("PUT", foreign_note_target, {"version": frozen_note["version"], "text": "跨实例"},
                  owner, (404,), "foreign instance cannot write independent note")
    expect_status("GET", base() + "/cards/" + frozen_card["cardId"], None,
                  SAVED["users"]["operator"], (403,), "unshared operator cannot read Card")

    link = call("GET", path("parcels", frozen_parcel["parcelId"]) + "/receipt-link",
                user=owner, label="read delivered receipt link")
    check(set(link) == {"path"}, "receipt link exposes only its public path")
    fragment = link["path"].split("#", 1)[1].split("/")
    check(len(fragment) == 3 and fragment[0] == frozen_parcel["parcelId"],
          "receipt link identifies the delivered parcel and group")
    public_body = {"parcelId": fragment[0], "groupId": fragment[1], "token": fragment[2]}
    status, public_view = request("POST", RECEIPT_API + "/receipt/view", public_body)
    CHECKS.append({"check": "read public receipt summary", "status": status,
                   "passed": status == 200})
    check(status == 200, "public receipt summary returns HTTP 200")
    serialized_public = json.dumps(public_view, ensure_ascii=False)
    check(set(public_view) == {"senderCallsign", "recipientCallsign", "cards", "confirmedAt"}
          and all(set(item) == {"cardId", "qsos"} for item in public_view["cards"])
          and "note" not in serialized_public
          and "M403 软删后的投递说明" not in serialized_public,
          "public receipt omits independent note content and fields")

    put_note(owner, frozen_card["cardId"], "", "clear note after delivery and soft deletion")

    current_note = note(owner, frozen_card["cardId"])
    set_blocked(admin, True)
    expect_status("PUT", path("cards", frozen_card["cardId"]) + "/note",
                  {"version": current_note["version"], "text": "封锁期间不可写"}, owner,
                  (403,), "blocked instance rejects note writes")
    set_blocked(admin, False)

    SAVED["snapshot"] = {
        "design": call("GET", path("carddesigns", SAVED["objects"]["design"]["cardDesignId"]),
                       user=owner, label="freeze M4-03 design"),
        "batch": stock(owner),
        "cards": {name: current_card(owner, name) for name in
                  ("linearCard", "replacement0", "replacement1", "deliveredCard")},
        "parcels": {name: current_parcel(owner, name) for name in
                    ("linearParcel", "deliveredParcel")},
        "qsos": {name: call("GET", path("qsos", SAVED["objects"][name]["qsoId"]),
                            user=owner, label="freeze " + name)
                 for name in pair + delivered_pair},
        "notes": {name: note(owner, SAVED["objects"][name]["cardId"])
                  for name in ("linearCard", "replacement0", "replacement1", "deliveredCard")},
        "noteAudits": {name: note_audit(owner, SAVED["objects"][name]["cardId"])
                       for name in ("linearCard", "replacement0", "replacement1", "deliveredCard")},
    }
    linear_events = SAVED["snapshot"]["noteAudits"]["linearCard"]
    linear_changes = [row["changes"][0] for row in linear_events if row.get("changes")]
    check(len(linear_changes) >= 8
          and all(row["action"] == "MANUAL_NOTE" and len(row["changes"]) == 1
                  and row["changes"][0]["field"] == "note.text" for row in linear_events)
          and {("note.text", change["before"], change["after"]) for change in linear_changes}
              >= {("note.text", None, "M403 创建阶段独立说明"),
                  ("note.text", "M403 创建阶段独立说明", None),
                  ("note.text", None, "M403 已制卡说明"),
                  ("note.text", "M403 已制卡说明", "M403 软删阶段仍可维护说明"),
                  ("note.text", "M403 软删阶段仍可维护说明", "M403 退回重制说明"),
                  ("note.text", "M403 退回重制说明", "M403 再次创建阶段说明"),
                  ("note.text", "M403 再次创建阶段说明", "M403 释放后仍可维护说明"),
                  ("note.text", "M403 释放后仍可维护说明", None)},
          "independent note revisions and clears retain MANUAL_NOTE before/after audit")
    check(SAVED["snapshot"]["notes"]["linearCard"]["text"] is None
          and SAVED["snapshot"]["notes"]["deliveredCard"]["text"] is None,
          "cleared and delivered-card note values are frozen for readback")
    delivered_events = SAVED["snapshot"]["noteAudits"]["deliveredCard"]
    check(any(row.get("action") == "MANUAL_NOTE"
              and row.get("changes") == [{"field": "note.text", "before": None,
                                             "after": "M403 已交付说明"}]
              for row in delivered_events)
          and any(row.get("action") == "MANUAL_NOTE"
                  and row.get("changes") == [{"field": "note.text",
                                               "before": "M403 软删后的投递说明", "after": None}]
                  for row in delivered_events),
          "delivered and soft-deleted note write and clear remain audited")
    SAVED["complete"] = True
    save()
    check(True, "M4-03 fixture frozen for ordinary-package restart readback")


def readback(owner):
    assert SAVED.get("complete") and SAVED["base"] == BASE, \
        "completed M4-03 fixture required before readback"
    snapshot = SAVED["snapshot"]
    design = call("GET", path("carddesigns", snapshot["design"]["cardDesignId"]),
                  user=owner, label="read back frozen design")
    check(design == snapshot["design"], "card capacity and image attachment read back unchanged")
    batch = stock(owner)
    check(batch == snapshot["batch"], "derived inventory reads back unchanged")
    for name, expected in snapshot["cards"].items():
        check(current_card(owner, name, persist=False) == expected,
              "frozen card lifecycle, associations and snapshots read back: " + name)
    for name, expected in snapshot["parcels"].items():
        check(current_parcel(owner, name, persist=False) == expected,
              "frozen parcel dispatch and groups read back: " + name)
    for name, expected in snapshot["qsos"].items():
        actual = call("GET", path("qsos", SAVED["objects"][name]["qsoId"]),
                      user=owner, label="read back frozen " + name)
        check(actual == expected, "source QSO reads back unchanged: " + name)
    for name, expected in snapshot["notes"].items():
        actual = note(owner, SAVED["objects"][name]["cardId"])
        check(actual == expected, "independent note reads back unchanged: " + name)
        rows = note_audit(owner, SAVED["objects"][name]["cardId"])
        check(rows == snapshot["noteAudits"][name],
              "independent note audit reads back unchanged: " + name)


def main():
    global FIXTURE, SAVED, STEP, WRITE_BASE
    sys.stdout.reconfigure(encoding="utf-8")
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=("smoke", "readback"))
    parser.add_argument("--run", required=True, help="lowercase run tag used for the frozen fixture")
    args = parser.parse_args()
    if not re.fullmatch(r"[a-z0-9-]+", args.run):
        parser.error("--run must use lowercase letters, digits or hyphens")
    FIXTURE = ROOT / ".dev" / ("m4-03-" + args.run + "-fixture.json")
    passed = False
    new_fixture = False
    try:
        state = read(STATE)
        source = read(M2_FIXTURE)
        assert state["base"] == source["base"] == BASE == "http://127.0.0.1:8091", \
            "only the isolated 8091 environment is supported"
        assert isinstance(source.get("instanceId"), str) and source["instanceId"], \
            "M2-03 fixture must identify its isolated foreign instance"
        users = {name: source["users"][name] for name in ("owner", "operator")}
        if args.mode == "smoke":
            if FIXTURE.exists():
                SAVED = read(FIXTURE)
                assert SAVED["base"] == BASE and SAVED.get("run") == args.run
                if SAVED.get("complete"):
                    raise AssertionError("completed run fixtures are frozen; choose another --run")
                raise AssertionError("incomplete run fixture is preserved and cannot be resumed; choose another --run")
            else:
                SAVED = {"base": BASE, "run": args.run, "complete": False, "objects": {},
                         "requests": {}, "qsoNames": {}, "foreignInstanceId": source["instanceId"],
                         "users": users}
                save()
                new_fixture = True
            owner = users["owner"]
            setup(owner)
            check(SAVED["instance"]["callsignId"] != source["instanceId"],
                  "M4-03 instance is distinct from the M2-03 foreign-scope fixture")
            if "qsosCreated" not in SAVED:
                make_qso(owner, "linearA", "BI1M403", "BG4M403", "09:00")
                make_qso(owner, "linearB", "BI1M403", "BG4M403", "09:01")
                make_qso(owner, "deliveredA", "BI1M403", "BG4M404", "10:00")
                make_qso(owner, "deliveredB", "BI1M403", "BG4M404", "10:01")
                check(SAVED["objects"]["design"]["qsoCapacity"] == 2,
                      "new design has capacity two")
                SAVED["qsosCreated"] = True
                save()
            STEP = "multi-QSO soft delete, returns, release and replacement cards"
            set_blocked(state["admin"], False)
            lifecycle_checks(owner, state["admin"])
        else:
            SAVED = read(FIXTURE)
            assert SAVED.get("run") == args.run
            assert SAVED.get("complete"), "readback requires a completed smoke fixture"
            WRITE_BASE = API + "/instances/" + SAVED["instance"]["callsignId"]
            readback(users["owner"])
        passed = True
    except Exception as error:
        if new_fixture and SAVED is not None and not SAVED.get("complete"):
            SAVED["failure"] = {"step": STEP, "type": type(error).__name__, "message": str(error)}
            save()
        print("FAIL:", args.mode, type(error).__name__,
              "(private details remain in .dev fixture)", flush=True)
    finally:
        passed = passed and bool(CHECKS) and all(item["passed"] for item in CHECKS)
        EVIDENCE.mkdir(parents=True, exist_ok=True)
        output = EVIDENCE / f"m4-03-http-{args.mode}-{args.run}.json"
        if output.exists():
            suffix = datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%S%fZ")
            output = output.with_name(output.stem + "-" + suffix + output.suffix)
        write_json(output, {"run": args.run, "checks": CHECKS,
                            "checkCount": len(CHECKS),
                            "passedCheckCount": sum(item["passed"] for item in CHECKS),
                            "passed": passed})
    if not passed:
        raise SystemExit(1)


if __name__ == "__main__":
    main()
