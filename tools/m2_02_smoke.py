"""M2-02 HTTP and restart checks on isolated Halo 8091 only.

Creates synthetic accounts and business fixtures. Credentials, receipt tokens and
full responses stay in ignored .dev files; public evidence contains assertions only.
Does not install, restart, rebind old instances or alter original M0 accounts.
"""

import argparse
from datetime import datetime, timezone
import json
import secrets
import uuid

from m0_smoke import API, BASE, CONSOLE, ROOT, SESSIONS, STATE, request, session
from m1_01_smoke import object_events, write_json
from m1_05_smoke import create_parcel, make_card, make_stock


GOV = API + "/instance-governance"
PUBLIC = "/apis/api.qsl.halo.run/v1alpha1/receipt"
FIXTURE = ROOT / ".dev/m2-02-fixture.json"
CHECKS = []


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


def governance(admin, instance_id):
    return call("GET", GOV + "/" + instance_id, user=admin)


def assign(admin, instance_id, username, version=None):
    path = GOV + "/" + instance_id
    before = governance(admin, instance_id)
    target = call("POST", path + "/owner-target", {"username": username}, admin)
    return call("PUT", path + "/owner", {
        "version": before["version"] if version is None else version,
        "username": username, "accountCreatedAt": target["accountCreatedAt"],
    }, admin)


def block(admin, instance_id, value):
    current = governance(admin, instance_id)
    return call("PUT", GOV + "/" + instance_id + "/block",
                {"version": current["version"], "blocked": value}, admin)


def grant(base, actor, target):
    return call("POST", base + "/grants", {
        "requestId": key(), "username": target["name"],
        "p01": "OPERATE", "p02": "OPERATE", "p03": "OPERATE",
    }, actor, (201,))


def snapshot(fixture, admin):
    base = API + "/instances/" + fixture["instanceId"]
    return {
        "governance": governance(admin, fixture["instanceId"]),
        "instance": call("GET", base, user=admin),
        "qso": call("GET", base + "/qsos/" + fixture["qsoId"], user=admin),
        "parcel": call("GET", base + "/parcels/" + fixture["parcelId"], user=admin),
        "card": call("GET", base + "/cards/" + fixture["cardId"] + "/status", user=admin),
        "grants": call("GET", base + "/grants?page=1&size=100", user=admin),
        "receipt": call("POST", PUBLIC + "/view", fixture["receipt"]),
    }


def smoke(admin):
    suffix = uuid.uuid4().hex[:8]
    users = {}
    for name, role in (("old", "qsl-management-callsign-admin"),
                       ("new", "qsl-management-callsign-admin"),
                       ("collaborator", "qsl-management-operator")):
        user = {"name": "m202-" + name + "-" + suffix, "password": "M202!" + secrets.token_hex(16)}
        users[name] = user
        write_json(FIXTURE, {"base": BASE, "users": users})
        call("POST", CONSOLE + "/users", {
            **user, "displayName": user["name"], "email": user["name"] + "@example.invalid",
            "roles": [role],
        }, admin, (200, 201), "create dedicated " + name)
    old, new, collaborator = [users[name] for name in ("old", "new", "collaborator")]
    creation = {"requestId": key(), "callsign": "TEST-M202"}
    instance = call("POST", API + "/instances", creation, old, (201,))
    other = call("POST", API + "/instances", {"requestId": key(), "callsign": "TEST-M202-B"}, new, (201,))
    instance_id = instance["callsignId"]
    base = API + "/instances/" + instance_id
    before = governance(admin, instance_id)
    collaborator_grant = grant(base, old, collaborator)
    grant(base, old, old)
    design, batch = make_stock(base, old, "M202")
    qso, card = make_card(base, batch["batchId"], old, "M202")
    made = call("POST", base + "/cards/" + card["cardId"] + "/complete",
                {"version": card["version"], "method": "HANDWRITTEN"}, old)
    parcel = create_parcel(base, made, old, "M202")
    parcel_path = base + "/parcels/" + parcel["parcelId"]
    sent = call("POST", parcel_path + "/dispatch",
                {"version": parcel["version"], "method": "POST", "trackingNumber": "M202"}, old)
    link = call("GET", parcel_path + "/receipt-link", user=old)
    receipt_parts = link["path"].split("#", 1)[1].split("/")
    receipt = dict(zip(("parcelId", "groupId", "token"), receipt_parts))
    fixture = {"base": BASE, "users": users, "instanceId": instance_id, "otherId": other["callsignId"],
               "qsoId": qso["qsoId"], "cardId": card["cardId"], "parcelId": sent["parcelId"],
               "receipt": receipt, "creation": creation, "designId": design["cardDesignId"]}
    write_json(FIXTURE, fixture)

    verify(admin, fixture)


def verify(admin, fixture):
    old, new, collaborator = [fixture["users"][name] for name in ("old", "new", "collaborator")]
    instance_id, creation = fixture["instanceId"], fixture["creation"]
    base = API + "/instances/" + instance_id
    before = governance(admin, instance_id)
    other = call("GET", API + "/instances/" + fixture["otherId"], user=new)
    qso = call("GET", base + "/qsos/" + fixture["qsoId"], user=old)
    card = {"cardId": fixture["cardId"]}
    parcel_path = base + "/parcels/" + fixture["parcelId"]
    sent = call("GET", parcel_path, user=old)
    receipt = fixture["receipt"]
    collaborator_grant = next(item for item in call("GET", base + "/grants", user=old)["items"]
                              if item["username"] == collaborator["name"])
    # Native disable revokes the existing login session; never silently re-login it.
    session(collaborator)
    call("POST", "/apis/console.api.security.halo.run/v1alpha1/users/" + old["name"] + "/disable", user=admin, statuses=(200, 204))
    call("GET", base, user=old, statuses=(401, 403), label="frozen owner's old session denied")
    call("GET", base, user=collaborator, label="collaborator survives owner freeze")
    call("POST", PUBLIC + "/view", receipt, label="original public link survives owner freeze")
    call("POST", "/apis/console.api.security.halo.run/v1alpha1/users/" + old["name"] + "/enable", user=admin, statuses=(200, 204))
    SESSIONS.pop((BASE, old["name"]), None)
    session(old)
    check(call("GET", base, user=old)["permissions"]["manageGrants"], "enabled owner resumes implicit rights")

    for user in (old, new, collaborator):
        call("GET", GOV, user=user, statuses=(403,), label="non-super governance list denied")
        call("PUT", GOV + "/" + instance_id + "/owner", {}, user, (403,), "non-super assignment denied")
        call("PUT", GOV + "/" + instance_id + "/block", {}, user, (403,), "non-super block denied")
    target = call("POST", GOV + "/" + instance_id + "/owner-target", {"username": collaborator["name"]}, admin)
    check(not target["eligible"], "operator cannot receive ownership")
    call("PUT", GOV + "/" + instance_id + "/owner", {
        "version": before["version"], "username": new["name"], "accountCreatedAt": "2000-01-01T00:00:00Z",
    }, admin, (409,), "changed account identity rejected")
    assigned = assign(admin, instance_id, new["name"])
    check(all(assigned[field] == before[field] for field in ("callsignId", "createdBy", "createdAt"))
          and assigned["ownerUsername"] == new["name"], "assignment preserves instance and original creator")
    call("GET", base, user=old, statuses=(403,), label="old implicit and explicit rights revoked")
    call("GET", base, user=collaborator, statuses=(403,), label="all old collaboration revoked")
    call("POST", API + "/instances", creation, old, (403,), "original create replay cannot undo assignment")
    check(call("GET", API + "/instances/" + other["callsignId"], user=new) == other,
          "recipient keeps independent owned instance B")
    check(call("GET", base + "/qsos/" + qso["qsoId"], user=new) == qso, "QSO content and actors preserved")
    check(call("GET", parcel_path, user=new) == sent, "dispatch and parcel history preserved")
    events = object_events(base, new, {before["createdAt"][:10], assigned["updatedAt"][:10]}, instance_id)
    check(any(row["action"] == "CREATE" and row["actor"] == old["name"] for row in events)
          and any(row["action"] == "CHANGE_OWNER" for row in events), "new owner reads original and transfer audit")
    call("GET", base + "/audit?date=" + before["createdAt"][:10], user=old, statuses=(403,),
         label="old owner loses instance audit")
    listing = call("GET", base + "/grants", user=new)
    check(all(not item["effective"] for item in listing["items"]), "old grant history retained but entirely ineffective")
    renewed = call("PUT", base + "/grants/" + collaborator_grant["grantId"],
                   {key: collaborator_grant[key] for key in ("version", "active", "p01", "p02", "p03")}, new)
    check(renewed["effective"], "new owner explicitly regrants collaborator")
    same = assign(admin, instance_id, new["name"])
    check(same == assigned and call("GET", base, user=collaborator), "same identity assignment does not revoke new grants")

    block(admin, instance_id, True)
    for user in (new, collaborator):
        call("GET", base, user=user, statuses=(403,), label="blocked ordinary private access denied")
    controlled = call("GET", base, user=admin)
    check(controlled["blocked"] and controlled["permissions"]["p03AuditRecovery"]
          and not controlled["permissions"]["p03Operate"], "blocked superuser reads and recovers audit without business writes")
    for method, path in (("PUT", base + "/profile"), ("POST", base + "/qsos"),
                         ("POST", base + "/carddesigns"), ("POST", base + "/cardbatches"),
                         ("POST", base + "/cards"), ("POST", base + "/cards/" + card["cardId"] + "/release"),
                         ("POST", base + "/parcels"), ("POST", parcel_path + "/dispatch"),
                         ("POST", base + "/grants")):
        call(method, path, {}, admin, (403,), "blocked superuser business write denied")
    call("POST", base + "/qsos/" + qso["qsoId"] + "/retry-audit", user=admin, label="blocked superuser audit recovery")
    call("POST", PUBLIC + "/view", receipt, statuses=(404,), label="blocked original public link denied")
    call("POST", PUBLIC + "/confirm", {**receipt, "acknowledgement": "ALL_RECEIVED"}, statuses=(404,),
         label="blocked receipt confirmation denied")
    block(admin, instance_id, False)
    call("GET", base, user=collaborator, label="unblock restores still valid shared rights")
    call("GET", base, user=old, statuses=(403,), label="unblock does not revive transfer-revoked rights")
    call("POST", PUBLIC + "/confirm", {**receipt, "acknowledgement": "ALL_RECEIVED"},
         label="original link confirms after unblock")
    confirmed = call("POST", PUBLIC + "/view", receipt)
    block(admin, instance_id, True)
    reassigned = assign(admin, instance_id, old["name"])
    check(reassigned["blocked"], "account succession never silently unblocks")
    call("POST", PUBLIC + "/view", receipt, statuses=(404,), label="blocked confirmed result unavailable")
    block(admin, instance_id, False)
    check(call("POST", PUBLIC + "/view", receipt) == confirmed, "unblock preserves original confirmed receipt result")
    call("GET", base, user=collaborator, statuses=(403,), label="second assignment revokes later grants")
    call("GET", base, user=new, statuses=(403,), label="second assignment removes former owner")
    fixture["snapshot"] = snapshot(fixture, admin)
    write_json(FIXTURE, fixture)
    check(True, "restart baseline saved privately")


def restart(admin):
    fixture = json.loads(FIXTURE.read_text(encoding="utf-8"))
    check(snapshot(fixture, admin) == fixture["snapshot"], "ordinary package restart preserves complete governance and business snapshot")
    base = API + "/instances/" + fixture["instanceId"]
    check(call("GET", base, user=fixture["users"]["old"])["permissions"]["manageGrants"],
          "current owner remains effective after restart")
    for name in ("new", "collaborator"):
        call("GET", base, user=fixture["users"][name], statuses=(403,),
             label="revoked permissions remain denied after restart")
    for group in ("qslprobe", "qslauditprobe", "qslstockprobe", "qslqsoprobe", "qslproductionprobe",
                  "qslparcelprobe", "qslreturnprobe", "qslgrantprobe", "qslgovernanceprobe"):
        call("GET", "/apis/console.api." + group + ".halo.run/v1alpha1/result", user=admin,
             statuses=(404,), label="ordinary package excludes " + group)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("mode", choices=("smoke", "verify", "restart"))
    args = parser.parse_args()
    state = json.loads(STATE.read_text(encoding="utf-8"))
    try:
        verify(state["admin"], json.loads(FIXTURE.read_text(encoding="utf-8"))) if args.mode == "verify" else globals()[args.mode](state["admin"])
    finally:
        write_json(ROOT / (".dev/m2-02-" + args.mode + ".json"), {
            "base": BASE, "recordedAt": datetime.now(timezone.utc).isoformat(), "checks": CHECKS,
        })
