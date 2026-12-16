"""M1-04 real HTTP and actual-restart checks for the existing isolated Halo on 127.0.0.1:8091.

This script reuses only the provisioned M0 accounts and environment. It never initializes,
clears, installs, or restarts Halo. Receipt tokens are kept only in the ignored .dev fixture.
"""

import argparse
from datetime import datetime, timezone
from html.parser import HTMLParser
import json
import sys
from urllib.request import urlopen
import uuid

from m0_smoke import API, BASE, ROOT, STATE, expect, request, session
from m1_01_smoke import key, object_events, today, write_json


FIXTURE = ROOT / ".dev" / "m1-04-fixture.json"
RECEIPT_API = "/apis/api.qsl.halo.run/v1alpha1"


def evidence(name, value):
    write_json(ROOT / (".dev/m1-04-" + name + ".json"), value)


def safe_request(method, path, body, label):
    """Public endpoint failures must never echo a receipt token or response payload."""
    status, payload = request(method, path, body)
    if status not in (200, 201):
        raise AssertionError(f"{label}: unexpected HTTP status {status}")
    return payload


def safe_private(result, statuses, label):
    """Private request failures must not echo contact details or receipt links."""
    status, payload = result
    if status not in statuses:
        raise AssertionError(f"{label}: expected HTTP {statuses}, got {status}")
    return payload


def assert_public_shape(value):
    assert set(value) == {"senderCallsign", "recipientCallsign", "cards", "confirmedAt"}
    assert isinstance(value["cards"], list) and value["cards"]
    for card in value["cards"]:
        assert set(card) == {"cardId", "qsos"}
        assert card["qsos"]
        for qso in card["qsos"]:
            assert set(qso) == {"qsoDate", "mode", "band"}

def public_assets():
    class Assets(HTMLParser):
        def __init__(self):
            super().__init__()
            self.paths = []

        def handle_starttag(self, tag, attrs):
            values = dict(attrs)
            if tag == "script":
                self.paths.append(values["src"])
            elif tag == "link" and values.get("rel") == "stylesheet":
                self.paths.append(values["href"])

    with urlopen(BASE + RECEIPT_API + "/receipt", timeout=30) as response:
        assert response.status == 200
        assert response.headers["Cache-Control"] == "no-store"
        assert response.headers["Referrer-Policy"] == "no-referrer"
        assert "frame-ancestors 'none'" in response.headers["Content-Security-Policy"]
        parser = Assets()
        parser.feed(response.read().decode("utf-8"))
    assert len(parser.paths) == 2
    for path in parser.paths:
        assert path.startswith("/plugins/qsl-management-v3/assets/receipt.")
        with urlopen(BASE + path, timeout=30) as response:
            assert response.status == 200 and response.read()
    print("PASS: anonymous receipt HTML, declared script/style assets and security headers")


def smoke(state):
    public_assets()
    owner, other, outsider, admin = [state[name] for name in
                                    ("m0-owner-a", "m0-owner-b", "m0-outsider", "admin")]
    for user in (owner, other, outsider, admin):
        session(user)

    checks = []
    audit_dates = {today()}

    def check(condition, label):
        assert condition, label
        checks.append(label)
        print("PASS:", label)

    def events(object_id):
        audit_dates.add(today())
        return object_events(base, owner, audit_dates, object_id)

    def new_instance(user):
        return expect(request("POST", API + "/instances", {
            "requestId": key(), "callsign": "TEST-M104"}, user), [201], "independent same-name instance")

    first, same_name = new_instance(owner), new_instance(owner)
    assert first["callsign"] == same_name["callsign"] == "TEST-M104"
    assert first["callsignId"] != same_name["callsignId"]
    base = API + "/instances/" + first["callsignId"]
    same_name_base = API + "/instances/" + same_name["callsignId"]

    def create_stock(instance_base, user, suffix):
        design = expect(request("POST", instance_base + "/carddesigns", {
            "requestId": key(), "name": "M1-04 " + suffix + " 卡款"}, user), [201], "card design")
        batch = expect(request("POST", instance_base + "/cardbatches", {
            "requestId": key(), "cardDesignId": design["cardDesignId"],
            "name": "M1-04 " + suffix + " 批次", "totalQuantity": 20,
            "initialAvailable": 20}, user), [201], "card batch")
        return batch

    batch = create_stock(base, owner, "主实例")
    foreign_batch = create_stock(same_name_base, owner, "同名其他实例")
    batch_path = base + "/cardbatches/" + batch["batchId"]
    foreign_batch_path = same_name_base + "/cardbatches/" + foreign_batch["batchId"]

    def new_card(instance_base, batch_id, user, call, mode="SSB"):
        qso = expect(request("POST", instance_base + "/qsos", {
            "requestId": key(), "qsoDate": "2026-10-20", "timeOn": "12:34:56",
            "stationCallsign": "TEST-M104/P", "call": call, "mode": mode,
            "band": "20m", "freq": None, "myCity": "北京",
            "myGridsquare": None, "qth": None, "address": "卡片原始地址",
            "gridsquare": None}, user), [201], "QSO")
        command = {"requestId": key(), "batchId": batch_id, "qsoIds": [qso["qsoId"]]}
        card = expect(request("POST", instance_base + "/cards", command, user), [201], "Card")
        return qso, card, command

    def complete(instance_base, card, user):
        return expect(request("POST", instance_base + "/cards/" + card["cardId"] + "/complete", {
            "version": card["version"], "method": "HANDWRITTEN"}, user), [200], "manual production")

    qso, card, card_command = new_card(base, batch["batchId"], owner, "TEST-DX/P")
    made = complete(base, card, owner)
    assert made["stage"] == "MADE" and made["production"] is not None
    unmade_qso, unmade, _ = new_card(base, batch["batchId"], owner, "TEST-UNMADE")
    released_qso, released_card, _ = new_card(base, batch["batchId"], owner, "TEST-RELEASED")
    released = expect(request("POST", base + "/cards/" + released_card["cardId"] + "/release", {
        "version": released_card["version"]}, owner), [200], "released card sample")
    deleted_qso, deleted_card, _ = new_card(base, batch["batchId"], owner, "TEST-DELETED")
    deleted = expect(request("POST", base + "/cards/" + deleted_card["cardId"] + "/soft-delete", {
        "version": deleted_card["version"]}, owner), [200], "soft-deleted card sample")
    foreign_qso, foreign_card, _ = new_card(same_name_base, foreign_batch["batchId"], owner, "TEST-FOREIGN")
    foreign_made = complete(same_name_base, foreign_card, owner)
    foreign_batch_before = expect(request("GET", foreign_batch_path, user=owner), [200], "foreign stock baseline")

    create_body = {"requestId": key(), "cardId": made["cardId"], "cardVersion": made["version"],
                   "recipientCallsign": "test-dx", "recipient": "收件人甲",
                   "address": "人工核对后的收件地址", "postalCode": "100000",
                   "country": "中国", "phone": None, "email": None}
    for bad in ({**create_body, "recipient": "  "}, {**create_body, "address": ""},
                {**create_body, "recipientCallsign": "TEST-DX/P"},
                {**create_body, "recipientCallsign": "TEST DX"}):
        expect(request("POST", base + "/parcels", {**bad, "requestId": key()}, owner), [400],
               "invalid parcel input")
    for invalid_version in (None, -1, 1.5, "1", True):
        expect(request("POST", base + "/parcels", {**create_body, "requestId": key(),
               "cardVersion": invalid_version}, owner), [400], "invalid Card version")

    for blocked_card in (unmade, released, deleted):
        expect(request("POST", base + "/parcels", {**create_body, "requestId": key(),
               "cardId": blocked_card["cardId"], "cardVersion": blocked_card["version"]}, owner),
               [409], "non-packable Card")
    expect(request("POST", base + "/parcels", {**create_body, "requestId": key(),
           "cardId": foreign_made["cardId"], "cardVersion": foreign_made["version"]}, owner),
           [404], "same-name different-instance Card")

    parcel = safe_private(request("POST", base + "/parcels", create_body, owner), [201], "single-card parcel")
    parcel_id = parcel["parcelId"]
    parcel_path = base + "/parcels/" + parcel_id
    group = parcel["groups"][0]
    assert len(parcel["groups"]) == 1 and group["cardIds"] == [made["cardId"]]
    assert set(group) == {"groupId", "callsignId", "senderCallsign", "recipientCallsign", "cardIds", "receipt"}
    assert group["recipientCallsign"] == "TEST-DX" and group["receipt"] is None
    assert parcel["route"] == "DIRECT" and parcel["dispatch"] is None
    assert parcel["recipient"] == create_body["recipient"] and parcel["address"] == create_body["address"]
    assert parcel["postalCode"] == "100000" and parcel["country"] == "中国"
    assert parcel["phone"] is None and parcel["email"] is None
    assert safe_private(request("POST", base + "/parcels", create_body, owner), [201],
                        "same request id retry") == parcel
    listed = expect(request("GET", base + "/parcels?page=1&size=100", user=owner),
                    [200], "owner parcel list")
    assert any(item["parcelId"] == parcel["parcelId"] for item in listed["items"])
    expect(request("POST", base + "/parcels", {**create_body, "requestId": key()}, owner),
           [409], "same Card cannot enter a second current parcel")
    expect(request("POST", base + "/parcels", {**create_body, "recipient": "different",
           "requestId": create_body["requestId"]}, owner), [409], "request id bound to original content")

    status_path = parcel_path + "/status"
    summary = expect(request("GET", status_path, user=owner), [200], "parcel status")
    assert summary["parcelId"] == parcel_id and summary["dispatch"] is None
    before_dispatch_link = request("GET", parcel_path + "/receipt-link", user=owner)
    assert before_dispatch_link[0] == 409
    fake_token = "A" * 43
    fake_access = {"parcelId": parcel_id, "groupId": group["groupId"], "token": fake_token}
    status, _ = request("POST", RECEIPT_API + "/receipt/view", fake_access)
    assert status == 404, "a format-valid fake token must not open a receipt before dispatch"
    status, _ = request("POST", RECEIPT_API + "/receipt/confirm", {
        **fake_access, "acknowledgement": "ALL_RECEIVED"})
    assert status == 404, "a format-valid fake token must not confirm receipt before dispatch"
    check(status == 404,
          "pre-dispatch public access rejects a format-valid fake token; no real token exists to test here")

    edited = safe_private(request("PUT", parcel_path, {"version": parcel["version"],
        "recipient": "收件人乙", "address": "人工复核后的新地址", "postalCode": None,
        "country": "中国", "phone": "010-12345678", "email": None}, owner), [200],
        "edit contact snapshot before dispatch")
    assert edited["version"] > parcel["version"] and edited["recipient"] == "收件人乙"
    assert edited["address"] == "人工复核后的新地址" and edited["phone"] == "010-12345678"
    conflict = expect(request("PUT", parcel_path, {"version": parcel["version"],
           "recipient": "stale", "address": "stale", "postalCode": None,
           "country": None, "phone": None, "email": None}, owner), [409], "stale parcel version")
    assert conflict["message"] == "包裹已被修改，请重新读取后操作"
    expect(request("POST", parcel_path + "/dispatch", {"version": parcel["version"],
           "method": "POST", "trackingNumber": "stale"}, owner), [409], "stale dispatch version")
    expect(request("PUT", parcel_path, {"version": edited["version"], "recipient": "",
           "address": "x", "postalCode": None, "country": None, "phone": None, "email": None}, owner),
           [400], "required contact validation")
    for invalid_version in (None, -1, 1.5, "1", True):
        expect(request("PUT", parcel_path, {"version": invalid_version, "recipient": "x",
               "address": "x", "postalCode": None, "country": None, "phone": None, "email": None}, owner),
               [400], "invalid parcel edit version")
        expect(request("POST", parcel_path + "/dispatch", {"version": invalid_version,
               "method": "POST", "trackingNumber": None}, owner), [400], "invalid dispatch version")
    for invalid_method in (None, "", "  "):
        expect(request("POST", parcel_path + "/dispatch", {"version": edited["version"],
               "method": invalid_method, "trackingNumber": None}, owner), [400], "invalid dispatch method")

    for user in (None, other, outsider):
        for method, path, body in (("GET", base + "/parcels", None),
                                   ("POST", base + "/parcels", create_body),
                                   ("GET", parcel_path, None),
                                   ("GET", parcel_path + "/status", None),
                                   ("GET", parcel_path + "/receipt-link", None),
                                   ("PUT", parcel_path, {"version": edited["version"]})):
            result = request(method, path, body, user)
            assert result[0] in ([401, 403] if user is None or user == outsider else [403, 404]), \
                "unauthorized parcel access must be denied"
    assert expect(request("GET", parcel_path, user=admin), [200], "superuser parcel access")["parcelId"] == parcel_id
    other_instance_path = API + "/instances/" + same_name["callsignId"] + "/parcels/" + parcel_id
    safe_private(request("GET", other_instance_path, user=owner), [404], "same-name instance isolation")
    expect(request("GET", base + "/cards/" + made["cardId"] + "/delivery", user=owner), [200],
           "Card delivery lookup")
    before_delivery = expect(request("GET", base + "/cards/" + made["cardId"] + "/delivery", user=owner),
                             [200], "Card delivery before dispatch")
    assert before_delivery["parcel"]["parcelId"] == parcel_id

    # A second shipped parcel supplies a real, independent token for swap/tamper checks.
    second_qso, second_card, _ = new_card(base, batch["batchId"], owner, "TEST-DX/MM", "CW")
    second_made = complete(base, second_card, owner)
    batch_before = expect(request("GET", batch_path, user=owner), [200], "stock before parcel actions")
    second_body = {"requestId": key(), "cardId": second_made["cardId"],
        "cardVersion": second_made["version"], "recipientCallsign": "TEST-DX",
        "recipient": "另一收件人", "address": "另一人工核对地址", "postalCode": None,
        "country": None, "phone": None, "email": None}
    second_parcel = safe_private(request("POST", base + "/parcels", second_body, owner), [201],
                           "independent single-card parcel")
    second_path = base + "/parcels/" + second_parcel["parcelId"]
    second_dispatched = safe_private(request("POST", second_path + "/dispatch", {
        "version": second_parcel["version"], "method": "POST", "trackingNumber": None}, owner),
        [200], "dispatch independent parcel")
    second_group = second_dispatched["groups"][0]
    assert set(second_group) == {"groupId", "callsignId", "senderCallsign", "recipientCallsign", "cardIds", "receipt"}

    # After the successful pre-dispatch edit, invalid fields and stale requests did not alter the snapshot.
    latest = safe_private(request("GET", parcel_path, user=owner), [200], "parcel before dispatch")
    assert latest == edited
    dispatch = {"version": latest["version"], "method": "POST", "trackingNumber": "M104-TRACK-1"}
    dispatched = safe_private(request("POST", parcel_path + "/dispatch", dispatch, owner), [200], "dispatch")
    dispatch_at = dispatched["dispatch"]["at"]
    assert dispatched["dispatch"]["method"] == "POST"
    assert dispatched["dispatch"]["trackingNumber"] == "M104-TRACK-1"
    assert dispatched["dispatch"]["actor"] == owner["name"]
    assert safe_private(request("POST", parcel_path + "/dispatch", dispatch, owner), [200],
                        "same dispatch retry") == dispatched
    expect(request("POST", parcel_path + "/dispatch", {**dispatch, "method": "COURIER"}, owner),
           [409], "different dispatch cannot replace original fact")
    assert safe_private(request("GET", parcel_path, user=owner), [200],
                        "dispatch timestamp preserved")["dispatch"]["at"] == dispatch_at
    expect(request("PUT", parcel_path, {"version": dispatched["version"], "recipient": "after",
           "address": "after", "postalCode": None, "country": None, "phone": None, "email": None}, owner),
           [409], "contact snapshot frozen after dispatch")
    link_result = request("GET", parcel_path + "/receipt-link", user=owner)
    if link_result[0] != 200:
        raise AssertionError(f"receipt link: unexpected HTTP status {link_result[0]}")
    link = link_result[1]
    assert set(link) == {"path"} and isinstance(link["path"], str)
    prefix = RECEIPT_API + "/receipt#" + parcel_id + "/" + group["groupId"] + "/"
    assert link["path"].startswith(prefix)
    token = link["path"][len(prefix):]
    assert len(token) == 43
    second_link_result = request("GET", second_path + "/receipt-link", user=owner)
    if second_link_result[0] != 200:
        raise AssertionError(f"second receipt link: unexpected HTTP status {second_link_result[0]}")
    second_link = second_link_result[1]
    second_prefix = RECEIPT_API + "/receipt#" + second_parcel["parcelId"] + "/" + second_group["groupId"] + "/"
    assert set(second_link) == {"path"} and second_link["path"].startswith(second_prefix)
    second_token = second_link["path"][len(second_prefix):]
    assert len(second_token) == 43 and second_token != token

    # The anonymous API must not inherit an owner/admin browser session.
    assert expect(request("GET", RECEIPT_API + "/receipt"), [200], "public receipt page")
    for method, path, body in (("GET", base + "/parcels", None),
                               ("GET", parcel_path, None),
                               ("GET", parcel_path + "/receipt-link", None),
                               ("GET", base + "/cards/" + made["cardId"] + "/delivery", None)):
        result = request(method, path, body)
        assert result[0] in (401, 403), "anonymous private API must be denied"

    public_body = {"parcelId": parcel_id, "groupId": group["groupId"], "token": token}
    wrong_token = ("B" if token[0] != "B" else "A") + token[1:]
    for tampered in ({**public_body, "token": wrong_token},
                     {**public_body, "parcelId": "parcel-does-not-exist"},
                     {**public_body, "groupId": str(uuid.uuid4())},
                     {**public_body, "token": second_token}):
        status, _ = request("POST", RECEIPT_API + "/receipt/view", tampered)
        assert status == 404, "tampered parcel/group/token must have the same unavailable response"
    status, _ = request("POST", RECEIPT_API + "/receipt/confirm", {
        **public_body, "acknowledgement": "NOT_RECEIVED"})
    assert status == 400, "confirmation requires explicit ALL_RECEIVED acknowledgement"

    public_one = safe_request("POST", RECEIPT_API + "/receipt/view", public_body, "public receipt view")
    public_two = safe_request("POST", RECEIPT_API + "/receipt/view", public_body, "repeated public receipt view")
    assert_public_shape(public_one)
    assert public_one == public_two and public_one["confirmedAt"] is None
    assert public_one["senderCallsign"] == "TEST-M104" and public_one["recipientCallsign"] == "TEST-DX"
    assert len(public_one["cards"]) == 1 and public_one["cards"][0]["cardId"] == made["cardId"]
    assert public_one["cards"][0]["qsos"] == [{"qsoDate": qso["qsoDate"], "mode": qso["mode"],
                                                "band": qso["band"]}]
    assert safe_private(request("GET", parcel_path, user=owner), [200],
                        "view does not confirm receipt")["groups"][0]["receipt"] is None
    check(public_one == public_two and public_one["confirmedAt"] is None,
          "anonymous repeat views expose only allowed QSO summary fields and never confirm automatically")

    before_confirm_events = events(parcel_id)
    confirmed = safe_request("POST", RECEIPT_API + "/receipt/confirm", {
        **public_body, "acknowledgement": "ALL_RECEIVED"}, "explicit receipt confirmation")
    assert_public_shape(confirmed)
    assert confirmed["confirmedAt"] is not None
    confirmed_at = confirmed["confirmedAt"]
    confirmed_again = safe_request("POST", RECEIPT_API + "/receipt/confirm", {
        **public_body, "acknowledgement": "ALL_RECEIVED"}, "repeated receipt confirmation")
    assert confirmed_again == confirmed
    link_after_confirm = request("GET", parcel_path + "/receipt-link", user=owner)
    if link_after_confirm[0] != 200 or link_after_confirm[1] != link:
        raise AssertionError("confirmed receipt link must keep the same read-only result path")
    private_after_confirm = safe_private(request("GET", parcel_path, user=owner), [200], "confirmed parcel")
    receipt = private_after_confirm["groups"][0]["receipt"]
    assert receipt == {"method": "LINK", "at": confirmed_at}
    final_events = events(parcel_id)
    confirm_events = [row for row in final_events if row["action"] == "CONFIRM_RECEIPT"]
    dispatch_events = [row for row in final_events if row["action"] == "DISPATCH"]
    assert len(confirm_events) == 1 and confirm_events[0]["occurredAt"] == confirmed_at
    assert len(dispatch_events) == 1 and dispatch_events[0]["occurredAt"] == dispatch_at
    assert len([row for row in final_events if row["action"] == "READ_RECEIPT"]) >= 2
    assert len(before_confirm_events) == 0 or all(row["action"] != "CONFIRM_RECEIPT" for row in before_confirm_events)
    check(receipt["at"] == confirmed_at and len(confirm_events) == 1,
          "explicit acknowledgement records one immutable receipt time and repeated confirmation adds no business event")

    confirmed_view = safe_request("POST", RECEIPT_API + "/receipt/view", public_body,
                                  "read-only confirmed receipt")
    assert confirmed_view["confirmedAt"] == confirmed_at
    assert safe_request("POST", RECEIPT_API + "/receipt/confirm", {
        **public_body, "acknowledgement": "ALL_RECEIVED"}, "repeat confirmed receipt") == confirmed

    card_path = base + "/cards/" + made["cardId"]
    qso_path = base + "/qsos/" + qso["qsoId"]
    card_after = expect(request("GET", card_path, user=owner), [200], "Card after parcel workflow")
    qso_after = expect(request("GET", qso_path, user=owner), [200], "QSO after parcel workflow")
    delivery_after = expect(request("GET", base + "/cards/" + made["cardId"] + "/delivery", user=owner),
                            [200], "Card delivery after receipt")
    batch_after = expect(request("GET", batch_path, user=owner), [200], "stock after parcel workflow")
    foreign_batch_after = expect(request("GET", foreign_batch_path, user=owner), [200], "foreign stock after parcel workflow")
    assert card_after == made and qso_after == qso
    assert batch_after == batch_before and foreign_batch_after == foreign_batch_before
    assert card_after["stage"] == "MADE" and card_after["production"] == made["production"]
    assert before_delivery["parcel"]["parcelId"] == parcel_id
    assert delivery_after["parcel"]["groups"][0]["receipt"]["at"] == confirmed_at
    check(card_after == made and qso_after == qso and batch_after == batch_before,
          "parcel, dispatch and receipt facts leave Card, QSO, versions and derived inventory unchanged")

    # Persist only the objects needed for a later actual-restart comparison. Token remains in ignored .dev.
    objects = [
        {"path": API + "/instances/" + first["callsignId"], "value": expect(
            request("GET", API + "/instances/" + first["callsignId"], user=owner), [200], "instance fixture")},
        {"path": API + "/instances/" + same_name["callsignId"], "value": expect(
            request("GET", API + "/instances/" + same_name["callsignId"], user=owner), [200], "same-name instance fixture")},
        {"path": base + "/qsos/" + qso["qsoId"], "value": qso_after},
        {"path": base + "/qsos/" + second_qso["qsoId"], "value": expect(
            request("GET", base + "/qsos/" + second_qso["qsoId"], user=owner), [200], "second QSO fixture")},
        {"path": card_path, "value": card_after},
        {"path": base + "/cards/" + second_card["cardId"], "value": expect(
            request("GET", base + "/cards/" + second_card["cardId"], user=owner), [200], "second Card fixture")},
        {"path": same_name_base + "/qsos/" + foreign_qso["qsoId"], "value": expect(
            request("GET", same_name_base + "/qsos/" + foreign_qso["qsoId"], user=owner), [200], "foreign QSO fixture")},
        {"path": same_name_base + "/cards/" + foreign_card["cardId"], "value": expect(
            request("GET", same_name_base + "/cards/" + foreign_card["cardId"], user=owner), [200], "foreign Card fixture")},
        {"path": batch_path, "value": batch_after},
        {"path": foreign_batch_path, "value": foreign_batch_after},
        {"path": parcel_path, "value": private_after_confirm},
        {"path": second_path, "value": safe_private(request("GET", second_path, user=owner), [200], "second parcel fixture")},
    ]
    parcel_events = events(parcel_id)
    fixture = {"base": BASE, "callsignId": first["callsignId"], "sameNameCallsignId": same_name["callsignId"],
        "owner": owner["name"], "objects": objects, "publicBody": public_body,
        "publicConfirmed": confirmed, "confirmedAt": confirmed_at,
        "auditDates": sorted(audit_dates), "parcelEvents": parcel_events,
        "checkedAt": datetime.now(timezone.utc).isoformat()}
    write_json(FIXTURE, fixture)
    evidence("http", {"checkedAt": fixture["checkedAt"], "base": BASE,
        "callsignId": first["callsignId"], "sameNameCallsignId": same_name["callsignId"],
        "passed": checks, "parcelId": parcel_id, "cardId": made["cardId"], "qsoId": qso["qsoId"],
        "confirmedAt": confirmed_at, "dispatchAt": dispatch_at,
        "parcelBusinessEvents": len([row for row in parcel_events if row["action"] == "CONFIRM_RECEIPT"]),
        "cardAndQsoVersionsUnchanged": True, "inventoryUnchanged": True,
        "linkMaterialExcluded": True, "publicContactFieldsExcluded": True})
    print("PASS: M1-04 HTTP checks; fixture saved for a later real-restart verification")


def verify_restart(state):
    saved = json.loads(FIXTURE.read_text(encoding="utf-8"))
    assert saved["base"] == BASE
    owner = state[saved["owner"]]
    base = API + "/instances/" + saved["callsignId"]
    parcel_id = saved["publicBody"]["parcelId"]
    rows = object_events(base, owner, saved["auditDates"], parcel_id)
    expected_rows = saved["parcelEvents"]
    assert rows == expected_rows, "parcel audit facts changed across actual restart"
    for item in saved["objects"]:
        result = request("GET", item["path"], user=owner)
        actual = (safe_private(result, [200], "business after actual restart")
                  if "/parcels/" in item["path"] else
                  expect(result, [200], "business after actual restart"))
        assert actual == item["value"], "business facts or versions changed across actual restart"
    public = safe_request("POST", RECEIPT_API + "/receipt/view", saved["publicBody"],
                          "public receipt after actual restart")
    assert_public_shape(public)
    assert public == saved["publicConfirmed"] and public["confirmedAt"] == saved["confirmedAt"]
    repeated = safe_request("POST", RECEIPT_API + "/receipt/confirm", {
        **saved["publicBody"], "acknowledgement": "ALL_RECEIVED"}, "repeat confirmation after restart")
    assert repeated == public
    confirms = [row for row in rows if row["action"] == "CONFIRM_RECEIPT"]
    assert len(confirms) == 1 and confirms[0]["occurredAt"] == saved["confirmedAt"]
    rows_after_retry = object_events(base, owner, saved["auditDates"], parcel_id)
    confirms_after_retry = [row for row in rows_after_retry if row["action"] == "CONFIRM_RECEIPT"]
    assert confirms_after_retry == confirms, "repeated post-restart confirmation added or changed a business event"
    evidence("restart", {"checkedAt": datetime.now(timezone.utc).isoformat(),
        "base": BASE, "callsignId": saved["callsignId"], "parcelId": parcel_id,
        "objectsChecked": len(saved["objects"]), "originalConfirmationTimePreserved": True,
        "oneConfirmationBusinessEvent": True, "publicFieldsRemainScoped": True,
        "inventoryAndSourceFactsPreserved": True, "linkMaterialExcluded": True})
    print("PASS: actual restart preserves parcel, confirmation, public result, source objects and inventory")


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=["test", "verify-restart"])
    args = parser.parse_args()
    state = json.loads(STATE.read_text(encoding="utf-8"))
    assert state["base"] == BASE, "only the existing isolated 8091 environment is supported"
    for account in ("m0-owner-a", "m0-owner-b", "m0-outsider", "admin"):
        assert account in state, "reuse provisioned accounts; never initialize or clear the environment"
    {"test": smoke, "verify-restart": verify_restart}[args.command](state)


if __name__ == "__main__":
    main()
