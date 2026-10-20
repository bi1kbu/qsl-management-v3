"""HTTP fixtures and exact recovery checks for the isolated M0 Halo pair only."""

import argparse
from datetime import datetime, timezone
import hashlib
import json
from pathlib import Path
import sys
from urllib.parse import urlsplit
import urllib.request
import uuid

from m0_smoke import API, BASE, CONSOLE, ROOT, STATE, STORE, expect, request, session


RESTORE = "http://127.0.0.1:8092"
FIXTURE = ROOT / ".dev/m0-recovery-fixture.json"
SNAPSHOT = ROOT / ".dev/m0-recovery-snapshot.json"
RESULT = ROOT / ".dev/m0-recovery-http.json"
RESOURCES = ("callsigninstances", "activities", "qsos", "carddesigns", "cardbatches", "dailyaudits")
ATTACHMENTS = "/apis/storage.halo.run/v1alpha1/attachments"


def write_json(path, value):
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2) + "\n", encoding="utf-8", newline="\n")


def key():
    return str(uuid.uuid4())


class Client:
    def __init__(self, base, state):
        self.base = base
        self.state = state

    def call(self, method, path, body=None, user="admin", statuses=(200,)):
        identity = self.state[user] if user else None
        return expect(request(method, path, body, identity, base=self.base), statuses, method + " " + path)

    def all(self, path):
        items = []
        page = 1
        while True:
            req = urllib.request.Request(self.base + path + f"?page={page}&size=100",
                                         headers={"Accept": "application/json"})
            with session(self.state["admin"], self.base).open(req, timeout=30) as response:
                assert response.status == 200
                # Extension JSON exposes BigDecimal numerically. Preserve its decimal token;
                # binary Python floats would hide changes in a precise MHz value.
                result = json.loads(response.read(), parse_float=str)
            items.extend(result["items"])
            if not result["hasNext"]:
                assert len(items) == result["total"], "collection changed during snapshot: " + path
                return sorted(items, key=lambda item: item["metadata"]["name"])
            page += 1

    def attachment_content(self, path):
        assert path.startswith("/upload/") and not path.startswith("//"), "expected local Halo upload path"
        with session(self.state["admin"], self.base).open(self.base + path, timeout=30) as response:
            content = response.read()
            assert response.status == 200
        return {"path": path, "size": len(content), "sha256": hashlib.sha256(content).hexdigest()}


def attachment_path(attachment):
    link = attachment["status"]["permalink"]
    parsed = urlsplit(link)
    assert not parsed.query and not parsed.fragment, "fixture attachment should have a stable local path"
    assert not parsed.netloc or parsed.hostname in ("localhost", "127.0.0.1"), "external attachment is not a local-volume fixture"
    return parsed.path


def upload_attachment(client):
    filename = "qsl-m005-" + key() + ".txt"
    content = ("QSL M0-05\n冷备恢复附件原始字节验证；中文与未知值不能被改写。\n"
               "frequency=14.250000000000000001\n").encode("utf-8")
    boundary = "qsl-m005-" + key()
    payload = (
        f"--{boundary}\r\nContent-Disposition: form-data; name=\"policyName\"\r\n\r\ndefault-policy\r\n"
        f"--{boundary}\r\nContent-Disposition: form-data; name=\"file\"; filename=\"{filename}\"\r\n"
        "Content-Type: text/plain; charset=utf-8\r\n\r\n"
    ).encode("utf-8") + content + f"\r\n--{boundary}--\r\n".encode("utf-8")
    attachment = expect(request("POST", CONSOLE + "/attachments/upload", payload,
                        client.state["admin"], "multipart/form-data; boundary=" + boundary,
                        base=client.base), [200, 201], "native local attachment upload")
    actual = client.attachment_content(attachment_path(attachment))
    assert actual["size"] == len(content) and actual["sha256"] == hashlib.sha256(content).hexdigest(), \
        "uploaded attachment bytes changed before backup"
    return attachment["metadata"]["name"]


def fixture(client, attachment_name=None):
    assert client.base == BASE
    assert not FIXTURE.exists(), "fixture already exists; use it instead of silently replacing its stable IDs"
    if attachment_name is None:
        attachment_name = upload_attachment(client)
    attachment = client.call("GET", ATTACHMENTS + "/" + attachment_name)
    path = attachment_path(attachment)
    content = client.attachment_content(path)
    assert content["size"] > 0, "attachment fixture cannot be empty"
    instances = [client.call("POST", API + "/instances", {
        "requestId": key(), "callsign": "TEST-M005",
    }, user, (201,)) for user in ("m0-owner-a", "m0-owner-a", "m0-owner-b")]
    own = instances[0]
    base = API + "/instances/" + own["callsignId"]
    design = client.call("POST", base + "/carddesigns", {
        "requestId": key(), "name": "M0-05 恢复验证卡款·中文",
    }, "m0-owner-a", (201,))
    batch = client.call("POST", base + "/cardbatches", {
        "requestId": key(), "cardDesignId": design["cardDesignId"],
        "name": "M0-05 冷备恢复批次", "totalQuantity": 6, "initialAvailable": 4,
    }, "m0-owner-a", (201,))
    cards, qsos = [], []
    for index in range(3):
        qso = client.call("POST", base + "/qsos", {
            "requestId": key(), "stationCallsign": "TEST-M005/P", "call": "TEST-DX/P",
            "qsoDate": "2026-10-18", "timeOn": "03:21" if index < 2 else "03:21:07",
            "mode": "SSB", "band": "20m", "freq": "14.250000000000000001",
            "myCity": "北京·恢复验证", "myGridsquare": None, "qth": None,
            "address": "恢复测试邮寄地址（非通联地点）", "gridsquare": None,
        }, "m0-owner-a", (201,))
        qsos.append(qso)
        card = client.call("POST", base + "/cards", {
            "requestId": key(), "batchId": batch["batchId"], "qsoIds": [qso["qsoId"]],
        }, "m0-owner-a", (201,))
        if index:
            action = "soft-delete" if index == 1 else "release"
            card = client.call("POST", base + "/cards/" + card["cardId"] + "/" + action,
                               {"version": card["version"]}, "m0-owner-a")
        cards.append(card)
    config_name = "qsl-m0-recovery-" + key()
    config = client.call("POST", "/api/v1alpha1/configmaps", {
        "apiVersion": "v1alpha1", "kind": "ConfigMap", "metadata": {"name": config_name},
        "data": {"purpose": "M0-05 独立恢复实验配置；不是产品卡片图片字段",
                 "attachmentName": attachment_name, "attachmentPath": path,
                 "callsignId": own["callsignId"]},
    }, statuses=(200, 201))
    result = {"createdAt": datetime.now(timezone.utc).isoformat(), "instances": instances,
              "design": design, "batchId": batch["batchId"], "cards": cards, "qsos": qsos,
              "configName": config["metadata"]["name"], "attachmentName": attachment_name,
              "attachmentContent": content}
    write_json(FIXTURE, result)
    print("PASS: independent same-name instances, three card states and local attachment reference created")


def identity(client, name):
    value = client.call("GET", CONSOLE + "/users/-", user=name)
    user = value["user"]
    return {"name": user["metadata"]["name"],
            "displayName": user["spec"].get("displayName"), "email": user["spec"].get("email"),
            "roles": sorted(role["metadata"]["name"] for role in value["roles"])}


def authorization(client):
    roles = [{"name": value["metadata"]["name"], "annotations": value["metadata"].get("annotations"),
              "rules": value.get("rules")} for value in client.all("/api/v1alpha1/roles")]
    bindings = [{"name": value["metadata"]["name"], "roleRef": value["roleRef"],
                 "subjects": value["subjects"]} for value in client.all("/api/v1alpha1/rolebindings")]
    return {"roles": roles, "bindings": bindings}


def selected_cards(state, saved):
    cards = {(card["callsignId"], card["cardId"]) for card in saved["cards"]}
    for card in state["cardPersistence"]["cards"]:
        cards.add((card["callsignId"], card["cardId"]))
    card = state["auditPersistence"]["card"]
    cards.add((card["callsignId"], card["cardId"]))
    pending = state["auditPendingFixture"]
    cards.add((pending["callsignId"], pending["cardId"]))
    return sorted(cards)


def snapshot(client):
    assert client.base == BASE
    saved = json.loads(FIXTURE.read_text(encoding="utf-8"))
    assert "auditPendingFixture" in client.state, "prepare a durable pending-audit fixture before cold backup"
    cards, batches = {}, {}
    for callsign_id, card_id in selected_cards(client.state, saved):
        base = API + "/instances/" + callsign_id
        view = client.call("GET", base + "/cards/" + card_id)
        summary = client.call("GET", base + "/cards/" + card_id + "/status")
        cards[card_id] = {"view": view, "summary": summary}
        batches[view["batchId"]] = client.call("GET", base + "/cardbatches/" + view["batchId"])
    own_batch = batches[saved["batchId"]]
    assert (own_batch["occupied"], own_batch["available"]) == (2, 2), "soft-deleted card must still occupy one blank"
    pending = client.state["auditPendingFixture"]
    assert cards[pending["cardId"]]["view"]["auditPending"], "pending audit was consumed before backup"
    accounts = {name: identity(client, name) for name in ("admin", "m0-owner-a", "m0-owner-b", "m0-outsider")}
    plugin = client.call("GET", "/apis/plugin.halo.run/v1alpha1/plugins/qsl-management")
    assert plugin["status"]["phase"] == "STARTED"
    for namespace in ("qslauditprobe", "qslprobe"):
        client.call("GET", f"/apis/console.api.{namespace}.halo.run/v1alpha1/result", statuses=(404,))
    attachment = client.call("GET", ATTACHMENTS + "/" + saved["attachmentName"])
    result = {"capturedAt": datetime.now(timezone.utc).isoformat(), "source": BASE,
              "fixture": saved, "pending": pending, "cards": cards, "batches": batches,
              "identities": accounts, "authorization": authorization(client),
              "pluginVersion": plugin["spec"]["version"],
              "configuration": client.call("GET", "/api/v1alpha1/configmaps/" + saved["configName"]),
              "storagePolicy": client.call("GET", "/apis/storage.halo.run/v1alpha1/policies/default-policy"),
              "storageConfiguration": client.call("GET", "/api/v1alpha1/configmaps/default-policy-config"),
              "attachment": attachment, "attachmentContent": client.attachment_content(attachment_path(attachment)),
              # Card content reads above append audit events. Capture daily documents LAST.
              "objects": {resource: client.all(STORE + "/" + resource) for resource in RESOURCES}}
    assert result["attachmentContent"] == saved["attachmentContent"]
    write_json(SNAPSHOT, result)
    print("PASS: exact source objects, selected complete cards, inventory and daily audits captured before cold backup")


def events_from_days(days):
    events = {}
    for day in days:
        for event in day["spec"]["entries"]:
            assert event["id"] not in events, "duplicate event ID across days"
            events[event["id"]] = event
    return events


def restored_snapshot():
    pointer = json.loads((ROOT / ".dev/m0-recovery-run.json").read_text(encoding="utf-8"))
    directory = Path(pointer["directory"]).resolve()
    if (pointer["stage"] != "restored" or pointer["base"] != RESTORE
            or directory.parent != (ROOT / ".dev/recovery").resolve()
            or directory.name != pointer["runId"]):
        raise ValueError("Verification requires the restored run directly inside this workspace's .dev/recovery")
    manifest = json.loads((directory / "manifest.json").read_text(encoding="utf-8"))
    if manifest["runId"] != pointer["runId"] or manifest["source"]["base"] != BASE:
        raise ValueError("Restored run and backup manifest do not identify the same source and run")
    path = (directory / "snapshot.json").resolve()
    if path.parent != directory:
        raise ValueError("Recovery snapshot must remain inside the recorded run directory")
    content = path.read_bytes()
    checksum = hashlib.sha256(content).hexdigest()
    if checksum != manifest["snapshotSha256"]:
        raise ValueError("Recovery snapshot checksum differs from the cold backup manifest")
    expected = json.loads(content.decode("utf-8"))
    if expected["source"] != BASE:
        raise ValueError("Recovery snapshot is not from the isolated M0 source")
    return expected, pointer["runId"], checksum


def verify(client):
    assert client.base == RESTORE
    expected, run_id, snapshot_sha256 = restored_snapshot()
    checks = []

    def check(condition, label):
        assert condition, label
        checks.append(label)
        print("PASS:", label, flush=True)

    # Before the first complete Card read or retry, compare original daily documents byte-for-value.
    for resource, objects in expected["objects"].items():
        actual = client.all(STORE + "/" + resource)
        check(actual == objects, "exact original " + resource + " objects, IDs and versions restored")
    accounts = {name: identity(client, name) for name in expected["identities"]}
    check(accounts == expected["identities"] and authorization(client) == expected["authorization"],
          "existing account login, role definitions and role bindings restored")
    plugin = client.call("GET", "/apis/plugin.halo.run/v1alpha1/plugins/qsl-management")
    check(plugin["spec"]["version"] == expected["pluginVersion"] and plugin["status"]["phase"] == "STARTED",
          "same normal plugin version starts in restored Halo")
    for namespace in ("qslauditprobe", "qslprobe"):
        client.call("GET", f"/apis/console.api.{namespace}.halo.run/v1alpha1/result", statuses=(404,))
    saved = expected["fixture"]
    config = client.call("GET", "/api/v1alpha1/configmaps/" + saved["configName"])
    attachment = client.call("GET", ATTACHMENTS + "/" + saved["attachmentName"])
    check(config == expected["configuration"] and attachment == expected["attachment"],
          "native fixture configuration, attachment metadata and stored reference restored exactly")
    check(client.call("GET", "/apis/storage.halo.run/v1alpha1/policies/default-policy") == expected["storagePolicy"]
          and client.call("GET", "/api/v1alpha1/configmaps/default-policy-config") == expected["storageConfiguration"],
          "native local storage policy and directory configuration restored exactly")
    check(client.attachment_content(config["data"]["attachmentPath"]) == expected["attachmentContent"],
          "local attachment retains stable path, byte length and SHA-256")
    for card_id, values in expected["cards"].items():
        view = values["view"]
        base = API + "/instances/" + view["callsignId"]
        check(client.call("GET", base + "/cards/" + card_id + "/status") == values["summary"]
              and client.call("GET", base + "/cards/" + card_id) == view,
              "complete card, independent QSO snapshots, actors, time and pending restored: " + card_id)
    for batch_id, batch in expected["batches"].items():
        actual = client.call("GET", API + "/instances/" + batch["callsignId"] + "/cardbatches/" + batch_id)
        check(actual == batch, "derived inventory rebuilt from restored cards: " + batch_id)
    before_events = events_from_days(expected["objects"]["dailyaudits"])
    after_events = events_from_days(client.all(STORE + "/dailyaudits"))
    added = {event_id: value for event_id, value in after_events.items() if event_id not in before_events}
    check(all(after_events.get(event_id) == value for event_id, value in before_events.items())
          and len(added) == len(expected["cards"])
          and all(event["action"] == "READ_CONTENT" for event in added.values()),
          "restored audit remains unchanged except one new important-read event per verified complete card")

    own, same_owner, other_owner = saved["instances"]
    base = API + "/instances/" + own["callsignId"]
    deleted = saved["cards"][1]
    for instance in saved["instances"]:
        user = "m0-owner-b" if instance == other_owner else "m0-owner-a"
        check(client.call("GET", API + "/instances/" + instance["callsignId"], user=user) == instance,
              "same-name instance retains owner and stable default activity: " + instance["callsignId"])
    visible = client.call("GET", base + "/cards", user="m0-owner-a")
    check(visible["total"] == 2 and deleted["cardId"] not in [item["cardId"] for item in visible["items"]],
          "soft-deleted unreleased card remains hidden while occupying stock")
    client.call("POST", base + "/cards", {"requestId": key(), "batchId": saved["batchId"],
                "qsoIds": [saved["qsos"][1]["qsoId"]]}, "m0-owner-a", (409,))
    check(True, "restored unique QSO occupancy rejects a new card for the soft-deleted unreleased card")
    for user in (None, "m0-outsider", "m0-owner-b"):
        for path in (base, base + "/cards", base + "/audit-pending", base + "/cards/" + deleted["cardId"]):
            client.call("GET", path, user=user, statuses=(401, 403))
    client.call("GET", API + "/instances/" + same_owner["callsignId"] + "/cards/" + deleted["cardId"],
                user="m0-owner-a", statuses=(404,))
    for user in (None, "m0-outsider", "m0-owner-a", "m0-owner-b", "admin"):
        client.call("GET", STORE + "/cards/" + deleted["cardId"], user=user, statuses=(401, 403))
        client.call("PUT", STORE + "/cards/" + deleted["cardId"], {}, user, (401, 403))
    check(True, "restored controlled APIs enforce account and instance boundaries; raw card reads and writes stay blocked")

    pending = expected["pending"]
    pending_base = API + "/instances/" + pending["callsignId"]
    item = pending_base + "/cards/" + pending["cardId"]
    old_summary = expected["cards"][pending["cardId"]]["summary"]
    pending_list = client.call("GET", pending_base + "/audit-pending")
    check(pending_list["items"] == [old_summary] and pending_list["total"] == 1,
          "durable audit pending item is discoverable after volume recovery")
    repaired = client.call("POST", item + "/retry-audit")
    repeat = client.call("POST", item + "/retry-audit")
    fields = lambda value: {k: v for k, v in value.items() if k not in ("version", "auditPending")}
    check(repaired == repeat and not repaired["auditPending"] and repaired["version"] > old_summary["version"]
          and fields(repaired) == fields(old_summary), "audit retry acknowledges once without changing original business values")
    events = events_from_days(client.all(STORE + "/dailyaudits"))
    event = events[pending["eventId"]]
    check(event["action"] == "CREATE" and event["actor"] == pending["createdBy"]
          and event["occurredAt"] == pending["createdAt"]
          and len(events) == len(after_events) + 1
          and all(events.get(event_id) == value for event_id, value in after_events.items())
          and client.call("GET", pending_base + "/audit-pending")["total"] == 0,
          "pending audit recovers the original event ID, actor and occurrence time exactly once")
    write_json(RESULT, {"checkedAt": datetime.now(timezone.utc).isoformat(), "source": BASE,
                       "runId": run_id, "snapshotSha256": snapshot_sha256,
                       "restore": RESTORE, "pluginVersion": expected["pluginVersion"], "passed": checks,
                       "objectCounts": {name: len(values) for name, values in expected["objects"].items()},
                       "completeCardCount": len(expected["cards"]), "batchCount": len(expected["batches"]),
                       "auditEventsBeforeReads": len(before_events), "newReadEvents": len(added),
                       "attachment": expected["attachmentContent"], "pendingEventId": pending["eventId"],
                       "probeEndpointStatus": 404})


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=("fixture", "snapshot", "verify"))
    parser.add_argument("--attachment-name")
    args = parser.parse_args()
    state = json.loads(STATE.read_text(encoding="utf-8"))
    assert state["base"] == BASE
    client = Client(RESTORE if args.command == "verify" else BASE, state)
    if args.command == "fixture":
        fixture(client, args.attachment_name)
    elif args.command == "snapshot":
        snapshot(client)
    else:
        verify(client)


if __name__ == "__main__":
    main()
