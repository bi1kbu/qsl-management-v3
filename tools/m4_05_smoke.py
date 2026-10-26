"""M4-05 isolated multi-QSO integration; smoke once, readback after a real restart.

Usage: python tools/m4_05_smoke.py smoke --run <new-lowercase-tag>
       python tools/m4_05_smoke.py readback --run <same-tag>
Only BI1M405 and its own uploaded attachments are written. Private snapshots,
original image bytes, import/export contents and failures stay in ignored .dev.
Existing fixtures, including incomplete runs, are never resumed or overwritten.
"""

import argparse
import base64
from datetime import datetime, timezone
import json
import re
import sys
import time
import uuid
from urllib.parse import urlencode, urlsplit
import urllib.request
from xml.etree import ElementTree

from m0_smoke import API, BASE, ROOT, STATE, request
from m1_01_smoke import object_events, write_json
from m1_02_smoke import png_fixture, upload_fixture
from m3_03_smoke import EDIT_FIELDS, adi, multipart


SOURCE = ROOT / ".dev/m2-03-fixture.json"
EVIDENCE = ROOT / "docs/delivery/evidence"
STORAGE = "/apis/storage.halo.run/v1alpha1/attachments/"
CHECKS = []
SAVED = None
FIXTURE = None
MODE = None
STEP = "load isolated credentials"


def read(path):
    return json.loads(path.read_text(encoding="utf-8"))


def save():
    write_json(FIXTURE, SAVED)


def check(condition, label):
    CHECKS.append({"check": label, "status": "pass" if condition else "fail",
                   "passed": bool(condition)})
    assert condition, label
    print("PASS:", label, flush=True)


def base():
    return API + "/instances/" + SAVED["instance"]["callsignId"]


def path(kind, object_id=None):
    target = base() + "/" + kind
    return target if object_id is None else target + "/" + str(object_id)


def call(method, target, body=None, user=None, statuses=(200,), label="M4-05 HTTP",
         content_type="application/json"):
    if method != "GET":
        assert MODE == "smoke", "readback permits GET requests only"
        own = SAVED.get("instance") and target.startswith(base() + "/")
        creating = (method == "POST" and target == API + "/instances" and body
                    and body.get("callsign") == "BI1M405" and "instance" not in SAVED)
        attachment = (method == "DELETE" and target.startswith(STORAGE)
                      and target[len(STORAGE):] in SAVED["attachments"])
        assert own or creating or attachment, "write outside dedicated fixture refused"
    status, value = request(method, target, body, user=user, content_type=content_type)
    CHECKS.append({"check": label, "status": status, "passed": status in statuses})
    if status not in statuses:
        if MODE == "smoke":
            SAVED["httpFailure"] = {"step": STEP, "label": label, "status": status,
                                    "response": value}
            save()
        raise AssertionError(f"{label}: expected {statuses}, got {status}")
    return value


def create(owner, kind, **body):
    return call("POST", path(kind), {"requestId": str(uuid.uuid4()), **body}, owner,
                (201,), "create isolated " + kind)


def get(owner, kind, object_id):
    return call("GET", path(kind, object_id), user=owner, label="read " + kind)


def stock(owner, available):
    value = get(owner, "cardbatches", SAVED["batchId"])
    check((value["totalQuantity"], value["initialAvailable"], value["available"],
           value["occupied"], value["anomaly"]) == (200, 180, available, 180 - available, False),
          "derived stock is 200 total, 180 initial, " + str(available) + " available")
    return value


def wait_task(owner, target):
    deadline = time.monotonic() + 90
    while time.monotonic() < deadline:
        value = call("GET", target, user=owner, label="poll durable task")
        if value["state"] == "COMPLETED":
            return value
        assert value["state"] not in ("PAUSED", "DRAFT"), "task stopped before completion"
        time.sleep(0.5)
    raise AssertionError("task did not finish within 90 seconds")


def image_bytes(image):
    parsed = urlsplit(image["url"])
    assert parsed.hostname in (None, "localhost", "127.0.0.1")
    assert parsed.port in (None, 8091) and parsed.path.startswith("/upload/")
    with urllib.request.urlopen(BASE + parsed.path, timeout=30) as response:
        assert response.status == 200
        return response.read()


def freeze(owner):
    result = {"cards": {cid: get(owner, "cards", cid) for cid in SAVED["cardIds"]},
              "qsos": {qid: get(owner, "qsos", qid) for qid in SAVED["qsoIds"]},
              "batch": get(owner, "cardbatches", SAVED["batchId"]),
              "design": get(owner, "carddesigns", SAVED["designId"]), "tasks": {}}
    for target in SAVED["taskTargets"]:
        result["tasks"][target] = call("GET", target, user=owner, label="freeze task or result")
    for qid in SAVED.get("integrationQsoIds", []):
        target = path("qsos", qid) + "/sources"
        result["tasks"][target] = call("GET", target, user=owner, label="freeze source provenance")
    return result


def stable_card(owner, expected, inventory, label):
    actual = get(owner, "cards", expected["cardId"])
    check(actual == expected and actual["qsoSnapshots"][0] != actual["qsoSnapshots"][1],
          label + " preserves all Card fields and both independent snapshots")
    check(get(owner, "cardbatches", SAVED["batchId"]) == inventory,
          label + " preserves the complete derived inventory response")


def smoke(owner, operator, admin, foreign_id):
    global STEP
    STEP = "create independent BI1M405 fixture"
    SAVED["instance"] = call("POST", API + "/instances",
        {"requestId": str(uuid.uuid4()), "callsign": "BI1M405"}, owner, (201,),
        "create independent BI1M405 instance")
    save()
    check(SAVED["instance"]["callsignId"] != foreign_id, "instance is distinct from earlier fixtures")
    for color in ((20, 80, 150), (170, 70, 30)):
        assert MODE == "smoke", "uploads require smoke mode"
        raw = png_fixture(*color)
        attachment = upload_fixture(owner, raw, "image/png", "png")
        SAVED["attachments"][attachment["metadata"]["name"]] = {
            "url": attachment["status"]["permalink"], "bytes": base64.b64encode(raw).decode("ascii")}
        save()
    image_a, image_b = list(SAVED["attachments"])
    design = create(owner, "carddesigns", name="M405 integration", purpose="QSL",
                    qsoCapacity=2, enabled=True, designVersion="A", imageAttachmentName=image_a)
    SAVED["designId"] = design["cardDesignId"]
    batch = create(owner, "cardbatches", cardDesignId=SAVED["designId"], name="M405 stock",
                   totalQuantity=200, initialAvailable=180, enabled=True)
    SAVED["batchId"] = batch["batchId"]
    save()
    stock(owner, 180)
    for index in range(40):
        qso = create(owner, "qsos", activityId=SAVED["instance"]["defaultActivity"]["activityId"],
                     qsoDate="2026-10-26", timeOn=f"09:{index:02}", stationCallsign="BI1M405",
                     call="BG4M405", mode="SSB", band="20m", freq="14.250",
                     myCity="M405 city", qth="M405 site", details={"comment": "M405 source"})
        SAVED["qsoIds"].append(qso["qsoId"])
        save()
    STEP = "preview and build twenty two-QSO cards"
    command = {"requestId": str(uuid.uuid4()), "batchId": SAVED["batchId"],
               "scope": "SELECTED", "qsoIds": SAVED["qsoIds"]}
    planned = call("POST", path("card-builds"), command, owner, label="preview forty-QSO build")
    target = path("card-builds", planned["id"])
    SAVED["buildTarget"] = target
    SAVED["taskTargets"].extend([target, target + "/items?page=1&size=100"])
    save()
    check(planned["totalQsos"] == 40 and planned["totalCards"] == 20,
          "forty same-pair QSOs plan twenty physical cards at capacity two")
    preview = call("GET", target + "/items?page=1&size=100", user=owner, label="read build preview items")
    check(preview["total"] == 20 and all(row["state"] == "READY" and len(row["qsos"]) == 2
          for row in preview["items"]), "preview has exactly twenty ready two-QSO cards")
    check(call("POST", path("card-builds"), command, owner,
               label="retry unchanged build request")["id"] == planned["id"],
          "duplicate build request preserves one task")
    stock(owner, 180)
    confirm = {"version": planned["version"], "designVersion": design["version"],
               "batchVersion": batch["version"]}
    call("POST", target + "/confirm", confirm, owner, label="confirm twenty-card build")
    done = wait_task(owner, target)
    rows = call("GET", target + "/items?page=1&size=100", user=owner, label="read completed build results")
    SAVED["cardIds"] = [row["cardId"] for row in rows["items"]]
    save()
    check(done["counts"].get("CREATED") == 20 and len(set(SAVED["cardIds"])) == 20
          and all(row["state"] == "CREATED" and len(row["qsos"]) == 2 for row in rows["items"]),
          "completed task records twenty unique cards and forty assigned QSOs")
    call("POST", target + "/confirm", confirm, owner, (409,),
         "completed build rejects repeated confirmation without creating more cards")
    check(call("POST", path("card-builds"), command, owner,
               label="retry completed build creation")["id"] == done["id"], "completed build remains idempotent")
    originals = {cid: get(owner, "cards", cid) for cid in SAVED["cardIds"]}
    check(all(len(card["qsoSnapshots"]) == 2 and len(card["currentQsoIds"]) == 2
              and card["image"]["attachmentName"] == image_a for card in originals.values())
          and {qid for card in originals.values() for qid in card["currentQsoIds"]} == set(SAVED["qsoIds"]),
          "every generated Card freezes two source snapshots, associations and image A")
    stock(owner, 160)
    call("POST", path("cards"), {"requestId": str(uuid.uuid4()), "batchId": SAVED["batchId"],
         "qsoIds": originals[SAVED["cardIds"][2]]["currentQsoIds"]}, owner, (409,),
         "occupied QSO rejects another Card request")
    call("GET", path("cards", SAVED["cardIds"][2]), user=operator, statuses=(403,),
         label="unshared operator cannot read integration Card")
    lifecycle(owner, originals)
    STEP = "change design image and verify retained original bytes"
    for attachment_name, version in ((image_b, "B"), (None, "C")):
        current = get(owner, "carddesigns", SAVED["designId"])
        changed = call("PUT", path("carddesigns", SAVED["designId"]), {
            **{key: current[key] for key in ("name", "purpose", "enabled", "qsoCapacity")},
            "version": current["version"], "designVersion": version,
            "imageAttachmentName": attachment_name}, owner, label="replace or clear design image")
        check((changed["image"]["attachmentName"] if changed["image"] else None) == attachment_name,
              "design image replacement or clearing actually persists")
        check(all(get(owner, "cards", cid)["image"] == original["image"]
                  for cid, original in originals.items()), "all twenty old Card image references remain frozen")
    for name, image in SAVED["attachments"].items():
        call("DELETE", STORAGE + name, user=admin, statuses=(403,),
             label="superadmin cannot delete an ever-referenced image")
        check(image_bytes(image) == base64.b64decode(image["bytes"]),
              "ever-referenced image retains its original bytes after design changes")
    integration(owner, SAVED["cardIds"][2])
    STEP = "verify important-read audits and freeze complete fixture"
    audit_checks(owner)
    SAVED["snapshot"] = freeze(owner)
    SAVED["complete"] = True
    save()


def lifecycle(owner, originals):
    global STEP
    STEP = "return soft-deleted multi-QSO cards and release exactly two"
    released_ids = []
    for cid in SAVED["cardIds"][:2]:
        current = originals[cid]
        made = call("POST", path("cards", cid) + "/complete",
                    {"version": current["version"], "method": "HANDWRITTEN"}, owner,
                    label="complete multi-QSO card")
        call("POST", path("cards", cid) + "/release", {"version": made["version"]}, owner,
             (409,), "MADE card cannot release before legal return")
        rework = call("POST", path("cards", cid) + "/return-to-production",
                      {"version": made["version"], "requestId": str(uuid.uuid4())}, owner,
                      label="return made card to REWORK")
        hidden = call("POST", path("cards", cid) + "/soft-delete", {"version": rework["version"]},
                      owner, label="soft delete returned multi-QSO card")
        check(hidden["deleted"] and hidden["stage"] == "REWORK"
              and hidden["currentQsoIds"] == current["currentQsoIds"],
              "return and soft deletion preserve both active associations")
        stock(owner, 160)
    for offset, cid in enumerate(SAVED["cardIds"][:2]):
        current = get(owner, "cards", cid)
        creation = call("POST", path("cards", cid) + "/return-to-creation",
                        {"version": current["version"], "requestId": str(uuid.uuid4())}, owner,
                        label="legally return REWORK to CREATION")
        released = call("POST", path("cards", cid) + "/release", {"version": creation["version"]},
                        owner, label="release one two-QSO physical card")
        check(released["released"] and released["deleted"] and released["currentQsoIds"] == []
              and released["qsoSnapshots"] == originals[cid]["qsoSnapshots"]
              and released["image"] == originals[cid]["image"],
              "release clears every association and preserves content and image")
        check(call("POST", path("cards", cid) + "/release", {"version": creation["version"]},
                   owner, label="retry successful release with original version") == released,
              "release retry returns the same released card")
        released_ids.extend(originals[cid]["currentQsoIds"])
        stock(owner, 161 + offset)
    check(len(set(released_ids)) == 4 and all(get(owner, "cards", cid) == originals[cid]
          for cid in SAVED["cardIds"][2:]), "four associations clear while other eighteen Cards stay identical")


def integration(owner, cid):
    global STEP
    STEP = "edit both source QSOs without changing independent card snapshots"
    original = get(owner, "cards", cid)
    for index, snapshot in enumerate(original["qsoSnapshots"]):
        current = get(owner, "cards", cid)
        body = {key: snapshot.get(key) for key in EDIT_FIELDS + ["details"]}
        body.update(version=current["version"], confirmIncomplete=True, qth="Card face " + str(index))
        call("PUT", path("cards", cid) + "/qsos/" + snapshot["qsoId"], body, owner,
             label="give each card snapshot its own content")
    frozen = get(owner, "cards", cid)
    inventory = stock(owner, 162)
    ids = frozen["currentQsoIds"]
    SAVED["integrationQsoIds"] = ids
    save()
    for index, qid in enumerate(ids):
        before = get(owner, "qsos", qid)
        body = {key: before.get(key) for key in EDIT_FIELDS + ["details"]}
        body.update(version=before["version"], qth="Manual source " + str(index))
        changed = call("PUT", path("qsos", qid), body, owner, label="edit linked source QSO")
        check(changed["qth"] == body["qth"] and changed["qth"] != before["qth"],
              "manual source edit actually changes the intended QSO")
    stable_card(owner, frozen, inventory, "manual source edits")
    merge_sources(owner, ids)
    stable_card(owner, frozen, inventory, "manual import merges")
    STEP = "fill both source QSOs and export ADI and ADX"
    check(all(get(owner, "qsos", qid)["myRig"] is None for qid in ids), "both source rig fields start empty")
    fill = call("POST", path("qso-fills"), {"requestId": str(uuid.uuid4()),
        "scope": {"kind": "SELECTED", "qsoIds": ids}, "fields": {"myRig": "M405 filled rig"},
        "evidence": "M405 synthetic rig evidence", "confirmFrequencyConflict": False}, owner,
        label="preview selected source batch fill")
    target = path("qso-fills", fill["id"])
    SAVED["taskTargets"].extend([target, target + "/items?page=1&size=100"])
    save()
    call("POST", target + "/confirm", {"version": fill["version"]}, owner, label="confirm selected fill")
    wait_task(owner, target)
    check(all(get(owner, "qsos", qid)["myRig"] == "M405 filled rig" for qid in ids),
          "bulk fill actually changes both linked source QSOs")
    stable_card(owner, frozen, inventory, "source bulk fill")
    before_export = {qid: get(owner, "qsos", qid) for qid in ids}
    for fmt in ("ADI", "ADX"):
        body = {"scope": "SELECTED", "qsoIds": ids, "format": fmt, "filters": {"deleted": False},
                "versions": [], "acknowledgeOmissions": True, "corrections": []}
        preview = call("POST", path("exports/preview"), body, owner, label="preview linked sources " + fmt)
        check(preview["canDownload"] and len(preview["rows"]) == 2, "both source QSOs can export " + fmt)
        content = call("POST", path("exports/download"), {**body, "versions": preview["versions"]},
                       owner, label="download linked sources " + fmt)
        SAVED["exports"][fmt] = {"preview": preview, "content": content}
        if fmt == "ADI":
            check(content.isascii() and content.count("<QSL_RCVD:1>Y") == 2
                  and content.count("<QSL_SENT:1>N") == 2, "ADI retains both external N/Y source confirmations")
        else:
            tree = ElementTree.fromstring(content)
            values = [(node.tag.rsplit("}", 1)[-1], node.text) for node in tree.iter()]
            check(values.count(("QSL_RCVD", "Y")) == values.count(("QSL_SENT", "N")) == 2,
                  "ADX retains both external N/Y source confirmations")
        stable_card(owner, frozen, inventory, fmt + " export")
    check({qid: get(owner, "qsos", qid) for qid in ids} == before_export,
          "export preview and download preserve all source QSO fields")
    listing = call("GET", path("cards") + "?page=1&size=100", user=owner, label="read system delivery facts")
    card_row = next(row for row in listing["items"] if row["cardId"] == cid)
    check(card_row["delivery"] == "UNPACKED" and frozen["production"] is None,
          "external confirmation values do not become system delivery or receipt facts")


def merge_sources(owner, ids):
    global STEP
    STEP = "import source records and explicitly merge into both linked QSOs"
    rows = []
    for index, qid in enumerate(ids):
        qso = get(owner, "qsos", qid)
        rows.append([("CALL", qso["call"]), ("STATION_CALLSIGN", qso["stationCallsign"]),
                     ("QSO_DATE", qso["qsoDate"].replace("-", "")),
                     ("TIME_ON", qso["timeOn"].replace(":", "")), ("MODE", qso["mode"]),
                     ("QTH", "Imported source " + str(index)), ("QSL_SENT", "N"), ("QSL_RCVD", "Y")])
    raw = adi(rows)
    SAVED["importOriginal"] = base64.b64encode(raw).decode("ascii")
    payload, content_type = multipart(raw, "m405-sources.adi")
    imported = call("POST", path("imports"), payload, owner, (200, 201),
                    "upload two source merge rows", content_type)
    target = path("imports", imported["id"])
    SAVED["taskTargets"].extend([target, target + "/entries?page=1&size=100"])
    save()
    call("GET", target + "/preview?format=ADI&page=1&size=100", user=owner, label="preview merge source")
    call("POST", target + "/confirm", {"version": imported["version"], "format": "ADI",
         "activityId": None, "sourceLabel": "M405 synthetic source", "acknowledgeMissingIdentity": True,
         "sourceLibrary": None, "sourceIdField": None}, owner, label="confirm source import for manual matching")
    wait_task(owner, target)
    entries = call("GET", target + "/entries?page=1&size=100", user=owner, label="read source review rows")
    check(len(entries["items"]) == 2 and all(row["state"] == "REVIEW" for row in entries["items"]),
          "similar source records require explicit manual merge")
    for index, qid in enumerate(ids):
        entry_target = target + "/entries/" + str(index + 1)
        review = call("GET", entry_target + "/review?" + urlencode({"targetId": qid}), user=owner,
                      label="review explicit source merge target")
        choices = {row["field"]: "INCOMING" for row in review["preview"]["fields"] if row["kind"] == "CONFLICT"}
        result = call("POST", entry_target + "/resolve", {"version": review["version"], "action": "MERGE",
            "targetId": qid, "targetVersion": review["preview"]["qso"]["version"],
            "fieldChoices": choices, "retainedChoices": {}, "confirmFrequencyConflict": False}, owner,
            label="explicitly merge source row into linked QSO")
        check(result["state"] == "MERGED" and result["qsoId"] == qid
              and get(owner, "qsos", qid)["qth"] == "Imported source " + str(index),
              "manual source merge actually changes the selected linked QSO")


def audit_checks(owner):
    SAVED["auditDates"] = sorted(set(SAVED["auditDates"] + [datetime.now(timezone.utc).date().isoformat()]))
    task_id = SAVED["buildTarget"].rsplit("/", 1)[1]
    events = object_events(base(), owner, SAVED["auditDates"], task_id)
    check({"PREVIEW_CARD_BUILD", "READ_CARD_BUILD_PREVIEW", "READ_CARD_BUILD", "READ_CARD_BUILD_ITEMS"}
          <= {event["action"] for event in events}, "build preview, repeated preview, get and items are audited")
    card_events = object_events(base(), owner, SAVED["auditDates"], SAVED["cardIds"][2])
    check(any(event["action"] == "READ_CONTENT" for event in card_events), "full multi-QSO card reads are audited")
    exports = object_events(base(), owner, SAVED["auditDates"], SAVED["instance"]["callsignId"])
    for fmt in ("ADI", "ADX"):
        check(all(any(event["action"] == action and any(change["field"] == "format" and change["after"] == fmt
                  for change in event["changes"]) for event in exports)
                  for action in ("PREVIEW_QSO_EXPORT", "DOWNLOAD_QSO_EXPORT")), fmt + " export preview and download are audited")
    SAVED["audits"] = events + card_events + [event for event in exports if event["resource"] == "QsoExport"]


def main():
    global SAVED, FIXTURE, MODE, STEP
    sys.stdout.reconfigure(encoding="utf-8")
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=("smoke", "readback"))
    parser.add_argument("--run", required=True)
    args = parser.parse_args()
    if not re.fullmatch(r"[a-z0-9-]+", args.run):
        parser.error("--run must contain lowercase letters, digits or hyphens")
    MODE = args.mode
    FIXTURE = ROOT / ".dev" / f"m4-05-{args.run}-fixture.json"
    passed = False
    new_fixture = False
    try:
        state, source = read(STATE), read(SOURCE)
        assert state["base"] == source["base"] == BASE == "http://127.0.0.1:8091"
        owner, operator = (source["users"][key] for key in ("owner", "operator"))
        if MODE == "smoke":
            assert not FIXTURE.exists(), "run fixture already exists; choose a new --run"
            SAVED = {"base": BASE, "run": args.run, "complete": False, "attachments": {},
                     "qsoIds": [], "cardIds": [], "taskTargets": [], "exports": {},
                     "auditDates": [datetime.now(timezone.utc).date().isoformat()]}
            save()
            new_fixture = True
            smoke(owner, operator, state["admin"], source["instanceId"])
        else:
            SAVED = read(FIXTURE)
            assert SAVED["base"] == BASE and SAVED["run"] == args.run and SAVED["complete"]
            STEP = "read back frozen complete business fixture"
            actual = freeze(owner)
            for kind, expected in SAVED["snapshot"].items():
                check(actual[kind] == expected, "frozen " + kind + " survive ordinary-package restart")
            for image in SAVED["attachments"].values():
                check(image_bytes(image) == base64.b64decode(image["bytes"]), "frozen original image bytes survive restart")
            for object_id in {event["objectId"] for event in SAVED["audits"]}:
                current = {event["id"]: event for event in object_events(base(), owner, SAVED["auditDates"], object_id)}
                check(all(current.get(event["id"]) == event for event in SAVED["audits"] if event["objectId"] == object_id),
                      "frozen important-read audit records survive restart")
        passed = True
    except Exception as error:
        CHECKS.append({"check": "unexpected failure in " + STEP, "status": "fail", "passed": False})
        if new_fixture:
            SAVED["failure"] = {"step": STEP, "type": type(error).__name__, "message": str(error)}
            save()
        print("FAIL:", MODE, type(error).__name__, "(details remain in private fixture)", flush=True)
    finally:
        passed = passed and bool(CHECKS) and all(row["passed"] for row in CHECKS)
        EVIDENCE.mkdir(parents=True, exist_ok=True)
        output = EVIDENCE / f"m4-05-http-{MODE}-{args.run}.json"
        if output.exists():
            output = output.with_name(output.stem + "-" + datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%S%fZ") + ".json")
        write_json(output, {"mode": MODE, "run": args.run, "checks": CHECKS, "checkCount": len(CHECKS),
                            "passedCheckCount": sum(row["passed"] for row in CHECKS), "passed": passed})
    if not passed:
        raise SystemExit(1)


if __name__ == "__main__":
    main()
