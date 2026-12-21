"""M2-01 real HTTP checks against the existing isolated Halo on 127.0.0.1:8091.

Never installs, restarts, clears data, or changes the original M0 users. Every smoke
run provisions fresh synthetic accounts and instances. Credentials and full responses
stay in ignored .dev/m2-01-* files; public evidence contains labels and statuses only.
"""

import argparse
from datetime import datetime, timezone
import json
import secrets
import sys
import time
import uuid

from m0_smoke import API, BASE, CONSOLE, ROOT, SESSIONS, STATE, STORE, request, session
from m1_01_smoke import object_events, profile_command, qso_command, today, write_json
from m1_05_smoke import create_parcel


FIXTURE = ROOT / ".dev" / "m2-01-fixture.json"
RESTART = ROOT / ".dev" / "m2-01-restart.json"
REPORT = ROOT / ".dev" / "m2-01-http.json"
ADMIN_ROLE = "qsl-management-callsign-admin"
OPERATOR_ROLE = "qsl-management-operator"
PERMISSIONS = {"p01Operate", "p01Manage", "p02Operate", "p02Manage", "p03Operate",
               "p03Manage", "manageGrants", "readAudit", "viewDeletedCards", "readReceiptLink"}
CHECKS = []


def key():
    return str(uuid.uuid4())


def call(method, path, body=None, user=None, statuses=(200,), label="HTTP request"):
    status, payload = request(method, path, body, user)
    # Response payloads can contain credentials, contacts, and public receipt tokens.
    assert status in statuses, f"{label}: expected HTTP {statuses}, got {status}"
    CHECKS.append({"check": label, "status": status})
    return payload


def denied(method, path, body, user, label):
    return call(method, path, body, user, (403,), label)


def check(value, label):
    assert value, label
    CHECKS.append({"check": label, "passed": True})
    print("PASS:", label, flush=True)


def provision(admin):
    suffix = uuid.uuid4().hex[:10]
    custom, raw = "m201-custom-" + suffix, "m201-raw-" + suffix
    for name, dependencies, rules in (
        (custom, [OPERATOR_ROLE], []),
        (raw, [OPERATOR_ROLE], [{"apiGroups": ["qsl-management-v3.bi1kbu.com"],
                                "resources": ["*"], "verbs": ["get", "list", "watch"]}]),
    ):
        call("POST", "/api/v1alpha1/roles", {
            "apiVersion": "v1alpha1", "kind": "Role", "metadata": {"name": name,
                "annotations": {"rbac.authorization.halo.run/dependencies": json.dumps(dependencies),
                                "rbac.authorization.halo.run/display-name": name}}, "rules": rules,
        }, admin, (200, 201), "create synthetic native role")
    users = {}
    for name, roles in (("owner", [ADMIN_ROLE]), ("operator", [OPERATOR_ROLE]),
                        ("readonly", [OPERATOR_ROLE]), ("custom", [custom]),
                        ("raw", [raw]), ("guest", []), ("manager", [ADMIN_ROLE])):
        user = {"name": "m201-" + name + "-" + suffix, "password": "M201!" + secrets.token_hex(16)}
        users[name] = user
        # Persist before native creation so interrupted runs never lose account credentials.
        write_json(FIXTURE, {"base": BASE, "users": users, "customRole": custom, "rawRole": raw})
        call("POST", CONSOLE + "/users", {**user, "displayName": user["name"],
             "email": user["name"] + "@example.invalid", "roles": roles}, admin,
             (200, 201), "create dedicated " + name)
    return users, custom


def change_roles(admin, user, roles):
    call("POST", CONSOLE + "/users/" + user["name"] + "/permissions", {"roles": roles}, admin,
         label="change dedicated account native roles")
    # Halo revokes sessions asynchronously. Keep its rate limiting in the shared login helper.
    SESSIONS.pop((BASE, user["name"]), None)
    cookie = ROOT / ".dev" / (user["name"] + ".cookies")
    cookie.unlink(missing_ok=True)
    time.sleep(2)
    session(user)


def grant(base, owner, user, p01="READ", p02="READ", p03="READ"):
    body = {"requestId": key(), "username": user["name"], "p01": p01, "p02": p02, "p03": p03}
    return call("POST", base + "/grants", body, owner, (201,), "create instance grant"), body


def edit_grant(base, owner, value, **changes):
    body = {field: value[field] for field in ("version", "active", "p01", "p02", "p03")}
    return call("PUT", base + "/grants/" + value["grantId"], {**body, **changes}, owner,
                label="adjust instance grant")


def current_grant(base, owner, username):
    rows = call("GET", base + "/grants?size=100", user=owner, label="list instance grants")
    return next(row for row in rows["items"] if row["username"] == username)


def make_qso(base, owner, suffix):
    return call("POST", base + "/qsos", {
        "requestId": key(), "qsoDate": today(), "timeOn": "12:34:56", "stationCallsign": "TEST-M201",
        "call": "TEST-" + suffix, "mode": "SSB", "band": "20m", "freq": None,
        "myCity": "测试城市", "myGridsquare": None, "qth": "测试地点", "address": None,
        "gridsquare": None}, owner, (201,), "create owner QSO")


def make_card(base, batch, qso, user):
    return call("POST", base + "/cards", {"requestId": key(), "batchId": batch["batchId"],
                "qsoIds": [qso["qsoId"]]}, user, (201,), "create Card from owner QSO")


def check_qsl_group_changes(base, owner, admin, user, value, custom_role):
    """Compare the current QSL group with the one recorded at grant time."""
    for roles, effective, label in (
        ([], False, "removing operator access suspends sharing"),
        ([OPERATOR_ROLE], True, "restoring the same QSL group restores active sharing"),
        ([custom_role], True, "an inherited operator role retains the same QSL group"),
        ([ADMIN_ROLE], False, "a different QSL group cannot reuse an operator grant"),
    ):
        change_roles(admin, user, roles)
        call("GET", base, user=user, statuses=(200,) if effective else (403,), label=label)
        current = current_grant(base, owner, user["name"])
        check(current["effective"] is effective and current["active"]
              and current["version"] == value["version"], label + " without changing the grant")
    value = edit_grant(base, owner, current, active=True)
    call("GET", base, user=user, label="explicit renewal binds the callsign administrator group")
    change_roles(admin, user, [OPERATOR_ROLE])
    denied("GET", base, None, user, "downgrade cannot reuse the renewed administrator grant")
    value = edit_grant(base, owner, value, active=True)
    call("GET", base, user=user, label="explicit renewal restores access for the operator")
    return value


def raw_storage_denied(users, base, instance, qso, card):
    resources = {"callsigninstances": instance["callsignId"], "qsos": qso["qsoId"],
                 "cards": card["cardId"], "callsigngrants": "m201-nonexistent",
                 "dailyaudits": "audit-" + today(), "activities": instance["defaultActivity"]["activityId"],
                 "carddesigns": card["cardDesignId"], "cardbatches": card["batchId"],
                 "parcels": "m201-nonexistent"}
    for user in users:
        for resource, object_id in resources.items():
            path = STORE + "/" + resource
            for method, url, body in (("GET", path, None), ("GET", path + "/" + object_id, None),
                    ("GET", path + "?watch=true", None), ("HEAD", path, None),
                    ("POST", path, {}), ("PUT", path + "/" + object_id, {}),
                    ("PATCH", path + "/" + object_id, {}), ("DELETE", path + "/" + object_id, None)):
                denied(method, url, body, user, "generic Extension " + method + " denied for " + resource)
        call("GET", base, user=user, label="controlled instance API remains available")


def smoke(state):
    admin = state["admin"]
    users, custom_role = provision(admin)
    owner, operator, reader, custom, raw, guest, manager = [users[name] for name in
        ("owner", "operator", "readonly", "custom", "raw", "guest", "manager")]
    instance = call("POST", API + "/instances", {"requestId": key(), "callsign": "TEST-M201"},
                    owner, (201,), "create primary instance")
    same = call("POST", API + "/instances", {"requestId": key(), "callsign": "TEST-M201"},
                owner, (201,), "create same-name instance")
    base = API + "/instances/" + instance["callsignId"]
    other_base = API + "/instances/" + same["callsignId"]
    check(instance["callsignId"] != same["callsignId"], "same-name instance IDs are distinct")
    check(set(instance["permissions"]) == PERMISSIONS and "canWrite" not in instance,
          "instance exposes exactly ten action permissions")
    for user in (operator, reader, custom, raw, manager):
        denied("GET", base, None, user, "ungranted private instance forbidden")
        result = call("GET", API + "/instances", user=user, label="ungranted instance list")
        check(result["items"] == [] and result["incompleteItems"] == [], "ungranted list discloses no instances")
    read_grant, _ = grant(base, owner, reader)
    op_grant, op_body = grant(base, owner, operator)
    custom_grant, _ = grant(base, owner, custom)
    raw_grant, _ = grant(base, owner, raw)
    management, _ = grant(base, owner, manager, "MANAGE", "MANAGE", "MANAGE")
    for user in (reader, operator, custom, raw, manager):
        result = call("GET", API + "/instances", user=user, label="shared instance list")
        check([item["callsignId"] for item in result["items"]] == [instance["callsignId"]],
              "sharing exposes only exact instance ID")
        denied("GET", other_base, None, user, "same-name foreign instance forbidden")
    target = call("POST", base + "/grant-target", {"username": custom["name"]}, owner,
                  label="minimal grant target lookup")
    check(set(target) == {"username", "displayName", "eligible"} and target["eligible"],
          "grant target reveals minimal eligible identity only")
    call("POST", base + "/grant-target", {"username": "m201-missing-" + key()}, owner,
         (400,), "unknown target rejected")
    guest_target = call("POST", base + "/grant-target", {"username": guest["name"]}, owner,
                        label="guest eligibility lookup")
    check(not guest_target["eligible"], "guest identified as ineligible")
    call("POST", base + "/grants", {**op_body, "requestId": key(), "username": guest["name"]},
         owner, (400,), "guest grant rejected")
    design = call("POST", base + "/carddesigns", {"requestId": key(), "name": "M2-01 synthetic"},
                  owner, (201,), "create owner card design")
    batch = call("POST", base + "/cardbatches", {"requestId": key(), "cardDesignId": design["cardDesignId"],
                 "name": "M2-01 synthetic", "totalQuantity": 20, "initialAvailable": 20},
                 owner, (201,), "create owner batch")
    qso = make_qso(base, owner, "READ")
    card = make_card(base, batch, qso, owner)
    card_path, qso_path = base + "/cards/" + card["cardId"], base + "/qsos/" + qso["qsoId"]
    for user in (reader, custom):
        check(call("GET", card_path, user=user, label="READ full Card") == card,
              "READ receives complete owner-created Card snapshot")
        call("GET", qso_path, user=user, label="READ QSO detail")
        for method, path, body in (
                ("PUT", base + "/profile", profile_command(instance, recipient="denied")),
                ("PUT", qso_path, qso_command(qso, qth="denied")),
                ("PUT", card_path, {"version": card["version"], "qsoSnapshots": card["qsoSnapshots"]}),
                ("POST", card_path + "/complete", {"version": card["version"], "method": "HANDWRITTEN"}),
                ("POST", card_path + "/soft-delete", {"version": card["version"]})):
            denied(method, path, body, user, "READ cannot mutate profile QSO or Card")
    op_grant = edit_grant(base, owner, op_grant, p01="OPERATE")
    instance = call("PUT", base + "/profile", profile_command(instance, recipient="M201 synthetic"),
                    operator, label="P01 shared profile edit")
    denied("PUT", qso_path, qso_command(qso, qth="denied"), operator, "P01 cannot edit QSO")
    denied("POST", card_path + "/complete", {"version": card["version"], "method": "HANDWRITTEN"},
           operator, "P01 cannot produce Card")
    op_grant = edit_grant(base, owner, op_grant, p01="READ", p02="OPERATE")
    qso = call("PUT", qso_path, qso_command(qso, qth="M201 operator correction"), operator,
               label="P02 edits owner-created QSO")
    check(qso["createdBy"] == owner["name"] and qso["updatedBy"] == operator["name"],
          "shared QSO edit preserves creator and records current actor")
    denied("PUT", base + "/profile", profile_command(instance, recipient="denied"), operator,
           "P02 cannot edit profile")
    op_grant = edit_grant(base, owner, op_grant, p02="READ", p03="OPERATE")
    flow_qso = make_qso(base, owner, "FLOW")
    flow = make_card(base, batch, flow_qso, operator)
    flow_path = base + "/cards/" + flow["cardId"]
    denied("POST", flow_path + "/soft-delete", {"version": flow["version"]}, operator,
           "P03 OPERATE cannot soft delete")
    for action, extras in (("complete", {"method": "HANDWRITTEN"}),
                            ("return-to-production", {"requestId": key()}),
                            ("return-to-creation", {"requestId": key()}), ("release", {})):
        flow = call("POST", flow_path + "/" + action, {"version": flow["version"], **extras},
                    operator, label="P03 flow " + action)
    check(flow["released"], "P03 creates and releases Card without P02 OPERATE")
    made = call("POST", card_path + "/complete", {"version": card["version"], "method": "HANDWRITTEN"},
                operator, label="P03 completes owner Card")
    parcel = create_parcel(base, made, owner, "M201")
    denied("GET", base + "/parcels/" + parcel["parcelId"] + "/receipt-link", None, reader,
           "READ cannot retrieve public receipt link")
    deleted = call("POST", card_path + "/soft-delete", {"version": made["version"]}, manager,
                   label="shared P03 MANAGE soft deletes Card")
    for suffix in ("", "/status", "/delivery"):
        denied("GET", card_path + suffix, None, reader, "READ cannot access deleted Card " + suffix)
        call("GET", card_path + suffix, user=operator, label="P03 OPERATE reads deleted Card " + suffix)
    denied("GET", base + "/cards/deleted", None, reader, "READ cannot list deleted Cards")
    hidden = call("GET", base + "/cards/deleted?size=100", user=operator, label="P03 deleted Card list")
    check(any(row["cardId"] == deleted["cardId"] for row in hidden["items"]),
          "P03 OPERATE discovers deleted Card")
    for user in (reader, operator, manager):
        denied("GET", base + "/audit?date=" + today(), None, user, "shared account cannot read instance audit")
        denied("GET", base + "/grants", None, user, "shared account cannot list grants")
        denied("POST", base + "/grants", op_body, user, "shared account cannot grant others")
    # Optimistic conflicts and idempotent creation cannot overwrite later adjustments.
    call("PUT", base + "/grants/" + op_grant["grantId"],
         {"version": op_grant["version"] - 1, "active": True, "p01": "MANAGE", "p02": "MANAGE", "p03": "MANAGE"},
         owner, (409,), "stale grant version conflicts")
    repeated = call("POST", base + "/grants", op_body, owner, (201,), "repeat original grant creation")
    check(repeated == op_grant, "repeated create preserves subsequent grant adjustment")
    revoked = call("POST", base + "/grants/" + read_grant["grantId"] + "/revoke",
                   {"version": read_grant["version"]}, owner, label="revoke reader")
    denied("GET", base, None, reader, "revocation applies to next request in existing session")
    check(call("POST", base + "/grants/" + revoked["grantId"] + "/revoke",
               {"version": read_grant["version"]}, owner, label="repeat revoke") == revoked,
          "repeated revoke does not mutate grant")
    renewed = edit_grant(base, owner, revoked, active=True)
    call("POST", base + "/grants/" + renewed["grantId"] + "/revoke",
         {"version": revoked["version"]}, owner, (409,), "old revoke cannot overwrite renewed grant")
    op_grant = check_qsl_group_changes(base, owner, admin, operator, op_grant, custom_role)
    profile_user = call("GET", "/api/v1alpha1/users/" + operator["name"], user=admin,
                        label="read dedicated user for display-name correction")
    profile_user["spec"]["displayName"] = "M201 display name only"
    call("PUT", "/api/v1alpha1/users/" + operator["name"], profile_user, admin,
         label="change dedicated account display name")
    call("GET", base, user=operator, label="display-name correction preserves grant")
    change_roles(admin, owner, [OPERATOR_ROLE])
    denied("GET", base, None, owner, "owner implicit access pauses below callsign admin")
    change_roles(admin, owner, [ADMIN_ROLE])
    call("GET", base, user=owner, label="owner implicit access resumes with callsign admin")
    call("GET", base + "/grants", user=admin, label="superuser manages instance grants")
    call("GET", base + "/audit?date=" + today(), user=admin, label="superuser reads instance audit")
    raw_storage_denied((owner, operator, raw, admin), base, instance, qso, deleted)
    dates = {today()}
    events = object_events(base, owner, dates, op_grant["grantId"])
    check({"GRANT_CREATE", "GRANT_ADJUST"} <= {row["action"] for row in events}
          and all(row["actor"] == owner["name"] for row in events), "grant audit actions retain owner actor")
    revoked_events = object_events(base, owner, dates, renewed["grantId"])
    check(sum(row["action"] == "GRANT_REVOKE" for row in revoked_events) == 1
          and all(row["actor"] == owner["name"] for row in revoked_events),
          "grant revoke is audited once with original actor")
    check(call("POST", base + "/grants/" + op_grant["grantId"] + "/retry-audit", user=owner,
               label="completed grant audit retry") == current_grant(base, owner, operator["name"]),
          "audit retry does not change completed grant")
    data = json.loads(FIXTURE.read_text(encoding="utf-8"))
    data.update({"basePath": base, "otherBasePath": other_base, "callsignId": instance["callsignId"],
                 "qsoId": qso["qsoId"], "cardId": deleted["cardId"], "flowId": flow["cardId"],
                 "parcelId": parcel["parcelId"], "auditDates": sorted(dates)})
    write_json(FIXTURE, data)
    write_json(REPORT, {"origin": BASE, "command": "smoke", "checks": CHECKS,
                        "completedAt": datetime.now(timezone.utc).isoformat()})
    print("PASS: M2-01 HTTP evidence saved without credentials or private response bodies")


def snapshot(data, admin):
    base = data["basePath"]
    result = {}
    for label, path in (("instance", base), ("qso", base + "/qsos/" + data["qsoId"]),
                        ("card", base + "/cards/" + data["cardId"]),
                        ("flow", base + "/cards/" + data["flowId"]),
                        ("parcel", base + "/parcels/" + data["parcelId"]),
                        ("grants", base + "/grants?size=100")):
        result[label] = call("GET", path, user=admin, label="restart snapshot " + label)
    for user in data["users"].values():
        status, payload = request("GET", base, user=user)
        assert status in (200, 403), f"restart permission probe: unexpected HTTP {status}"
        result["access:" + user["name"]] = {"status": status,
            "permissions": payload["permissions"] if status == 200 else None}
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=("smoke", "capture", "verify-restart"))
    args = parser.parse_args()
    state = json.loads(STATE.read_text(encoding="utf-8"))
    assert state.get("base") == BASE, "only isolated 8091 is supported"
    if args.command == "smoke":
        smoke(state)
    else:
        data = json.loads(FIXTURE.read_text(encoding="utf-8"))
        current = snapshot(data, state["admin"])
        if args.command == "capture":
            write_json(RESTART, current)
            print("PASS: private snapshot captured; restart the ordinary plugin externally")
        else:
            check(current == json.loads(RESTART.read_text(encoding="utf-8")),
                  "ordinary restart preserves objects grants and effective permissions")
            write_json(ROOT / ".dev" / "m2-01-restart-result.json", {"origin": BASE, "passed": True})


if __name__ == "__main__":
    try:
        main()
    except Exception as error:
        # Never stringify arbitrary native/login errors: they can contain sensitive data.
        message = str(error) if isinstance(error, AssertionError) else type(error).__name__
        print("FAIL:", message, file=sys.stderr)
        sys.exit(1)
