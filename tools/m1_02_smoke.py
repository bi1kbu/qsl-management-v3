"""M1-02 HTTP and restart checks; reuse the isolated 127.0.0.1:8091 Halo without resetting it."""

import argparse
from datetime import datetime, timezone
import hashlib
import json
import struct
import sys
from urllib.parse import urlsplit
import urllib.request
import zlib

from m0_audit_smoke import change_map
from m0_smoke import API, BASE, ROOT, STATE, STORE, expect, request, session
from m1_01_smoke import key, object_events, qso_command, today, write_json


FIXTURE = ROOT / ".dev" / "m1-02-fixture.json"
EXISTING = ROOT / ".dev" / "m1-02-before-upgrade.json"
PENDING_FIXTURE = ROOT / ".dev" / "m1-02-pending-stock-fixture.json"
STOCK_PROBE = "/apis/console.api.qslstockprobe.halo.run/v1alpha1"
UC_ATTACHMENTS = "/apis/uc.api.storage.halo.run/v1alpha1/attachments"
PROBES = ("qslprobe", "qslauditprobe", "qslqsoprobe", "qslstockprobe")


def evidence(name, value):
    write_json(ROOT / (".dev/m1-02-" + name + ".json"), value)


def page(path, user, number=1, size=20, extra=""):
    result = expect(request("GET", f"{path}?page={number}&size={size}{extra}", user=user),
                    [200], "paginated stock or Card collection")
    assert set(result) == {"items", "page", "size", "total"}, "unexpected pagination contract"
    assert result["page"] == number and result["size"] == size
    assert result["total"] >= len(result["items"])
    return result


def one_creation(events, resource, object_id, instance_id, actor, occurred_at):
    assert len(events) == 1, "stock creation or retry emitted duplicate business events"
    event = events[0]
    assert event["resource"] == resource and event["objectId"] == object_id
    assert event["callsignId"] == instance_id and event["action"] == "CREATE"
    assert event["actor"] == actor and event["occurredAt"] == occurred_at


def png_fixture(red, green, blue):
    # Tiny deterministic valid PNGs are test bytes, not product artwork.
    def chunk(kind, data):
        return struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data))
    header = struct.pack(">IIBBBBB", 1, 1, 8, 2, 0, 0, 0)
    return b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", header) + chunk(
        b"IDAT", zlib.compress(bytes((0, red, green, blue)))) + chunk(b"IEND", b"")


def upload_fixture(user, data, media_type, extension, base=BASE):
    assert base in (BASE, "http://127.0.0.1:8092")
    if base.endswith(":8092"):
        from m6_05_lifecycle import target
        target()
    boundary = "qsl-m102-" + key()
    filename = "m1-02-" + key() + "." + extension
    content = (f"--{boundary}\r\nContent-Disposition: form-data; name=\"file\"; filename=\"{filename}\"\r\n"
               f"Content-Type: {media_type}\r\n\r\n").encode("ascii") + data + f"\r\n--{boundary}--\r\n".encode("ascii")
    attachment = expect(request("POST", UC_ATTACHMENTS + "/-/upload", content, user,
                        "multipart/form-data; boundary=" + boundary, base=base), [200], "native UC fixture upload")
    assert attachment["spec"]["ownerName"] == user["name"]
    assert attachment["spec"]["mediaType"] == media_type
    permalink = attachment["status"]["permalink"]
    parsed = urlsplit(permalink)
    assert parsed.hostname in (None, "localhost", "127.0.0.1") and parsed.port in (None, urlsplit(base).port), "fixture must use isolated local storage"
    assert parsed.path.startswith("/upload/"), "fixture must use the isolated Halo local attachment policy"
    # Read the local attachment bytes directly; the JSON helper intentionally handles text APIs only.
    with urllib.request.urlopen(base + parsed.path, timeout=30) as response:
        assert response.status == 200 and response.read() == data, "uploaded attachment bytes differ"
    return attachment


def image_checks(state, base, iid, qso_body, events, check):
    owner, other, admin = state["m0-owner-a"], state["m0-owner-b"], state["admin"]
    blue, red = png_fixture(44, 94, 180), png_fixture(180, 52, 44)
    first = upload_fixture(owner, blue, "image/png", "png")
    second = upload_fixture(owner, red, "image/png", "png")
    text_file = upload_fixture(owner, "这不是卡款图片\n".encode("utf-8"), "text/plain", "txt")
    foreign = upload_fixture(other, blue, "image/png", "png")
    own_names = {first["metadata"]["name"], second["metadata"]["name"], text_file["metadata"]["name"]}
    own_list = expect(request("GET", UC_ATTACHMENTS + "?page=1&size=100&sort=metadata.creationTimestamp,desc", user=owner),
                      [200], "own UC attachment list")
    assert own_names.issubset({item["metadata"]["name"] for item in own_list["items"]})
    assert all(item["spec"]["ownerName"] == owner["name"] for item in own_list["items"])
    foreign_filter = expect(request("GET", UC_ATTACHMENTS + "?page=1&size=100&owner=" + other["name"], user=owner),
                            [200], "UC owner filter cannot expand current identity")
    assert all(item["spec"]["ownerName"] == owner["name"] for item in foreign_filter["items"])
    expect(request("GET", "/apis/api.console.halo.run/v1alpha1/attachments?page=1&size=20", user=owner),
           [403], "UC access must not grant global Console attachment access")
    designs = base + "/carddesigns"
    prior_total = page(designs, owner)["total"]
    for attachment_name in (foreign["metadata"]["name"], text_file["metadata"]["name"], "missing-" + key()):
        expect(request("POST", designs, {"requestId": key(), "name": "拒绝无效图片",
            "imageAttachmentName": attachment_name}, owner), [400], "foreign, non-image or nonexistent attachment")
    expect(request("POST", designs, {"requestId": key(), "name": "不能用他人的图片",
        "imageAttachmentName": first["metadata"]["name"]}, admin), [400], "superadmin selection still uses own attachment")
    expect(request("POST", designs, {"requestId": key(), "name": "不能绕过实例权限",
        "imageAttachmentName": foreign["metadata"]["name"]}, other), [403], "owned attachment cannot grant foreign callsign access")
    check(page(designs, owner)["total"] == prior_total,
          "native UC uploads and lists remain owner-scoped; invalid images and foreign instances are rejected without granting global attachment access")

    command = {"requestId": key(), "name": "M1-02 单张图片卡款", "imageAttachmentName": first["metadata"]["name"]}
    design = expect(request("POST", designs, command, owner), [201], "create design with own image")
    expected_image = {"attachmentName": first["metadata"]["name"], "path": urlsplit(first["status"]["permalink"]).path,
                      "url": first["status"]["permalink"], "unavailableReason": None}
    assert design["image"] == expected_image
    design_events = events(design["cardDesignId"])
    one_creation(design_events, "CardDesign", design["cardDesignId"], iid, owner["name"], design["createdAt"])
    assert change_map(design_events[0]) == {"name": (None, command["name"]),
        "imageAttachmentName": (None, expected_image["attachmentName"]), "imagePath": (None, expected_image["path"])}
    assert expect(request("POST", designs, command, owner), [201], "image design replay") == design
    for image_name in (None, second["metadata"]["name"]):
        expect(request("POST", designs, {**command, "imageAttachmentName": image_name}, owner),
               [409], "same design request cannot change or remove its original image")
    check(events(design["cardDesignId"]) == design_events
          and expected_image["path"] != urlsplit(second["status"]["permalink"]).path,
          "image design keeps the selected attachment and raw path; retries preserve one original audit and reject image changes")

    batch = expect(request("POST", base + "/cardbatches", {"requestId": key(), "cardDesignId": design["cardDesignId"],
        "name": "图片快照批次", "totalQuantity": 2, "initialAvailable": 1}, owner), [201], "image batch")
    qso = expect(request("POST", base + "/qsos", {**qso_body, "requestId": key(), "call": "TEST-IMAGE-DX"}, owner),
                 [201], "real QSO for image Card")
    card_command = {"requestId": key(), "batchId": batch["batchId"], "qsoIds": [qso["qsoId"]]}
    card = expect(request("POST", base + "/cards", card_command, owner), [201], "create image Card")
    assert card["image"] == expected_image
    assert expect(request("POST", base + "/cards", card_command, owner), [201], "image Card replay") == card
    card_path = base + "/cards/" + card["cardId"]
    qso = expect(request("PUT", base + "/qsos/" + qso["qsoId"], qso_command(qso, mode="CW"), owner),
                 [200], "QSO edit cannot rewrite saved image Card")
    assert expect(request("GET", card_path, user=owner), [200], "saved image Card read") == card
    assert all("image" not in item for item in page(base + "/cards", owner)["items"]), "Card summaries must not expose full image content"
    inventory = expect(request("GET", base + "/cardbatches/" + batch["batchId"], user=owner), [200], "image Card stock")
    check(card["qsoSnapshots"][0]["mode"] == "SSB" and qso["mode"] == "CW"
          and (inventory["occupied"], inventory["available"]) == (1, 0),
          "new Card stores an independent image and QSO snapshot, with audited content reads and exactly one stock use")
    file_evidence = {"attachmentName": first["metadata"]["name"], "path": expected_image["path"],
                     "sha256": hashlib.sha256(blue).hexdigest(), "owner": owner["name"]}
    return {"design": design, "batch": inventory, "qso": qso, "card": {"path": card_path, "value": card},
            "image": file_evidence}


def verify_existing_upgrade(state):
    """Compare the independently captured pre-upgrade sample; never replace that baseline."""
    prior = json.loads(EXISTING.read_text(encoding="utf-8"))
    base = API + "/instances/" + prior["callsignId"]
    owner = state["m0-owner-a"]
    paths = {
        "instance": base,
        "qso": base + "/qsos/" + prior["qso"]["qsoId"],
        "secondQso": base + "/qsos/" + prior["secondQso"]["qsoId"],
        "inventory": base + "/cardbatches/" + prior["inventory"]["batchId"],
        "card": base + "/cards/" + prior["card"]["cardId"],
    }
    values = {name: expect(request("GET", path, user=owner), [200], "existing " + name)
              for name, path in paths.items()}

    def compare(original, actual, path):
        if isinstance(original, dict):
            assert isinstance(actual, dict), path
            permitted_additions = {"card": {"image"}, "inventory": {"auditPending"}}.get(path, set())
            assert set(actual) - set(original) == permitted_additions, "unexpected new fields: " + path
            for field, value in original.items():
                assert field in actual, "missing original field: " + path + "." + field
                compare(value, actual[field], path + "." + field)
        elif isinstance(original, list):
            assert isinstance(actual, list) and len(original) == len(actual), path
            for index, (before, after) in enumerate(zip(original, actual)):
                compare(before, after, f"{path}[{index}]")
        else:
            assert original == actual, "original business value changed: " + path

    for name, actual in values.items():
        compare(prior[name], actual, name)
    assert values["inventory"]["auditPending"] is False, "old batch must not acquire invented pending history"
    assert values["card"]["image"] is None, "old Card must not gain a synthetic image"
    legacy_design = expect(request("GET", base + "/carddesigns/" + prior["card"]["cardDesignId"], user=owner),
                           [200], "legacy image-free design after upgrade")
    assert legacy_design["image"] is None and legacy_design["auditPending"] is False
    evidence("existing-upgrade", {"checkedAt": datetime.now(timezone.utc).isoformat(), "base": BASE,
                                   "baselineCheckedAt": prior["checkedAt"], "callsignId": prior["callsignId"],
                                   "originalFieldsUnchanged": list(paths), "legacyBatchAuditPending": False,
                                   "legacyDesignAndCardImagesRemainUnknown": True})
    print("PASS: original instance, two QSOs, Card and stock fields/versions survive the upgrade")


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

    def create_instance():
        return expect(request("POST", API + "/instances", {
            "requestId": key(), "callsign": "TEST-M102"}, owner), [201], "M1-02 independent instance")

    instance, foreign = create_instance(), create_instance()
    iid = instance["callsignId"]
    base = API + "/instances/" + iid
    foreign_base = API + "/instances/" + foreign["callsignId"]
    designs_path, batches_path = base + "/carddesigns", base + "/cardbatches"

    def events(object_id):
        dates.add(today())
        return object_events(base, owner, dates, object_id)

    assert page(designs_path, owner)["total"] == page(batches_path, owner)["total"] == 0
    design_command = {"requestId": key(), "name": "M1-02 中文卡款 · 无图"}
    design = expect(request("POST", designs_path, design_command, owner), [201], "create Card design")
    second_design = expect(request("POST", designs_path, {
        "requestId": key(), "name": "M1-02 第二卡款"}, owner), [201], "second Card design")
    did = design["cardDesignId"]
    design_path = designs_path + "/" + did
    design_events = events(did)
    one_creation(design_events, "CardDesign", did, iid, owner["name"], design["createdAt"])
    assert not design["auditPending"] and design["image"] is None
    assert expect(request("GET", design_path, user=owner), [200], "design detail") == design
    assert expect(request("POST", designs_path, design_command, owner), [201], "design replay") == design
    expect(request("POST", designs_path, {**design_command, "name": "不同命令"}, owner), [409], "design command conflict")
    for name in (None, "", " " * 2, "a" * 129):
        expect(request("POST", designs_path, {"requestId": key(), "name": name}, owner), [400], "invalid design name")
    assert events(did) == design_events
    first = page(designs_path, owner, size=1)
    second = page(designs_path, owner, number=2, size=1)
    check(first["total"] == second["total"] == 2
          and {row["cardDesignId"] for row in first["items"] + second["items"]}
          == {did, second_design["cardDesignId"]}
          and page(designs_path, owner, number=3, size=1)["items"] == [],
          "card design pagination, UTF-8, strict inputs and idempotent creation with one audit event")

    batch_command = {"requestId": key(), "cardDesignId": did, "name": "M1-02 印刷批次",
                     "totalQuantity": 3, "initialAvailable": 2}
    batch = expect(request("POST", batches_path, batch_command, owner), [201], "create batch")
    empty_batch = expect(request("POST", batches_path, {**batch_command, "requestId": key(),
        "name": "零可用批次", "totalQuantity": 1, "initialAvailable": 0}, owner), [201], "empty batch")
    other_batch = expect(request("POST", batches_path, {**batch_command, "requestId": key(),
        "cardDesignId": second_design["cardDesignId"], "name": "另一卡款批次"}, owner), [201], "other design batch")
    bid, batch_path = batch["batchId"], batches_path + "/" + batch["batchId"]
    batch_events = events(bid)
    one_creation(batch_events, "CardBatch", bid, iid, owner["name"], batch["createdAt"])
    assert not batch["auditPending"] and (batch["occupied"], batch["available"], batch["anomaly"]) == (0, 2, False)
    assert expect(request("POST", batches_path, batch_command, owner), [201], "batch replay") == batch
    expect(request("POST", batches_path, {**batch_command, "initialAvailable": 1}, owner), [409], "batch command conflict")
    for total, initial in ((None, 0), (1, None), (-1, 0), (1, -1), (1, 2), (1.5, 1), (2, 1.5), ("2", 1), (2, "1")):
        expect(request("POST", batches_path, {**batch_command, "requestId": key(),
               "totalQuantity": total, "initialAvailable": initial}, owner), [400], "invalid batch quantities")
    filtered = page(batches_path, owner, size=1, extra="&cardDesignId=" + did)
    filtered_next = page(batches_path, owner, number=2, size=1, extra="&cardDesignId=" + did)
    check(page(batches_path, owner)["total"] == 3 and filtered["total"] == filtered_next["total"] == 2
          and {row["batchId"] for row in filtered["items"] + filtered_next["items"]}
          == {bid, empty_batch["batchId"]} and events(bid) == batch_events,
          "batch pagination filters by design, preserves independent quantity baselines and audits creation once")

    foreign_design = expect(request("POST", foreign_base + "/carddesigns", {
        "requestId": key(), "name": "另一同名实例卡款"}, owner), [201], "foreign design")
    foreign_batch = expect(request("POST", foreign_base + "/cardbatches", {
        **batch_command, "requestId": key(), "cardDesignId": foreign_design["cardDesignId"]}, owner),
        [201], "foreign batch")
    for path in (foreign_base + "/carddesigns/" + did, foreign_base + "/cardbatches/" + bid):
        expect(request("GET", path, user=owner), [404], "foreign scoped object")
    expect(request("POST", batches_path, {**batch_command, "requestId": key(),
        "cardDesignId": foreign_design["cardDesignId"]}, owner), [404], "foreign design batch creation")
    expect(request("GET", batches_path + "?cardDesignId=" + foreign_design["cardDesignId"], user=owner),
           [404], "foreign design filter")
    for path in (designs_path, batches_path, designs_path + "/audit-pending", batches_path + "/audit-pending"):
        for query in ("?page=0", "?page=-1", "?size=0", "?size=101"):
            expect(request("GET", path + query, user=owner), [400], "invalid collection pagination")
    check(page(foreign_base + "/carddesigns", owner)["total"] == 1
          and page(foreign_base + "/cardbatches", owner)["total"] == 1,
          "same-name instances remain isolated and cross-instance stock references are rejected")

    qso_command_body = {"requestId": key(), "stationCallsign": "TEST-M102/P", "call": "TEST-DX/MM",
                        "qsoDate": "2026-10-19", "timeOn": "00:01", "mode": "SSB", "band": "20m",
                        "freq": None, "myCity": "北京", "myGridsquare": None, "qth": None,
                        "address": "对方邮寄地址（非架台地点）", "gridsquare": None}
    qso = expect(request("POST", base + "/qsos", qso_command_body, owner), [201], "QSO for Card")
    qid = qso["qsoId"]
    card_command = {"requestId": key(), "batchId": bid, "qsoIds": [qid]}
    for qids in ([], [qid, qid]):
        expect(request("POST", base + "/cards", {**card_command, "requestId": key(), "qsoIds": qids}, owner),
               [400], "single-QSO MVP boundary")
    expect(request("POST", base + "/cards", {**card_command, "requestId": key(),
        "batchId": empty_batch["batchId"]}, owner), [409], "no available stock")
    expect(request("POST", base + "/cards", {**card_command, "requestId": key(),
        "batchId": foreign_batch["batchId"]}, owner), [404], "foreign batch Card")
    expect(request("POST", foreign_base + "/cards", {**card_command, "requestId": key(),
        "batchId": foreign_batch["batchId"]}, owner), [404], "foreign QSO Card")
    card = expect(request("POST", base + "/cards", card_command, owner), [201], "create single-QSO Card")
    card_id, card_path = card["cardId"], base + "/cards/" + card["cardId"]
    assert card["currentQsoIds"] == [qid] and card["stage"] == "CREATION"
    assert not card["released"] and not card["deleted"] and not card["auditPending"] and card["image"] is None
    assert expect(request("POST", base + "/cards", card_command, owner), [201], "Card replay") == card
    expect(request("POST", base + "/cards", {**card_command, "requestId": key()}, owner), [409], "occupied QSO")
    expect(request("POST", base + "/cards", {**card_command, "batchId": other_batch["batchId"]}, owner),
           [409], "different Card command reuses request id")
    inventory = expect(request("GET", batch_path, user=owner), [200], "stock after Card")
    check((inventory["totalQuantity"], inventory["initialAvailable"], inventory["occupied"], inventory["available"])
          == (3, 2, 1, 1) and page(base + "/cards", owner)["total"] == 1,
          "single-QSO creation consumes exactly one Card; shortage, foreign data, replay and conflicts cannot duplicate stock use")

    changed_qso = expect(request("PUT", base + "/qsos/" + qid, qso_command(qso, qth="上海更正地点"), owner),
                         [200], "edit QSO after Card creation")
    before_read = events(card_id)
    assert expect(request("GET", card_path, user=owner), [200], "saved Card snapshot") == card
    after_read = events(card_id)
    new_events = [event for event in after_read if event["id"] not in {row["id"] for row in before_read}]
    assert len(new_events) == 1 and new_events[0]["action"] == "READ_CONTENT"
    assert new_events[0]["actor"] == owner["name"] and new_events[0]["objectId"] == card_id
    listed = page(base + "/cards", owner)
    assert listed["items"][0]["cardId"] == card_id and "qsoSnapshots" not in listed["items"][0]
    assert events(card_id) == after_read, "summary reads must not masquerade as full content retrieval"
    check(card["qsoSnapshots"][0]["qth"] is None and changed_qso["qth"] == "上海更正地点"
          and expect(request("GET", batch_path, user=owner), [200], "inventory after content reads") == inventory,
          "Card content uses saved QSO snapshot; important reads are audited without updating business values or stock")

    for path, original, object_id in ((design_path, design, did), (batch_path, inventory, bid)):
        before_events = events(object_id)
        assert expect(request("POST", path + "/retry-audit", user=owner), [200], "finished stock audit retry") == original
        assert events(object_id) == before_events
    check(page(designs_path + "/audit-pending", owner)["total"] == 0
          and page(batches_path + "/audit-pending", owner)["total"] == 0,
          "stock audit recovery endpoints are idempotent after acknowledgement and do not invent new events")

    read_paths = (designs_path, batches_path, design_path, batch_path, base + "/cards", card_path,
                  designs_path + "/audit-pending", batches_path + "/audit-pending")
    for user in (None, other, outsider):
        for path in read_paths:
            expect(request("GET", path, user=user), [401, 403], "unauthorized private stock or Card read")
        for path, body in ((designs_path, {"requestId": key(), "name": "forbidden"}),
                           (batches_path, {**batch_command, "requestId": key()}),
                           (base + "/cards", {**card_command, "requestId": key()}),
                           (design_path + "/retry-audit", None), (batch_path + "/retry-audit", None)):
            expect(request("POST", path, body, user), [401, 403], "unauthorized stock write or audit repair")
    for resource, object_id in (("carddesigns", did), ("cardbatches", bid), ("cards", card_id)):
        raw_path = STORE + "/" + resource + "/" + object_id
        for method, body in (("POST", {}), ("PUT", {}), ("DELETE", None)):
            path = STORE + "/" + resource if method == "POST" else raw_path
            expect(request(method, path, body, admin), [403], "generic business write blocked")
        expect(request("GET", raw_path, user=owner), [403], "owner generic business read blocked")
    expect(request("GET", STORE + "/cards/" + card_id, user=admin), [403], "generic Card content bypass blocked")
    assert expect(request("GET", design_path, user=admin), [200], "admin controlled stock read") == design
    check(page(designs_path, owner)["total"] == 2 and page(batches_path, owner)["total"] == 3
          and page(base + "/cards", owner)["total"] == 1,
          "anonymous, outsider and other-owner access is denied; raw Extension endpoints cannot bypass protected writes or Card audit")

    image_sample = image_checks(state, base, iid, qso_command_body, events, check)
    objects = [("carddesigns", design), ("carddesigns", second_design), ("cardbatches", inventory),
               ("cardbatches", empty_batch), ("cardbatches", other_batch), ("qsos", changed_qso),
               ("carddesigns", image_sample["design"]), ("cardbatches", image_sample["batch"]),
               ("qsos", image_sample["qso"])]
    keys = {"carddesigns": "cardDesignId", "cardbatches": "batchId", "qsos": "qsoId"}
    snapshots = [{"path": base + "/" + resource + "/" + value[keys[resource]], "value": value}
                 for resource, value in objects]
    cards = [{"path": card_path, "value": card}, image_sample["card"]]
    object_ids = [value[keys[resource]] for resource, value in objects] + [item["value"]["cardId"] for item in cards]
    saved_events = {object_id: events(object_id) for object_id in object_ids}
    write_json(FIXTURE, {"base": BASE, "callsignId": iid, "objects": snapshots, "cards": cards,
                        "image": image_sample["image"], "dates": sorted(dates), "events": saved_events})
    evidence("http", {"checkedAt": datetime.now(timezone.utc).isoformat(), "base": BASE,
                      "passed": checks, "callsignId": iid, "cardDesignId": did, "batchId": bid,
                      "qsoId": qid, "cardId": card_id,
                      "imageCardId": image_sample["card"]["value"]["cardId"], "image": image_sample["image"],
                      "eventIds": {oid: [event["id"] for event in rows] for oid, rows in saved_events.items()}})


def verify_restart(state):
    saved = json.loads(FIXTURE.read_text(encoding="utf-8"))
    assert saved["base"] == BASE
    owner, admin = state["m0-owner-a"], state["admin"]
    base = API + "/instances/" + saved["callsignId"]
    for item in saved["objects"]:
        actual = expect(request("GET", item["path"], user=owner), [200], "business value after actual restart")
        assert actual == item["value"], "stock, QSO or their versions changed on restart"
    for object_id, expected in saved["events"].items():
        assert object_events(base, owner, saved["dates"], object_id) == expected, "business audit changed on restart"
    for card in saved["cards"]:
        assert expect(request("GET", card["path"], user=owner), [200], "Card after actual restart") == card["value"]
    with urllib.request.urlopen(BASE + saved["image"]["path"], timeout=30) as response:
        assert response.status == 200 and hashlib.sha256(response.read()).hexdigest() == saved["image"]["sha256"]
    for probe in PROBES:
        expect(request("GET", "/apis/console.api." + probe + ".halo.run/v1alpha1/result", user=admin),
               [404], "ordinary JAR excludes probe endpoints")
    evidence("restart", {"checkedAt": datetime.now(timezone.utc).isoformat(), "base": BASE,
                         "callsignId": saved["callsignId"], "stockAndQsoUnchanged": True,
                         "cardSnapshotAndVersionsUnchanged": True, "auditEventsUnchanged": True,
                         "imageReferencesAndFileBytesUnchanged": True,
                         "probeEndpointStatuses": {probe: 404 for probe in PROBES}})
    print("PASS: actual restart preserves stock, QSO, Card snapshots and audits; ordinary package excludes probes")


def probe(state):
    for user in (None, state["m0-owner-a"], state["m0-outsider"]):
        expect(request("POST", STOCK_PROBE + "/verify", {}, user), [401, 403], "stock probe execution access")
        expect(request("GET", STOCK_PROBE + "/result", user=user), [401, 403], "stock probe report access")
    response = request("POST", STOCK_PROBE + "/verify", {}, state["admin"])
    result = expect(response, [200, 500], "real Halo stock probes")
    # The probe returns its actual report with 500 when one platform assertion fails.
    evidence("platform", result)
    assert response[0] == 200 and result["passed"] and result["checks"] and all(row["passed"] for row in result["checks"])
    assert len({row["name"] for row in result["checks"]}) == len(result["checks"])
    matches = [row["evidence"] for row in result["checks"] if row["name"] == "restart-pending-stock-fixture"]
    assert len(matches) == 1
    fixture = matches[0]
    assert fixture["pendingLeftForActualRestart"] and fixture["ownerUsername"] == "m0-owner-a"
    base = API + "/instances/" + fixture["callsignId"]
    owner = state[fixture["ownerUsername"]]
    before = {}
    for name, collection in (("design", "carddesigns"), ("batch", "cardbatches")):
        expected = fixture[name]
        item = expect(request("GET", base + "/" + collection + "/" + expected["objectId"], user=owner),
                      [200], "capture durable pending stock before restart")
        assert item["auditPending"] and item["createdBy"] == expected["actor"]
        assert item["createdAt"] == expected["occurredAt"]
        assert object_events(base, owner, [expected["eventDate"]], expected["objectId"]) == []
        pending = page(base + "/" + collection + "/audit-pending", owner)
        assert pending["total"] == 1 and pending["items"] == [item]
        before[name] = item
    write_json(PENDING_FIXTURE, {"base": BASE, "fixture": fixture, "before": before,
                                "capturedAt": datetime.now(timezone.utc).isoformat()})
    print(f"PASS: {len(result['checks'])} real Halo stock probes; two durable pending items retained for actual restart")


def verify_pending_restart(state):
    """Run once after installing the ordinary package and really restarting Halo; this consumes the fixture."""
    saved = json.loads(PENDING_FIXTURE.read_text(encoding="utf-8"))
    assert saved["base"] == BASE
    fixture = saved["fixture"]
    owner, other, outsider, admin = [state[name] for name in
                                    (fixture["ownerUsername"], "m0-owner-b", "m0-outsider", "admin")]
    base = API + "/instances/" + fixture["callsignId"]
    outcomes = {}
    for name, collection in (("design", "carddesigns"), ("batch", "cardbatches")):
        expected = fixture[name]
        item_path = base + "/" + collection + "/" + expected["objectId"]
        pending_path = base + "/" + collection + "/audit-pending"
        before = expect(request("GET", item_path, user=owner), [200], "pending stock after actual restart")
        assert before == saved["before"][name], "pending stock fields or versions changed on restart"
        assert before["auditPending"], "fixture already consumed; create a new probe fixture before claiming restart recovery"
        pending = page(pending_path, owner)
        assert pending["total"] == 1 and pending["items"] == [before]
        if name == "batch":
            filtered = page(pending_path, owner, extra="&cardDesignId=" + fixture["batchDesignId"])
            assert filtered["items"] == [before] and filtered["total"] == 1
            assert (before["totalQuantity"], before["initialAvailable"], before["occupied"], before["available"]) == (20, 18, 0, 18)
        else:
            expect(request("POST", base + "/cardbatches", {"requestId": key(),
                "cardDesignId": expected["objectId"], "name": "待补卡款不应创建批次",
                "totalQuantity": 1, "initialAvailable": 1}, owner), [409], "pending design blocks new batch")
        for user in (None, other, outsider):
            expect(request("GET", pending_path, user=user), [401, 403], "private pending stock listing")
            expect(request("POST", item_path + "/retry-audit", user=user), [401, 403], "unauthorized stock recovery")
        events = lambda: object_events(base, owner, [expected["eventDate"]], expected["objectId"])
        assert events() == [], "fixture's original creation audit was already completed"
        after = expect(request("POST", item_path + "/retry-audit", user=owner), [200], "repair original stock audit")
        assert after["auditPending"] is False and after["version"] > before["version"]
        assert {field: value for field, value in before.items() if field not in ("version", "auditPending")} == {
            field: value for field, value in after.items() if field not in ("version", "auditPending")
        }, "audit acknowledgement must not modify stock business facts"
        audited = events()
        one_creation(audited, expected["resource"], expected["objectId"], fixture["callsignId"],
                     expected["actor"], expected["occurredAt"])
        assert audited[0]["id"] == expected["eventId"], "recovery replaced original audit identity"
        for user in (owner, admin):
            assert expect(request("POST", item_path + "/retry-audit", user=user),
                          [200], "repeat acknowledged stock repair") == after
        assert events() == audited
        cleared = page(pending_path, owner)
        assert cleared["items"] == [] and cleared["total"] == 0
        outcomes[name] = {"objectId": expected["objectId"], "eventId": expected["eventId"],
                          "resource": expected["resource"], "discoveredAfterRestart": True,
                          "originalActorAndTimePreserved": True, "businessValuesUnchanged": True,
                          "eventCountAfterRepeatedRetry": 1, "pendingAfterRetry": 0,
                          "unauthorizedRecoveryRejected": True}
    for probe_name in PROBES:
        expect(request("GET", "/apis/console.api." + probe_name + ".halo.run/v1alpha1/result", user=admin),
               [404], "ordinary package excludes testing endpoint")
    evidence("pending-restart", {"checkedAt": datetime.now(timezone.utc).isoformat(), "base": BASE,
                                 "callsignId": fixture["callsignId"], "objects": outcomes,
                                 "probeEndpointStatuses": {name: 404 for name in PROBES}})
    print("PASS: pending design and batch survive actual restart, retain their original events and recover exactly once")


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=["verify-existing-upgrade", "test", "verify-restart", "probe",
                                            "verify-pending-restart"])
    args = parser.parse_args()
    state = json.loads(STATE.read_text(encoding="utf-8"))
    assert state["base"] == BASE, "only the existing isolated M0 development environment is supported"
    for account in ("m0-owner-a", "m0-owner-b", "m0-outsider", "admin"):
        assert account in state, "reuse provisioned M0 accounts; do not initialize or clear the environment"
    {"verify-existing-upgrade": verify_existing_upgrade, "test": smoke,
     "verify-restart": verify_restart, "probe": probe,
     "verify-pending-restart": verify_pending_restart}[args.command](state)


if __name__ == "__main__":
    main()
