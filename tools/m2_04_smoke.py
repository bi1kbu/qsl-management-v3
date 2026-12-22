"""M2-04 controlled HTTP checks on existing isolated Halo 8091; never deploys or restarts."""

import argparse
from datetime import datetime, timezone
import json
import sys
from urllib.parse import urlencode
import uuid

from m0_smoke import API, BASE, ROOT, STATE, request
from m1_01_smoke import write_json
from m1_05_smoke import make_stock
from m2_03_smoke import edit_command, qso_input


SOURCE = ROOT / ".dev/m2-03-fixture.json"
FIXTURE = ROOT / ".dev/m2-04-fixture.json"
CHECKS = []


def now():
    return datetime.now(timezone.utc).isoformat()


def read_json(path):
    return json.loads(path.read_text(encoding="utf-8"))


def key():
    return str(uuid.uuid4())


def call(method, path, body=None, user=None, statuses=(200,), label="controlled HTTP"):
    status, value = request(method, path, body, user=user)
    CHECKS.append({"check": label, "status": status})
    assert status in statuses, f"{label}: expected HTTP {statuses}, got {status}"
    return value


def check(condition, label):
    assert condition, label
    CHECKS.append({"check": label, "passed": True})
    print("PASS:", label, flush=True)


def legacy_snapshot(admin):
    """Use existing synthetic business and receipt fixtures without exposing their tokens."""
    shared = read_json(SOURCE)
    old = read_json(ROOT / ".dev/m2-02-fixture.json")
    base, old_base = [API + "/instances/" + row["instanceId"] for row in (shared, old)]
    return {
        "m203Qso": call("GET", base + "/qsos/" + shared["qsoId"], user=admin),
        "m203Card": call("GET", base + "/cards/" + shared["cardId"], user=admin),
        "m202Qso": call("GET", old_base + "/qsos/" + old["qsoId"], user=admin),
        "m202Parcel": call("GET", old_base + "/parcels/" + old["parcelId"], user=admin),
        "m202Card": call("GET", old_base + "/cards/" + old["cardId"] + "/status", user=admin),
        "receipt": call("POST", "/apis/api.qsl.halo.run/v1alpha1/receipt/view", old["receipt"]),
    }


def current_snapshot(fixture, admin):
    base = API + "/instances/" + fixture["instanceId"]
    return {
        "instance": call("GET", base, user=admin),
        "activity": call("GET", base + "/activities/" + fixture["activityId"], user=admin),
        "qso": call("GET", base + "/qsos/" + fixture["qsoId"], user=admin),
        "card": call("GET", base + "/cards/" + fixture["cardId"], user=admin),
        "bureau": call("GET", API + "/bureaus/" + fixture["bureauId"], user=admin),
    }


def grant_edit(base, owner, grant, p02, p03="READ"):
    return call("PUT", base + "/grants/" + grant["grantId"], {
        "version": grant["version"], "active": True, "p01": "READ", "p02": p02, "p03": p03,
    }, owner, label="current P02 grant level")


def smoke(admin, source):
    owner, operator, viewer = [source["users"][name] for name in ("owner", "operator", "viewer")]
    fixture = {"base": BASE, "sourceFixture": SOURCE.name, "legacyBefore": legacy_snapshot(admin)}
    command = {"requestId": key(), "callsign": "BI1M204"}
    first = call("POST", API + "/instances", command, owner, (201,), "native callsign-admin creates instance")
    second = call("POST", API + "/instances", {**command, "requestId": key()}, owner, (201,))
    repeated = call("POST", API + "/instances", command, owner, (201,))
    base = API + "/instances/" + first["callsignId"]
    other_base = API + "/instances/" + second["callsignId"]
    path = base + "/activities"
    fixture.update(instanceId=first["callsignId"], otherInstanceId=second["callsignId"])
    write_json(FIXTURE, fixture)
    listing = call("GET", path, user=owner)
    default = listing["items"][0]
    check(listing["total"] == 1 and default["defaultActivity"]
          and repeated["defaultActivity"]["activityId"] == default["id"], "default activity stays unique and stable")
    call("POST", path + "/" + default["id"] + "/state", {"version": default["version"], "deleted": True},
         owner, (409,), "default activity cannot be deleted")
    for actor in (operator, viewer, None):
        call("GET", path, user=actor, statuses=(401, 403), label="private activity read needs instance access")
    for actor in (owner, operator):
        for plural in ("activities", "bureaus"):
            call("GET", "/apis/qsl-management-v3.bi1kbu.com/v1alpha1/" + plural, user=actor, statuses=(403,),
                 label="generic Extension path remains forbidden")
    grant = call("POST", base + "/grants", {"requestId": key(), "username": operator["name"],
                 "p01": "READ", "p02": "READ", "p03": "READ"}, owner, (201,))
    call("GET", path, user=operator, label="native operator role may use controlled activity GET")
    activity_input = {"requestId": key(), "name": "M204活动 " + key(), "description": "人工台站模板",
                      "startsAt": "2026-10-21T00:00:00Z", "endsAt": None, "callsignSuffix": "P",
                      "template": {"myRig": None, "myAntenna": None, "myFeedline": None,
                                   "txPwr": "10.00", "myCity": "北京", "myGridsquare": "OM89"}}
    call("POST", path, activity_input, operator, (403,), "read-only grant cannot create activity")
    grant = grant_edit(base, owner, grant, "OPERATE")
    activity = call("POST", path, activity_input, operator, (201,), "P02 operation allows activity POST")
    activity_path = path + "/" + activity["id"]
    check(activity["callsignSuffix"] == "/P" and activity["template"]["txPwr"] == "10",
          "suffix and numeric station template normalized")
    activity = call("PUT", activity_path, {**activity_input, "version": activity["version"],
                    "description": "更新说明"}, operator, label="P02 operation allows activity PUT")
    call("POST", activity_path + "/retry-audit", user=operator, label="P02 recovery controlled route accessible")
    call("POST", activity_path + "/state", {"version": activity["version"], "deleted": True}, operator, (403,),
         "P02 operation does not grant delete")
    call("GET", other_base + "/activities", user=operator, statuses=(403,), label="grant stays inside its instance")
    call("GET", other_base + "/activities/" + activity["id"], user=owner, statuses=(404,), label="activity ID is scoped")
    call("GET", path + "?" + urlencode({"query": activity["name"]}), user=operator)
    grant = grant_edit(base, owner, grant, "MANAGE")
    qso_command = qso_input("BG4M204", activityId=activity["id"], stationCallsign="BI1M204/P",
                            myCity="北京", myGridsquare="OM89", txPwr="10")
    qso = call("POST", base + "/qsos", qso_command, owner, (201,), "selected activity saved with QSO")
    check(qso["activityId"] == activity["id"] and qso["activityName"] == activity["name"],
          "QSO retains selected activity identity and historical name")
    call("POST", other_base + "/qsos", {**qso_command, "requestId": key()}, owner, (404,),
         "QSO cannot select another instance activity")
    _, batch = make_stock(base, owner, "M204")
    card = call("POST", base + "/cards", {"requestId": key(), "batchId": batch["batchId"], "qsoIds": [qso["qsoId"]]},
                owner, (201,))
    check(card["qsoSnapshots"][0]["activityName"] == activity["name"], "Card independently snapshots activity name")
    qso = call("PUT", base + "/qsos/" + qso["qsoId"], edit_command(qso, qth="当前更正地点"), owner)
    activity = call("PUT", activity_path, {**activity_input, "version": activity["version"], "name": "M204更名 " + key(),
                    "template": {"txPwr": "25", "myCity": "上海", "myGridsquare": "PM01"}}, operator)
    activity = call("POST", activity_path + "/state", {"version": activity["version"], "deleted": True}, operator)
    check(call("GET", base + "/qsos/" + qso["qsoId"], user=owner) == qso
          and call("GET", base + "/cards/" + card["cardId"], user=owner) == card,
          "activity edit and soft delete preserve QSO and Card snapshots")
    check(call("POST", base + "/qsos", qso_command, owner, (201,)) == qso,
          "QSO create replay returns current QSO even after source activity deletion")
    call("POST", base + "/qsos", {**qso_command, "requestId": key()}, owner, (409,), "new QSO cannot select deleted activity")
    check(call("GET", path + "?" + urlencode({"query": activity["name"]}), user=operator)["total"] == 0
          and call("GET", path + "?" + urlencode({"query": activity["name"], "deleted": "true"}), user=operator)["total"] == 1,
          "normal and deleted activity lists use distinct indexed results")
    activity = call("POST", activity_path + "/state", {"version": activity["version"], "deleted": False}, operator)

    bureau_input = {"requestId": key(), "name": "M204卡片局 " + key(), "country": "中国", "recipient": "人工收件组",
                    "addressLine1": "北京市", "addressLine2": "测试路12号二层",
                    "enabled": True, "verifiedAt": None}
    bureau = call("POST", API + "/bureaus", bureau_input, owner, (201,), "native callsign-admin may create bureau")
    bureau_path = API + "/bureaus/" + bureau["id"]
    for actor in (viewer, None):
        call("GET", API + "/bureaus", user=actor, statuses=(401, 403), label="viewer and anonymous bureau reads denied")
    check(not call("GET", bureau_path, user=operator)["canManage"], "operator bureau capability is read-only")
    for method, suffix, body in (("POST", "", bureau_input), ("PUT", "/" + bureau["id"], bureau_input),
                                 ("POST", "/" + bureau["id"] + "/state", {"version": bureau["version"], "deleted": True}),
                                 ("POST", "/" + bureau["id"] + "/retry-audit", None)):
        call(method, API + "/bureaus" + suffix, body, operator, (403,), "operator cannot maintain formal bureaus")
    for field in ("name", "country", "recipient", "addressLine2", "enabled"):
        invalid = {**bureau_input, "requestId": key(), "enabled": False, field: None}
        call("POST", API + "/bureaus", invalid, owner, (400,), "every bureau save requires explicit postal facts and state")
        call("PUT", bureau_path, {**invalid, "version": bureau["version"]}, owner, (400,),
             "disabled bureau edit does not relax required fields")
    choices_path = API + "/bureaus/choices?" + urlencode({"query": bureau["name"], "page": 1, "size": 100})
    check(call("GET", choices_path, user=operator)["total"] == 1 and bureau["verifiedAt"] is None,
          "enabled bureau selectable and unknown verification stays null")
    bureau = call("PUT", bureau_path, {**bureau_input, "version": bureau["version"], "enabled": False}, owner)
    check(call("GET", choices_path, user=operator)["total"] == 0, "disabled bureau removed from choices")
    bureau = call("PUT", bureau_path, {**bureau_input, "version": bureau["version"], "enabled": True}, owner)
    bureau = call("POST", bureau_path + "/state", {"version": bureau["version"], "deleted": True}, owner)
    check(call("GET", choices_path, user=operator)["total"] == 0, "deleted bureau removed from choices")
    bureau = call("POST", bureau_path + "/state", {"version": bureau["version"], "deleted": False}, owner)
    call("POST", bureau_path + "/retry-audit", user=owner, label="bureau recovery RBAC path accessible to administrator")
    grant = grant_edit(base, owner, grant, "READ", "MANAGE")
    call("POST", path, {**activity_input, "requestId": key()}, operator, (403,), "P03 cannot replace P02")
    call("PUT", bureau_path, {**bureau_input, "version": bureau["version"]}, operator, (403,), "P03 cannot replace formal bureau role")
    grant_edit(base, owner, grant, "MANAGE")
    fixture.update(activityId=activity["id"], qsoId=qso["qsoId"], cardId=card["cardId"], bureauId=bureau["id"])
    fixture["snapshot"] = current_snapshot(fixture, admin)
    check(legacy_snapshot(admin) == fixture["legacyBefore"], "legacy QSO/Card/parcel and original receipt link preserved")
    write_json(FIXTURE, fixture)


def restart(admin):
    fixture = read_json(FIXTURE)
    check(current_snapshot(fixture, admin) == fixture["snapshot"], "ordinary restart preserves all M204 controlled snapshots")
    check(legacy_snapshot(admin) == fixture["legacyBefore"], "ordinary restart preserves legacy business and original receipt result")


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=("smoke", "restart"))
    args = parser.parse_args()
    passed = False
    try:
        state, source = read_json(STATE), read_json(SOURCE)
        assert state["base"] == source["base"] == BASE == "http://127.0.0.1:8091"
        smoke(state["admin"], source) if args.mode == "smoke" else restart(state["admin"])
        passed = True
    except Exception as error:
        write_json(ROOT / ".dev/m2-04-http-error.json", {"mode": args.mode, "errorType": type(error).__name__, "checks": CHECKS})
        print("FAIL:", args.mode, type(error).__name__, "(see private HTTP artifacts)", flush=True)
    finally:
        report = {"origin": BASE, "recordedAt": now(), "mode": args.mode, "passed": passed, "checks": CHECKS}
        write_json(ROOT / (".dev/m2-04-http-" + args.mode + ".json"), report)
        write_json(ROOT / ("docs/delivery/evidence/m2-04-http-" + args.mode + ".json"), report)
    if not passed:
        raise SystemExit(1)


if __name__ == "__main__":
    main()
