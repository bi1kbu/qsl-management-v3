"""M2-03 HTTP checks on isolated Halo 8091; private fixtures stay in .dev."""

import argparse
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
import json
import secrets
from urllib.parse import urlencode
import uuid

from m0_smoke import API, BASE, CONSOLE, ROOT, STATE, request
from m1_01_smoke import write_json
from m1_05_smoke import make_stock


FIXTURE = ROOT / ".dev/m2-03-fixture.json"
CHECKS = []
FIELDS = ("qsoDate timeOn stationCallsign call mode band freq myCity myGridsquare qth address "
          "gridsquare callSubject myRig myAntenna myFeedline txPwr rig antenna feedline rxPwr").split()


def call(method, path, body=None, user=None, statuses=(200,), label="HTTP"):
    status, value = request(method, path, body, user)
    assert status in statuses, f"{label}: expected {statuses}, got {status}"
    CHECKS.append({"check": label, "status": status})
    return value


def check(value, label):
    assert value, label
    CHECKS.append({"check": label, "passed": True})
    print("PASS:", label, flush=True)


def key():
    return str(uuid.uuid4())


def setup(admin):
    suffix = uuid.uuid4().hex[:8]
    users = {}
    for name, roles in (("owner", ["qsl-management-callsign-admin"]),
                        ("operator", ["qsl-management-operator"]), ("viewer", [])):
        user = {"name": "m203-" + name + "-" + suffix, "password": "M203!" + secrets.token_hex(16)}
        users[name] = user
        write_json(FIXTURE, {"base": BASE, "suffix": suffix, "users": users})
        call("POST", CONSOLE + "/users", {
            **user, "displayName": user["name"], "email": user["name"] + "@example.invalid", "roles": roles,
        }, admin, (200, 201), "create synthetic " + name)
    instance = call("POST", API + "/instances", {"requestId": key(), "callsign": "BI1M203"},
                    users["owner"], (201,))
    fixture = {"base": BASE, "suffix": suffix, "users": users, "instanceId": instance["callsignId"]}
    write_json(FIXTURE, fixture)
    check(True, "dedicated accounts and instance prepared")


def profile(subject, actor):
    return call("GET", API + "/shared-profiles/lookup?" + urlencode({"subject": subject}), user=actor)


def candidates(value, field):
    return [item for item in value["candidates"] if item["field"] == field and not item["deleted"]]


def suggestions(subject, field, actor):
    return call("GET", API + "/reference-suggestions?" + urlencode({"call": subject, "field": field}), user=actor)


def qso_input(subject, **changes):
    return {
        "requestId": key(), "qsoDate": "2026-10-20", "timeOn": "12:34:56",
        "stationCallsign": "BI1M203/P", "call": subject + "/P", "mode": "SSB", "band": "20m",
        "myCity": "我方测试地点", "qth": "原测试地点", "address": "仅一行原始通信地址",
        "gridsquare": "OM89", "rxPwr": "0", **changes,
    }


def edit_command(qso, **changes):
    return {**{field: qso[field] for field in FIELDS}, "version": qso["version"], **changes}


def snapshot(fixture, admin):
    base = API + "/instances/" + fixture["instanceId"]
    return {
        "qso": call("GET", base + "/qsos/" + fixture["qsoId"], user=admin),
        "card": call("GET", base + "/cards/" + fixture["cardId"], user=admin),
        "old": profile(fixture["subject"], admin),
        "new": profile(fixture["newSubject"], admin),
        "model": call("GET", API + "/equipment-models/" + fixture["modelId"], user=admin),
    }


def smoke(admin):
    f = json.loads(FIXTURE.read_text(encoding="utf-8"))
    owner, operator, viewer = [f["users"][name] for name in ("owner", "operator", "viewer")]
    base = API + "/instances/" + f["instanceId"]
    subject, new_subject = "BG4" + f["suffix"].upper(), "BH4" + f["suffix"].upper()
    model_name, unknown = "Formal " + f["suffix"], "Unlisted " + f["suffix"]
    model_input = {"requestId": key(), "category": "RIG", "brand": "M203",
                   "model": model_name, "aliases": ["Alias " + f["suffix"]], "ratedPower": "100"}
    model = call("POST", API + "/equipment-models", model_input, operator, (201,))
    model_path = API + "/equipment-models/" + model["id"]
    call("GET", base, user=operator, statuses=(403,), label="shared operator has no private instance access")
    for actor in (operator, viewer):
        call("GET", "/apis/qsl-management-v3.bi1kbu.com/v1alpha1/sharedprofiles", user=actor, statuses=(403,),
             label="generic Extension access denied")
    for actor in (viewer, None):
        call("GET", API + "/shared-profiles", user=actor, statuses=(401, 403),
             label="viewer and anonymous shared reads denied")
        call("POST", API + "/equipment-models", {}, actor, (401, 403),
             "viewer and anonymous shared writes denied")
    call("GET", API + "/shared-profiles/lookup", user=operator, statuses=(400,), label="lookup requires subject")
    call("POST", model_path + "/state", {"version": model["version"]}, operator, (400,),
         "missing boolean does not silently restore")
    call("POST", API + "/equipment-models", {**model_input, "requestId": key()}, operator, (409,),
         "formal names and aliases unique")
    query = urlencode({"scope": "models", "field": "RIG", "call": "JA1/BG4ABC/P", "subject": "WRONG"})
    call("GET", API + "/reference-suggestions?" + query, user=operator,
         label="own equipment search independent of counterpart subject")

    command = qso_input(subject, rig="Alias " + f["suffix"], myRig=unknown, txPwr="25.50")
    qso = call("POST", base + "/qsos", command, owner, (201,))
    check(not qso["referencePending"] and qso["callSubject"] == subject
          and qso["txPwr"] == "25.5" and qso["rxPwr"] == "0", "subject, exact watts and reference completion")
    before = profile(subject, operator)
    check(qso["contactProfileId"] == before["id"] and len(candidates(before, "RIG")) == 1
          and candidates(before, "RIG")[0]["modelId"] == model["id"], "formal counterpart enters used profile")
    check(before["addresses"] == [] and not before["defaultAddressId"],
          "QSO ADDRESS does not invent complete contact")
    serialized = json.dumps(before)
    check(qso["qsoId"] not in serialized and f["instanceId"] not in serialized,
          "shared profile excludes private QSO and instance identifiers")
    check(len(suggestions(subject, "RIG", operator)["items"]) == 1,
          "formal and used suggestions deduplicated")
    design, batch = make_stock(base, owner, "M203")
    card = call("POST", base + "/cards", {"requestId": key(), "batchId": batch["batchId"],
                                       "qsoIds": [qso["qsoId"]]}, owner, (201,))
    card_before = call("GET", base + "/cards/" + card["cardId"], user=owner)
    qso = call("PUT", base + "/qsos/" + qso["qsoId"], edit_command(
        qso, call=new_subject + "/P", callSubject=new_subject, qth="正确测试地点"), owner)
    check(qso["contactProfileId"] != before["id"] and profile(subject, operator) == before,
          "subject correction links correct profile and keeps old candidates")
    check(call("GET", base + "/cards/" + card["cardId"], user=owner) == card_before,
          "QSO correction never changes card snapshot")
    check(call("POST", base + "/qsos", command, owner, (201,)) == qso,
          "original create replay returns current corrected QSO")
    call("PUT", base + "/qsos/" + qso["qsoId"], edit_command(qso, call="JA1/BG4ABC/P", callSubject=None),
         owner, (400,), "complex callsign requires explicit subject")
    check(profile(new_subject, operator)["subject"] == new_subject, "exact lookup follows new subject")

    unknown_subject = "BD4" + f["suffix"].upper()
    unknown_qso = call("POST", base + "/qsos", qso_input(unknown_subject, rig=unknown), owner, (201,))
    check(not candidates(profile(unknown_subject, operator), "RIG"), "unknown counterpart never enters used")
    proposals = call("GET", API + "/equipment-proposals?" + urlencode({"query": unknown}), user=operator)["items"]
    check(len(proposals) == 1, "same unknown name from either side creates one proposal")
    proposal = proposals[0]
    adopted = call("POST", API + "/equipment-proposals/" + proposal["id"] + "/adopt", {
        "version": proposal["version"], "category": proposal["category"],
        "brand": "M203", "model": "Adopted " + f["suffix"], "aliases": [],
    }, operator)
    check(not candidates(profile(unknown_subject, operator), "RIG"), "adoption does not backfill used")
    unknown_qso = call("PUT", base + "/qsos/" + unknown_qso["qsoId"], edit_command(
        unknown_qso, rig=unknown.lower().replace(" ", "  "), qth="更正地点"), owner)
    check(not candidates(profile(unknown_subject, operator), "RIG"),
          "old unknown remains frozen across unrelated edit and whitespace changes")
    call("POST", base + "/qsos", qso_input(unknown_subject, rig=unknown), owner, (201,))
    check(candidates(profile(unknown_subject, operator), "RIG")[0]["modelId"] == adopted["id"],
          "later new QSO can accumulate adopted official model")

    p = profile(new_subject, operator)
    path = API + "/shared-profiles/" + p["id"]
    rig = candidates(p, "RIG")[0]
    p = call("POST", path + "/candidates/" + rig["id"] + "/state",
             {"version": p["version"], "deleted": True}, operator)
    call("POST", base + "/qsos", qso_input(new_subject, rig="Alias " + f["suffix"]), owner, (201,))
    check(not candidates(profile(new_subject, operator), "RIG"), "automatic contribution never restores deleted used item")
    p = profile(new_subject, operator)
    p = call("POST", path + "/candidates/" + rig["id"] + "/state",
             {"version": p["version"], "deleted": False}, operator)
    check(candidates(p, "RIG")[0]["id"] == rig["id"], "manual restore preserves candidate identity")
    for address in ("第一组完整地址", "第二组完整地址"):
        p = call("POST", path + "/addresses", {"version": p["version"], "recipient": "测试收件人",
                                             "country": "中国", "addressLine1": "北京市", "addressLine2": address}, operator)
    addresses = p["addresses"]
    p = call("PUT", path + "/default-address", {"version": p["version"], "addressId": addresses[0]["id"]}, operator)
    stale = p["version"]
    with ThreadPoolExecutor(max_workers=2) as executor:
        statuses = list(executor.map(lambda item: request("PUT", path + "/default-address",
                        {"version": stale, "addressId": item}, operator)[0], [addresses[1]["id"], None]))
    check(sorted(statuses) == [200, 409], "concurrent default updates use real object version")
    p = profile(new_subject, operator)
    p = call("PUT", path + "/default-address", {"version": p["version"], "addressId": addresses[0]["id"]}, operator)
    p = call("POST", path + "/addresses/" + addresses[0]["id"] + "/state",
             {"version": p["version"], "deleted": True}, operator)
    check(p["defaultAddressId"] is None, "deleting default never silently chooses another")
    p = call("POST", path + "/addresses/" + addresses[0]["id"] + "/state",
             {"version": p["version"], "deleted": False}, operator)
    check(p["defaultAddressId"] is None, "restoring address does not restore default")
    p = call("POST", path + "/state", {"version": p["version"], "deleted": True}, operator)
    new = call("POST", base + "/qsos", qso_input(new_subject, qth="软删期间不补入"), owner, (201,))
    check(new["referenceWarnings"] and profile(new_subject, operator) == p,
          "deleted profile stays deleted and QSO exposes warning")
    p = call("POST", path + "/state", {"version": p["version"], "deleted": False}, operator)
    check(not any(item["value"] == "软删期间不补入" for item in p["candidates"]),
          "manual profile restore does not retroactively supplement")
    # Preserve synthetic data for browser review and actual ordinary-package restart.
    f.update(subject=subject, newSubject=new_subject, qsoId=qso["qsoId"], cardId=card["cardId"],
             modelId=model["id"], profileId=p["id"], designId=design["cardDesignId"], batchId=batch["batchId"])
    f["snapshot"] = snapshot(f, admin)
    write_json(FIXTURE, f)


def restart(admin):
    f = json.loads(FIXTURE.read_text(encoding="utf-8"))
    check(snapshot(f, admin) == f["snapshot"], "ordinary package restart preserves all shared and private snapshots")
    for group in ("qslprobe", "qslauditprobe", "qslstockprobe", "qslqsoprobe", "qslproductionprobe",
                  "qslparcelprobe", "qslreturnprobe", "qslgrantprobe", "qslgovernanceprobe", "qslreferenceprobe"):
        call("GET", "/apis/console.api." + group + ".halo.run/v1alpha1/result", user=admin,
             statuses=(404,), label="ordinary package excludes " + group)
    old = json.loads((ROOT / ".dev/m2-02-fixture.json").read_text(encoding="utf-8"))
    base = API + "/instances/" + old["instanceId"]
    old_qso = call("GET", base + "/qsos/" + old["qsoId"], user=admin)
    check(all(old_qso[field] == value for field, value in old["snapshot"]["qso"].items()),
          "pre-M2-03 QSO retains all existing fields")
    check(all(old_qso[field] is None for field in
              ("callSubject", "myRig", "myAntenna", "myFeedline", "txPwr", "rig", "antenna",
               "feedline", "rxPwr", "contactProfileId")),
          "passive reads do not invent legacy subject or equipment")
    check(call("GET", base + "/parcels/" + old["parcelId"], user=admin) == old["snapshot"]["parcel"],
          "legacy parcel and dispatch facts unchanged")
    check(call("GET", base + "/cards/" + old["cardId"] + "/status", user=admin) == old["snapshot"]["card"],
          "legacy card state unchanged")
    check(call("POST", "/apis/api.qsl.halo.run/v1alpha1/receipt/view", old["receipt"]) == old["snapshot"]["receipt"],
          "original receipt link and confirmed result unchanged")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("mode", choices=("setup", "smoke", "restart"))
    args = parser.parse_args()
    state = json.loads(STATE.read_text(encoding="utf-8"))
    try:
        globals()[args.mode](state["admin"])
    finally:
        write_json(ROOT / (".dev/m2-03-" + args.mode + ".json"), {
            "base": BASE, "recordedAt": datetime.now(timezone.utc).isoformat(), "checks": CHECKS,
        })
