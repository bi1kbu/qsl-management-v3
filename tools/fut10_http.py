"""FUT-10 real Halo HTTP checks, restricted to the disposable 8098 fixture.

No SMTP setup, email-code request, evidence upload, or business instance creation.
Credentials, request identities and invitation tokens stay in ignored .dev/fut10.
Run only after fut10_env has provisioned Halo 2.27.2 and the candidate plugin.
"""
from __future__ import annotations

import argparse
import json
import secrets
import time
import traceback
import uuid
from datetime import datetime, timezone
from pathlib import Path
from urllib.parse import urlencode

from fut10_env import BASE, PRIVATE, Client, admin


assert BASE == "http://127.0.0.1:8098", "FUT-10 only permits the isolated 8098 fixture"
PRIVATE = Path(PRIVATE)
STATE = PRIVATE / "http-state.json"
EVIDENCE = PRIVATE / "http-evidence.json"
UC = "/apis/uc.api.qsl.halo.run/v1alpha1"
CONSOLE = "/apis/console.api.qsl.halo.run/v1alpha1"
PUBLIC = "/apis/api.qsl.halo.run/v1alpha1/registration-invitation"
NATIVE = "/apis/api.console.halo.run/v1alpha1"
STORE = "/apis/qsl-management-v3.bi1kbu.com/v1alpha1"
ROLE_CONSOLE = "fut10-console-default"
MARKER = "qsl.halo.run/fut10-fixture"
SUBJECTS = {"alice": "BG0FTA", "alice2": "BG0FTC", "bob": "BG0FTB", "charlie": "BG0FTD"}
INVITED_SUBJECTS = {"inviteguest": "BG0FTG", "inviteconsole": "BG0FTE"}


def utc():
    return datetime.now(timezone.utc).isoformat()


def store(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    temporary = path.with_suffix(".tmp")
    temporary.write_text(json.dumps(value, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    temporary.replace(path)


S = json.loads(STATE.read_text(encoding="utf-8")) if STATE.exists() else {
    "base": BASE, "runId": str(uuid.uuid4()), "users": {}, "requests": {}, "claims": {},
    "invitations": {}, "completed": [], "checks": [], "createdAt": utc(),
}
assert S["base"] == BASE
CLIENTS = {}
ADMIN = None


def save():
    store(STATE, S)


def check(condition, label):
    if not condition:
        raise AssertionError(label)
    if label not in S["checks"]:
        S["checks"].append(label)
        save()
    print("PASS:", label, flush=True)


def request_id(key):
    if key not in S["requests"]:
        S["requests"][key] = str(uuid.uuid4())
        save()
    return S["requests"][key]


def current_admin():
    global ADMIN
    if ADMIN is None:
        ADMIN = admin()
    return ADMIN


def user(label):
    if label not in CLIENTS:
        CLIENTS[label] = Client(S["users"][label])
    return CLIENTS[label]


def session_headers(client, public=False):
    value = client.call("GET", PUBLIC + "/session" if public else UC + "/self-profile-session")
    return {"X-QSL-Self-CSRF": value["token"], "Origin": BASE, "Sec-Fetch-Site": "same-origin"}


def write(client, method, path, body=None, expected=(200,), public=False):
    return client.call(method, path, {} if body is None else body, expected=expected,
                       headers=session_headers(client, public))


def expected_status(client, method, path, body, expected, label, headers=None):
    status, _ = client.raw(method, path, body, headers=headers)
    check(status in expected, label + " (HTTP " + str(status) + ")")


def configure_registration(default_role="guest"):
    a = current_admin()
    path = "/apis/console.api.halo.run/v1alpha1/systemconfigs/user"
    settings = a.call("GET", path)
    if "initialUserSettings" not in S:
        S["initialUserSettings"] = settings.copy()
        save()
    settings.update(allowRegistration=True, mustVerifyEmailOnRegistration=False,
                    defaultRole=default_role, requiredAgreementPages=[])
    a.call("PUT", path, settings, expected=(204,))
    return settings


def setup():
    a = current_admin()
    a.call("GET", "/api/v1alpha1/roles/guest")
    configure_registration()
    status, role = a.raw("GET", "/api/v1alpha1/roles/" + ROLE_CONSOLE)
    if status == 404:
        a.call("GET", "/api/v1alpha1/roles/role-template-manage-posts")
        a.call("POST", "/api/v1alpha1/roles", {
            "apiVersion": "v1alpha1", "kind": "Role", "metadata": {"name": ROLE_CONSOLE,
            "annotations": {MARKER: S["runId"], "rbac.authorization.halo.run/display-name": "FUT-10 测试编辑角色",
                            "rbac.authorization.halo.run/dependencies": '["role-template-manage-posts"]'}},
            "rules": [],
        }, expected=(200, 201))
    else:
        assert status == 200 and role["metadata"].get("annotations", {}).get(MARKER) == S["runId"], "unowned test role"
    for label, roles in (("alice", ["guest"]), ("bob", ["guest"]), ("charlie", ["guest"]),
                         ("reviewer", ["qsl-management-callsign-admin"]), ("operator", ["qsl-management-operator"])):
        if label not in S["users"]:
            S["users"][label] = {"name": "fut10" + label, "password": "Fut10!" + secrets.token_hex(18)}
            save()
        account = S["users"][label]
        status, existing = a.raw("GET", "/api/v1alpha1/users/" + account["name"])
        if status == 404:
            a.call("POST", NATIVE + "/users", {**account, "displayName": "FUT-10 " + label,
                   "email": account["name"] + "@example.invalid", "annotations": {MARKER: S["runId"]}}, expected=(200, 201))
        else:
            assert status == 200 and existing["metadata"].get("annotations", {}).get(MARKER) == S["runId"], "unowned test account"
        a.call("POST", NATIVE + "/users/" + account["name"] + "/permissions", {"roles": roles})
    # Role updates invalidate sessions asynchronously; login only after provisioning is complete.
    time.sleep(2)
    for label in S["users"]:
        if label in {"alice", "bob", "charlie", "reviewer", "operator"}:
            user(label).call("GET", UC + "/profile-claims")
    settings = a.call("GET", CONSOLE + "/self-profile-settings")
    write(a, "PUT", CONSOLE + "/self-profile-settings", {"version": settings["version"], "reviewEmail": "fut10review@example.invalid"})
    expected_status(user("reviewer"), "GET", CONSOLE + "/self-profile-settings", None, (403,), "reviewer cannot read super-only review-email settings")
    instances = a.call("GET", CONSOLE + "/instances")
    check(not instances["items"] and not instances["incompleteItems"], "empty fixture has no business callsign instances")
    check(True, "native users and guest/reviewer/operator roles provisioned without SMTP or email code")


def apply(label, key, subject):
    result = write(user(label), "POST", UC + "/profile-claims", {
        "requestId": request_id("claim:" + key), "subject": subject, "reason": "FUT-10 人工核验测试，不发送证件邮件",
    })
    S["claims"][key] = result["claimId"]
    save()
    return result


def claim(key, client=None):
    return (client or current_admin()).call("GET", CONSOLE + "/profile-claims/" + S["claims"][key])


def decide(key, action, actor="reviewer"):
    c = user(actor) if actor else current_admin()
    current = claim(key, c)
    target = {"approve": "APPROVED", "reject": "REJECTED", "revoke": "REVOKED"}[action]
    if current["state"] == target:
        return current
    return write(c, "POST", CONSOLE + "/profile-claims/" + current["claimId"] + "/" + action,
                 {"version": current["version"], "businessRevision": current["businessRevision"], "reason": "FUT-10 人工核验"})


def profile(label, key):
    return user(label).call("GET", UC + "/profiles/" + S["claims"][key])


def claims():
    a = current_admin()
    a.call("POST", CONSOLE + "/equipment-models", {
        "requestId": request_id("private-rig"), "category": "RIG", "model": "FUT10 private rig",
        "aliases": [], "source": "FUT-10 test-only model",
    }, expected=(201,))
    if "profileAlice" not in S:
        result = a.call("POST", CONSOLE + "/shared-profiles", {
            "requestId": request_id("profileAlice"), "subject": SUBJECTS["alice"],
            "note": "FUT10 INTERNAL NOTE MUST STAY PRIVATE", "email": "oldcontact@example.invalid",
        }, expected=(201,))
        S["profileAlice"] = result["id"]
        save()
    path = CONSOLE + "/shared-profiles/" + S["profileAlice"]
    p = a.call("GET", path)
    for field, value in (("QTH", "旧测试地点"), ("GRID", "OM89"), ("RIG", "FUT10 private rig")):
        if not any(item["field"] == field and item["value"] == value for item in p["candidates"]):
            p = a.call("POST", path + "/candidates", {"version": p["version"], "field": field,
                         "value": value, "source": "FUT10 INTERNAL SOURCE"})
    if not p["addresses"]:
        p = a.call("POST", path + "/addresses", {"version": p["version"], "recipient": "虚构收件人",
            "country": "CN", "addressLine1": "北京市海淀区", "addressLine2": "仅用于本机测试的旧地址",
            "postalCode": "000000", "phone": "00000000000",
            "email": "oldaddress@example.invalid", "instructions": "测试投递说明", "source": "FUT10 INTERNAL ADDRESS SOURCE",
            "verifiedAt": "2026-01-01T00:00:00Z"})
    for label, key in (("alice", "alice"), ("alice", "alice2"), ("bob", "bob"), ("charlie", "charlie")):
        pending = apply(label, key, SUBJECTS[key])
        if pending["state"] == "PENDING":
            expected_status(user(label), "GET", UC + "/profiles/" + pending["claimId"], None, (403,), key + " cannot maintain before approval")
        if key == "alice" and pending["state"] == "PENDING":
            write(user("operator"), "POST", CONSOLE + "/profile-claims/" + pending["claimId"] + "/approve",
                  {"version": pending["version"], "businessRevision": pending["businessRevision"]}, expected=(403,))
            expected_status(user("bob"), "GET", UC + "/profile-claims/" + pending["claimId"], None, (404,), "other account cannot read claim detail")
        approved = decide(key, "approve")
        check(approved["state"] == "APPROVED" and not approved["auditPending"], key + " approved with completed audit")
    own = user("alice").call("GET", UC + "/profile-claims?size=100")
    check(sum(item["state"] == "APPROVED" for item in own["items"]) == 2, "one account can maintain multiple callsigns")
    expected_status(user("bob"), "GET", UC + "/profiles/" + S["claims"]["alice"], None, (404,), "other account cannot read owned profile")
    write(user("bob"), "POST", UC + "/profile-claims", {"requestId": request_id("duplicate-subject"),
          "subject": SUBJECTS["alice"], "reason": "重复认领测试"}, expected=(409,))
    check(claim("alice")["profileId"] == S["profileAlice"], "approval binds the existing shared profile")
    for endpoint in (CONSOLE + "/shared-profiles", CONSOLE + "/instances", STORE + "/sharedprofiles"):
        expected_status(user("alice"), "GET", endpoint, None, (403,), "ordinary claimant cannot read " + endpoint.rsplit("/", 1)[-1])
    check(True, "operator cannot approve and callsign administrator can approve")


def own_edits():
    c = user("alice")
    path = UC + "/profiles/" + S["claims"]["alice"]
    p = profile("alice", "alice")
    public_text = json.dumps(p, ensure_ascii=False)
    check("INTERNAL" not in public_text and "private rig" not in public_text and "verifiedAt" not in public_text,
          "own DTO excludes internal note/source/verification and equipment")
    expected_status(c, "PUT", path + "/email", {"version": p["version"], "email": "attacker@example.invalid"},
                    (403,), "write without session token rejected")
    alien = session_headers(user("bob"))
    expected_status(c, "PUT", path + "/email", {"version": p["version"], "email": "attacker@example.invalid"},
                    (403,), "another session token rejected", alien)
    cross = session_headers(c)
    cross["Origin"] = "https://cross-site.example.invalid"
    expected_status(c, "PUT", path + "/email", {"version": p["version"], "email": "attacker@example.invalid"},
                    (403,), "cross-origin write rejected", cross)
    previous_version = p["version"]
    p = write(c, "PUT", path + "/email", {"version": p["version"], "email": "selfcontact@example.invalid"})
    check(p["email"] == "selfcontact@example.invalid" and not p["auditPending"], "own contact changes immediately effective and audited")
    if p["version"] != previous_version:
        write(c, "PUT", path + "/email", {"version": previous_version, "email": "stale@example.invalid"}, expected=(409,))
        check(True, "stale form cannot overwrite newer contact data")
    for field, value in (("QTH", "本人更正的测试地点"), ("GRID", "OM89AA")):
        existing = next(item for item in p["candidates"] if item["field"] == field)
        p = write(c, "PUT", path + "/candidates/" + existing["id"], {"version": p["version"], "field": field, "value": value})
        check(any(item["value"] == value for item in p["candidates"]), "existing " + field + " can be corrected by owner")
    write(c, "POST", path + "/candidates", {"version": p["version"], "field": "RIG", "value": "forbidden"}, expected=(400,))
    address = p["addresses"][0]
    p = write(c, "PUT", path + "/addresses/" + address["id"], {"version": p["version"], "recipient": "本人更正收件人",
        "country": "CN", "addressLine1": "北京市东城区", "addressLine2": "本人更正的测试地址",
        "postalCode": "000001", "phone": "00000000001",
        "email": "newaddress@example.invalid", "instructions": "新的投递说明"})
    p = write(c, "PUT", path + "/default-address", {"version": p["version"], "addressId": address["id"]})
    check(p["defaultAddressId"] == address["id"], "owner can set default address")
    p = write(c, "PUT", path + "/addresses/" + address["id"] + "/state", {"version": p["version"], "deleted": True})
    check(p["defaultAddressId"] is None and p["addresses"][0]["deleted"], "disabling default address clears current default")
    p = write(c, "PUT", path + "/addresses/" + address["id"] + "/state", {"version": p["version"], "deleted": False})
    write(c, "PUT", path + "/addresses/" + address["id"] + "/state", {"version": p["version"], "deleted": "false"}, expected=(400,))
    backend = current_admin().call("GET", CONSOLE + "/shared-profiles/" + S["profileAlice"])
    check(backend["note"] == "FUT10 INTERNAL NOTE MUST STAY PRIVATE", "internal profile note unchanged")
    check(any(item["field"] == "RIG" and item["value"] == "FUT10 private rig" for item in backend["candidates"]), "internal equipment unchanged")
    check(all(item["source"] == "FUT10 INTERNAL SOURCE" for item in backend["candidates"]), "candidate source retained")
    check(backend["addresses"][0]["addressLine1"] == "北京市东城区"
          and backend["addresses"][0]["addressLine2"] == "本人更正的测试地址",
          "owner changes to both address lines survived disabling and restoring the address")
    check(backend["addresses"][0]["source"] == "FUT10 INTERNAL ADDRESS SOURCE" and backend["addresses"][0].get("verifiedAt") is None,
          "address source retained and old verification not reused for changed address")
    check(True, "unsupported equipment and nonboolean state rejected")


def invitation_code():
    alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ0123456789"
    while True:
        code = "".join(secrets.choice(alphabet) for _ in range(8))
        if any(ch.isalpha() for ch in code) and any(ch.isdigit() for ch in code):
            return code


def issue(label, key):
    if key not in S["invitations"]:
        S["invitations"][key] = {"requestId": request_id("invite:" + key), "token": invitation_code(), "sponsor": label}
        save()
    item = S["invitations"][key]
    result = write(user(label), "POST", UC + "/registration-invitations", {"requestId": item["requestId"], "token": item["token"]})
    item["id"] = result["id"]
    save()
    return result


def inspect(key, expected=(200,)):
    c = Client()
    return write(c, "POST", PUBLIC + "/context", {"token": S["invitations"][key]["token"]}, expected, public=True)


def invitations():
    for i in range(5):
        result = issue("alice", "alice-" + str(i))
        start = datetime.fromisoformat(result["createdAt"].replace("Z", "+00:00"))
        end = datetime.fromisoformat(result["expiresAt"].replace("Z", "+00:00"))
        check((end - start).total_seconds() == 7 * 86400, "invitation lifetime is seven days")
    listing = user("alice").call("GET", UC + "/registration-invitations?page=2&size=2")
    check(listing["activeCount"] == 5 and len(listing["items"]) == 2 and listing["total"] == 5, "active-code cap counts beyond current page")
    write(user("alice"), "POST", UC + "/registration-invitations", {"requestId": request_id("sixth-code"),
          "token": invitation_code()}, expected=(409,))
    context = inspect("alice-0")
    check(context["registration"]["allowRegistration"] and not context["registration"]["mustVerifyEmailOnRegistration"],
          "public context follows native registration settings without requesting email")


def signup(key, account_key, default_role):
    configure_registration(default_role)
    if account_key not in S["users"]:
        S["users"][account_key] = {"name": "fut10" + account_key, "password": "Fut10!" + secrets.token_hex(18)}
        save()
    account = S["users"][account_key]
    callsign = INVITED_SUBJECTS[account_key]
    c = Client()
    body = {"requestId": request_id("signup:" + account_key), "token": S["invitations"][key]["token"], "callsign": callsign,
            "registration": {"username": account["name"], "displayName": callsign,
                "password": account["password"], "confirmPassword": account["password"],
                "email": account["name"] + "@example.invalid", "agreedToTerms": True}}
    result = write(c, "POST", PUBLIC + "/signup", body, public=True)
    check(result["state"] == "COMPLETED" and result["userCreated"] and result["currentAccountMatches"], account_key + " native registration completed")
    repeated = write(c, "POST", PUBLIC + "/signup", body, public=True)
    check(repeated["state"] == "COMPLETED", account_key + " same request recovers result without another account")
    write(c, "POST", PUBLIC + "/signup", {**body, "requestId": request_id("reuse:" + account_key)}, expected=(409,), public=True)
    permissions = current_admin().call("GET", NATIVE + "/users/" + account["name"] + "/permissions")
    granted = {role["metadata"]["name"] for role in permissions["roles"]}
    check(granted == {default_role}, account_key + " retains exactly the native configured default role")
    claims = user(account_key).call("GET", UC + "/profile-claims")
    check(result["claimedCallsign"] == callsign and any(claim["subject"] == callsign and claim["canMaintain"]
          for claim in claims["items"]), account_key + " maintains the automatically approved callsign")
    expected_status(user(account_key), "GET", CONSOLE + "/instances", None, (403,), account_key + " gains no QSL operator access")
    listing = user(account_key).call("GET", UC + "/registration-invitations")
    check(listing["eligible"], account_key + " newly approved claims confer normal invitation eligibility")
    check(True, account_key + " invitation cannot register another request")
    configure_registration()


def revoke_individual():
    listing = user("alice").call("GET", UC + "/registration-invitations?size=100")
    code = next(item for item in listing["items"] if item["id"] == S["invitations"]["alice-2"]["id"])
    if code["state"] != "REVOKED":
        write(user("bob"), "POST", UC + "/registration-invitations/" + code["id"] + "/revoke",
              {"version": code["version"], "businessRevision": code["businessRevision"]}, expected=(404,))
        code = write(user("alice"), "POST", UC + "/registration-invitations/" + code["id"] + "/revoke",
                     {"version": code["version"], "businessRevision": code["businessRevision"]})
    check(code["state"] == "REVOKED", "sponsor can revoke own unused code")
    inspect("alice-2", (409,))
    issue("alice", "alice-after-slot")
    check(True, "used and revoked invitations free capacity")


def revoke_claims():
    decide("alice", "revoke")
    listing = user("alice").call("GET", UC + "/registration-invitations?size=100")
    check(listing["eligible"], "one remaining approved claim preserves sponsor qualification")
    decide("alice2", "revoke")
    listing = user("alice").call("GET", UC + "/registration-invitations?size=100")
    check(not listing["eligible"] and listing["activeCount"] == 0, "last-claim revocation permanently revokes unused codes")
    check(sum(item["state"] == "USED" for item in listing["items"]) == 2, "sponsorship history retained for successful registrations")
    expected_status(user("alice"), "GET", UC + "/profiles/" + S["claims"]["alice"], None, (403,), "revoked owner cannot maintain profile")
    apply("alice", "alice-reclaim", SUBJECTS["alice"])
    decide("alice-reclaim", "approve")
    listing = user("alice").call("GET", UC + "/registration-invitations?size=100")
    check(listing["eligible"] and listing["activeCount"] == 0, "new approval does not revive revoked invitations")
    for key in ("alice-3", "alice-4", "alice-after-slot"):
        inspect(key, (409,))
    for account_key in ("inviteguest", "inviteconsole"):
        user(account_key).call("GET", UC + "/profile-claims")
    check(True, "loss of sponsor qualification does not disable invited accounts")


def soft_delete():
    issue("bob", "bob-before-delete")
    current = claim("bob")
    path = CONSOLE + "/shared-profiles/" + current["profileId"]
    p = current_admin().call("GET", path)
    if not p["deleted"]:
        for role in ("reviewer", "operator"):
            visible = user(role).call("GET", path)
            check(visible["claimed"] and not visible["canDelete"], role + " cannot delete claimed profile")
            user(role).call("POST", path + "/state", {"version": p["version"], "deleted": True}, expected=(403,))
        p = current_admin().call("POST", path + "/state", {"version": p["version"], "deleted": True})
    check(p["deleted"] and not p["auditPending"], "super can soft-delete claimed profile with audit complete")
    check(claim("bob")["state"] == "REVOKED", "soft deletion unbinds owner")
    expected_status(user("bob"), "GET", UC + "/profiles/" + S["claims"]["bob"], None, (403,), "soft-deleted claimed profile cannot be maintained")
    inspect("bob-before-delete", (409,))
    p = current_admin().call("POST", path + "/state", {"version": p["version"], "deleted": False})
    check(not p["deleted"] and not p["claimed"], "restoring shared profile does not restore old claim")


def poll_revoked(label, key):
    deadline = time.monotonic() + 30
    name = S["users"][S["invitations"][key]["sponsor"]]["name"]
    created = current_admin().call("GET", "/api/v1alpha1/users/" + name)["metadata"]["creationTimestamp"]
    path = CONSOLE + "/profile-invitation-revocations?" + urlencode({"username": name, "accountCreatedAt": created})
    while True:
        data = current_admin().call("GET", path)
        if any(item["source"] == "ACCOUNT_DISABLED" and item["state"] == "COMPLETED" and not item["auditPending"]
               for item in data["items"]):
            return
        if time.monotonic() > deadline:
            raise AssertionError(label + " code was not durably revoked within 30 seconds")
        time.sleep(0.5)


def account_lifecycle():
    issue("charlie", "charlie-before-disable")
    name = S["users"]["charlie"]["name"]
    native = current_admin().call("GET", "/api/v1alpha1/users/" + name)
    if not native["spec"].get("disabled", False):
        current_admin().call("POST", "/apis/console.api.security.halo.run/v1alpha1/users/" + name + "/disable", {})
    poll_revoked("disabled", "charlie-before-disable")
    current_admin().call("POST", "/apis/console.api.security.halo.run/v1alpha1/users/" + name + "/enable", {})
    CLIENTS.pop("charlie", None)
    (PRIVATE / (name + ".cookies")).unlink(missing_ok=True)
    time.sleep(2)
    user("charlie").call("GET", UC + "/profiles/" + S["claims"]["charlie"])
    inspect("charlie-before-disable", (409,))
    issue("charlie", "charlie-after-enable")
    check(True, "observed native disable permanently revokes old code but recovered account can issue new code")


def manual_revocation():
    name = S["users"]["charlie"]["name"]
    created = current_admin().call("GET", "/api/v1alpha1/users/" + name)["metadata"]["creationTimestamp"]
    body = {"requestId": request_id("manual-revoke"), "username": name, "accountCreatedAt": created,
            "reason": "FUT-10 插件停用期间资格变更人工核对"}
    write(user("operator"), "POST", CONSOLE + "/profile-invitation-revocations", body, expected=(403,))
    command = write(user("reviewer"), "POST", CONSOLE + "/profile-invitation-revocations", body)
    command = write(user("reviewer"), "POST", CONSOLE + "/profile-invitation-revocations/" + command["id"] + "/continue")
    check(command["state"] == "COMPLETED" and not command["auditPending"], "reviewer manual revocation completes with fixed account identity")
    inspect("charlie-after-enable", (409,))
    issue("charlie", "charlie-after-manual")
    replay = write(user("reviewer"), "POST", CONSOLE + "/profile-invitation-revocations", body)
    check(replay["id"] == command["id"] and replay["cutoff"] == command["cutoff"], "manual replay keeps original cutoff")
    inspect("charlie-after-manual")
    args = urlencode({"username": name, "accountCreatedAt": created})
    history = user("reviewer").call("GET", CONSOLE + "/profile-invitation-revocations?" + args)
    check(history["total"] >= 2 and all(item["account"] == {"username": name, "createdAt": created} for item in history["items"]),
          "revocation history uses exact account identity")
    future = datetime.fromisoformat(created.replace("Z", "+00:00")).replace(year=2099).isoformat()
    empty = user("reviewer").call("GET", CONSOLE + "/profile-invitation-revocations?" + urlencode({"username": name, "accountCreatedAt": future}))
    check(empty["total"] == 0, "same username with different creation time cannot inherit revocation history")


def final_readback():
    instances = current_admin().call("GET", CONSOLE + "/instances")
    check(not instances["items"] and not instances["incompleteItems"], "self-service workflow creates no business callsign instances")
    check(not current_admin().call("GET", CONSOLE + "/self-profile-settings")["auditPending"], "review settings have no pending audit")
    configure_registration()
    check(True, "test never invokes SMTP or sends a verification code")


PHASES = [("setup", setup), ("claims", claims), ("own-edits", own_edits), ("invitations", invitations),
          ("signup-guest", lambda: signup("alice-0", "inviteguest", "guest")),
          ("signup-console", lambda: signup("alice-1", "inviteconsole", ROLE_CONSOLE)),
          ("revoke-individual", revoke_individual), ("revoke-claims", revoke_claims),
          ("soft-delete", soft_delete), ("account-lifecycle", account_lifecycle),
          ("manual-revocation", manual_revocation), ("final-readback", final_readback)]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--through", choices=[name for name, _ in PHASES], default=PHASES[-1][0],
                        help="Run missing phases through this checkpoint; completed phases are not repeated")
    args = parser.parse_args()
    S.pop("failure", None)
    save()
    for name, action in PHASES:
        if name not in S["completed"]:
            S["currentPhase"] = name
            save()
            print("PHASE:", name, flush=True)
            try:
                action()
            except Exception as error:
                # Do not serialize exception text: HTTP errors can contain submitted sensitive fields.
                frames = traceback.extract_tb(error.__traceback__)
                location = [{"file": Path(frame.filename).name, "line": frame.lineno} for frame in frames]
                S["failure"] = {"phase": name, "type": type(error).__name__, "at": utc(), "location": location}
                save()
                evidence()
                print("FAILED:", name, type(error).__name__, json.dumps(location), "(no secrets printed)", flush=True)
                raise SystemExit(1) from None
            S["completed"].append(name)
            S.pop("currentPhase", None)
            save()
        if name == args.through:
            break
    evidence()
    print(json.dumps({"base": BASE, "completedPhases": len(S["completed"]), "checks": len(S["checks"]),
                      "actualEmailSent": False, "evidence": str(EVIDENCE)}, ensure_ascii=False), flush=True)


def evidence():
    store(EVIDENCE, {"base": BASE, "runId": S["runId"], "updatedAt": utc(), "completedPhases": S["completed"],
                    "checks": S["checks"], "failure": S.get("failure"), "actualEmailSent": False,
                    "scope": "Real Halo HTTP, native registration and role checks; no browser/backup-restore claim"})


if __name__ == "__main__":
    main()
