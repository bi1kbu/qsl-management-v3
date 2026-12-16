"""Reproducible smoke checks for the isolated compose.dev.yaml Halo only (stdlib)."""

import argparse
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
import http.cookiejar
import json
from pathlib import Path
import re
import secrets
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
import zipfile


ROOT = Path(__file__).resolve().parents[1]
STATE = ROOT / ".dev" / "m0-state.json"
BASE = "http://127.0.0.1:8091"
API = "/apis/console.api.qsl.halo.run/v1alpha1"
CONSOLE = "/apis/api.console.halo.run/v1alpha1"
STORE = "/apis/qsl-management-v3.bi1kbu.com/v1alpha1"
SESSIONS = {}


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def encrypt_password(password, page):
    key = re.search(r'const publicKey = ("[^"]+")', page)
    if not key:
        raise AssertionError("Halo login public key not found")
    source = """const crypto = require('node:crypto');
let data = ''; process.stdin.setEncoding('utf8');
process.stdin.on('data', chunk => data += chunk);
process.stdin.on('end', () => {
  const { key, password } = JSON.parse(data);
  const publicKey = crypto.createPublicKey({key: Buffer.from(key, 'base64'), format:'der', type:'spki'});
  process.stdout.write(crypto.publicEncrypt({key:publicKey, padding:crypto.constants.RSA_PKCS1_PADDING},
    Buffer.from(password, 'utf8')).toString('base64'));
});"""
    return subprocess.run(["node", "-e", source], input=json.dumps({
        "key": json.loads(key.group(1)), "password": password,
    }), capture_output=True, text=True, encoding="utf-8", check=True).stdout


def session(user, base=BASE):
    if base not in (BASE, "http://127.0.0.1:8092"):
        raise ValueError("Only the isolated source and recovery Halo origins are supported")
    session_key = (base, user["name"])
    if session_key not in SESSIONS:
        prefix = "m0-restore-" if base.endswith(":8092") else ""
        cookie_file = ROOT / ".dev" / (prefix + user["name"] + ".cookies")
        jar = http.cookiejar.LWPCookieJar(str(cookie_file))
        if cookie_file.exists():
            jar.load(ignore_discard=True, ignore_expires=False)
        opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(jar), NoRedirect())
        if cookie_file.exists():
            status, principal = request("GET", CONSOLE + "/users/-", opener=opener, base=base)
            if (status == 200 and isinstance(principal, dict)
                    and principal.get("user", {}).get("metadata", {}).get("name") == user["name"]):
                SESSIONS[session_key] = opener
                return opener
        page = expect(request("GET", "/login", opener=opener, base=base), [200], "login form")
        csrf = re.search(r'name="_csrf"[^>]*value="([^"]+)"', page)
        if not csrf:
            raise AssertionError("Halo login CSRF field not found")
        data = urllib.parse.urlencode({
            "username": user["name"], "password": encrypt_password(user["password"], page),
            "_csrf": csrf.group(1), "remember-me": "true",
        })
        login_result = request("POST", "/login", data,
                               content_type="application/x-www-form-urlencoded", opener=opener, base=base)
        if (login_result[0] == 401 and isinstance(login_result[1], dict)
                and login_result[1].get("detail") == "Too many requests."):
            # Halo 2.23.2 permits three login attempts per IP per minute. A restart invalidates
            # all four smoke users' sessions; wait once instead of weakening that host setting.
            print("WAIT: Halo login rate limit; retrying once after its one-minute window", flush=True)
            for delay in (30, 31):
                time.sleep(delay)
            login_result = request("POST", "/login", data,
                                   content_type="application/x-www-form-urlencoded", opener=opener, base=base)
        logged_in = expect(login_result, [200], "native session login")
        if not isinstance(logged_in, dict):
            raise AssertionError("Login returned HTML rather than an authenticated principal")
        identity = expect(request("GET", CONSOLE + "/users/-", opener=opener, base=base), [200], "session identity")
        if identity.get("user", {}).get("metadata", {}).get("name") != user["name"]:
            raise AssertionError("Session identity does not match the requested test user")
        jar.save(ignore_discard=True, ignore_expires=True)
        SESSIONS[session_key] = opener
    return SESSIONS[session_key]


def request(method, path, data=None, user=None, content_type="application/json", opener=None, base=BASE, timeout=30):
    if base not in (BASE, "http://127.0.0.1:8092"):
        raise ValueError("Only the isolated source and recovery Halo origins are supported")
    headers = {"Accept": "application/json", "X-Requested-With": "XMLHttpRequest"}
    if user:
        opener = session(user, base)
    if data is not None:
        headers["Content-Type"] = content_type
        if content_type == "application/json":
            data = json.dumps(data, ensure_ascii=False).encode("utf-8")
        elif isinstance(data, str):
            data = data.encode("utf-8")
    req = urllib.request.Request(base + path, data=data, headers=headers, method=method)
    try:
        with (opener or urllib.request.build_opener(NoRedirect())).open(req, timeout=timeout) as response:
            status, payload = response.status, response.read()
    except urllib.error.HTTPError as error:
        status, payload = error.code, error.read()
    try:
        payload = json.loads(payload)
    except (ValueError, UnicodeDecodeError):
        payload = payload.decode("utf-8")
    return status, payload


def expect(result, statuses, label):
    status, payload = result
    if status not in statuses:
        # Never include request bodies or credentials in diagnostics.
        raise AssertionError(f"{label}: expected {statuses}, got {status}: {payload}")
    return payload


def save(state):
    STATE.parent.mkdir(exist_ok=True)
    STATE.write_text(json.dumps(state, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def initialize():
    if STATE.exists():
        state = json.loads(STATE.read_text(encoding="utf-8"))
        expect(request("GET", CONSOLE + "/users/-", user=state["admin"]), [200], "existing admin")
        print("PASS: existing isolated test credentials verified")
        return
    admin = {"name": "m0-admin", "password": "M0!" + secrets.token_hex(16)}
    jar = http.cookiejar.CookieJar()
    opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(jar))
    _, page = request("GET", "/system/setup", opener=opener)
    data = {
        "username": admin["name"], "password": admin["password"],
        "email": "m0-admin@example.invalid", "siteTitle": "QSL M0 开发验证",
        "language": "zh-CN", "externalUrl": "http://localhost:8091",
    }
    if isinstance(page, str):
        csrf = re.search(r'name="_csrf"[^>]*value="([^"]+)"', page)
        if csrf:
            data["_csrf"] = csrf.group(1)
    expect(request("POST", "/system/setup", urllib.parse.urlencode(data),
                   content_type="application/x-www-form-urlencoded", opener=opener),
           [200, 204], "initialize isolated Halo")
    state = {"base": BASE, "admin": admin}
    save(state)
    expect(request("GET", CONSOLE + "/users/-", user=admin), [200], "admin authentication")
    print("PASS: isolated Halo initialized; credentials kept in ignored .dev/m0-state.json")


def install(state, jar):
    admin = state["admin"]
    plugin_path = "/apis/plugin.halo.run/v1alpha1/plugins/qsl-management-v3"
    status, previous = request("GET", plugin_path, user=admin)
    if status not in [200, 404]:
        raise AssertionError(f"plugin lookup failed: {status}")
    previous_start = previous.get("status", {}).get("lastStartTime") if status == 200 else None
    with zipfile.ZipFile(jar) as archive:
        descriptor = archive.read("plugin.yaml").decode("utf-8")
    version = re.search(r"(?m)^  version:\s*(\S+)", descriptor).group(1).strip('"')
    action = "/plugins/qsl-management-v3/upgrade" if status == 200 else "/plugins/install"
    boundary = "qsl-m0-" + secrets.token_hex(16)
    payload = (
        f"--{boundary}\r\nContent-Disposition: form-data; name=\"source\"\r\n\r\nFILE\r\n"
        f"--{boundary}\r\nContent-Disposition: form-data; name=\"file\"; filename=\"{jar.name}\"\r\n"
        "Content-Type: application/java-archive\r\n\r\n"
    ).encode("utf-8") + jar.read_bytes() + f"\r\n--{boundary}--\r\n".encode("utf-8")
    expect(request("POST", CONSOLE + action, payload, admin,
                   "multipart/form-data; boundary=" + boundary), [200, 201], "install plugin")
    current = expect(request("GET", plugin_path, user=admin), [200], "uploaded plugin")
    # Upgrading an enabled plugin already starts it. A redundant state update can interrupt
    # Halo's in-progress startup and leave partially initialized routes until a process restart.
    if not current["spec"].get("enabled"):
        expect(request("PUT", CONSOLE + "/plugins/qsl-management-v3/plugin-state", {"enable": True}, admin),
               [200], "enable plugin")
    deadline = time.monotonic() + 40
    while time.monotonic() < deadline:
        plugin = expect(request("GET", plugin_path, user=admin), [200], "plugin startup state")
        ready = (plugin["spec"]["version"] == version and plugin.get("status", {}).get("phase") == "STARTED"
                 and plugin["status"].get("lastStartTime") != previous_start)
        status, _ = request("GET", API + "/instances", user=admin)
        if ready and status == 200:
            print("PASS: plugin installed and startup reported ready; restart isolated Halo before integration checks")
            return
        time.sleep(1)
    raise AssertionError(f"plugin API not ready, last status {status}")


def provision(state):
    admin = state["admin"]
    role = "m0-callsign-admin"
    roles_path = "/api/v1alpha1/roles"
    status, _ = request("GET", roles_path + "/" + role, user=admin)
    if status == 404:
        expect(request("POST", roles_path, {
            "apiVersion": "v1alpha1", "kind": "Role",
            "metadata": {"name": role, "annotations": {
                "rbac.authorization.halo.run/dependencies": '["qsl-management-callsign-admin"]',
                "rbac.authorization.halo.run/display-name": "M0 呼号管理员（测试）",
            }}, "rules": [],
        }, admin), [200, 201], "create restricted test role")
    elif status != 200:
        raise AssertionError(f"role lookup failed: {status}")
    for name, roles in [("m0-owner-a", [role]), ("m0-owner-b", [role]), ("m0-outsider", [])]:
        if name in state:
            continue
        user = {"name": name, "password": "M0!" + secrets.token_hex(16)}
        expect(request("POST", CONSOLE + "/users", {
            **user, "email": name + "@example.invalid", "displayName": name, "roles": roles,
        }, admin), [200, 201], "create " + name)
        state[name] = user
        save(state)
    print("PASS: two isolated owners and one unprivileged account prepared")


def smoke(state):
    provision(state)
    a, b, outsider, admin = [state[key] for key in ["m0-owner-a", "m0-owner-b", "m0-outsider", "admin"]]
    passes = []

    def check(condition, label):
        if not condition:
            raise AssertionError(label)
        passes.append(label)
        print("PASS:", label)

    def create(user):
        session(user)
        body = {"requestId": str(uuid.uuid4()), "callsign": "TEST-M0"}
        with ThreadPoolExecutor(max_workers=2) as pool:
            replies = list(pool.map(lambda _: request("POST", API + "/instances", body, user), range(2)))
        first, concurrent = [expect(reply, [201], "concurrent instance creation") for reply in replies]
        again = expect(request("POST", API + "/instances", body, user), [201], "retry instance")
        check(first == concurrent == again, "concurrent instance retry retains stable ID and default activity")
        expect(request("POST", API + "/instances", {**body, "callsign": "CHANGED"}, user),
               [409], "conflicting instance retry")
        return first

    ia, ib = create(a), create(b)
    aid, bid = ia["callsignId"], ib["callsignId"]
    check(aid != bid and ia["defaultActivity"]["activityId"] != ib["defaultActivity"]["activityId"],
          "same callsign text has independent instance and default activity IDs")
    visible = expect(request("GET", API + "/instances", user=a), [200], "owner instance list")
    check(all(item["ownerUsername"] == a["name"] for item in visible["items"]), "owner list excludes other owners")

    fields = {
        "requestId": str(uuid.uuid4()), "stationCallsign": "TEST-M0/P", "call": "TEST-DX",
        "qsoDate": "2026-10-17", "timeOn": "12:34", "mode": "SSB", "band": "20m",
        "freq": "14.250000000000000001", "myCity": "北京·测试", "myGridsquare": None,
        "qth": None, "address": "测试邮寄地址（不是架台地点）", "gridsquare": None,
    }
    path = API + "/instances/" + aid + "/qsos"
    # Exercise actual storage concurrency, not a mock of the Extension client.
    with ThreadPoolExecutor(max_workers=2) as pool:
        replies = list(pool.map(lambda _: request("POST", path, fields, a), range(2)))
    created = [expect(reply, [201], "concurrent QSO retry") for reply in replies]
    check(created[0] == created[1], "concurrent identical QSO creates one record")
    qso = created[0]
    check(qso["freq"] == fields["freq"] and qso["timeOn"] == "12:34" and qso["qth"] is None
          and qso["address"] == fields["address"] and qso["myCity"] == fields["myCity"],
          "UTF-8, exact MHz, minute precision and unknown location survive storage")
    listing = expect(request("GET", path, user=a), [200], "QSO list")
    check(listing["items"] == [qso] and listing["total"] == 1, "instance list returns one stored QSO")
    other = expect(request("GET", API + "/instances/" + bid + "/qsos", user=b), [200], "other list")
    check(other["total"] == 0 and other["items"] == [], "same-name other instance remains empty")
    precise_path = API + "/instances/" + bid + "/qsos"
    precise_fields = {**fields, "requestId": str(uuid.uuid4()), "freq": "14.074000"}
    precise = expect(request("POST", precise_path, precise_fields, b), [201], "decimal scale create")
    precise_retry = expect(request("POST", precise_path, precise_fields, b), [201], "decimal scale retry")
    precise_read = expect(request("GET", precise_path, user=b), [200], "decimal scale read")
    check(precise == precise_retry == precise_read["items"][0], "decimal trailing zeros do not break idempotent retry")
    expect(request("POST", path, {**fields, "call": "CONFLICT"}, a), [409], "conflicting QSO retry")
    for changes in [
        {"band": None, "freq": None}, {"myCity": None, "myGridsquare": None},
        {"qth": None, "address": None, "gridsquare": None}, {"qsoDate": "2026-02-30"},
        {"timeOn": "24:01"}, {"freq": "0"},
    ]:
        expect(request("POST", path, {**fields, **changes, "requestId": str(uuid.uuid4())}, a),
               [400], "invalid QSO input")
    check(True, "new-entry required groups and invalid date/time/frequency rejected")
    expect(request("GET", path + "?page=0", user=a), [400], "invalid pagination")
    expect(request("GET", path, user=b), [403], "cross-instance read")
    expect(request("POST", path, {**fields, "requestId": str(uuid.uuid4())}, b), [403], "cross-instance write")
    for user in [None, outsider]:
        expect(request("GET", API + "/instances", user=user), [401, 403], "anonymous/unprivileged list")
        expect(request("POST", path, fields, user), [401, 403], "anonymous/unprivileged write")
    for user in [None, outsider, a, b]:
        for resource, object_id in [("callsigninstances", aid),
                                    ("activities", ia["defaultActivity"]["activityId"]), ("qsos", qso["qsoId"])]:
            for suffix in ["", "/" + object_id]:
                expect(request("GET", STORE + "/" + resource + suffix, user=user), [401, 403], "generic Extension read")
            expect(request("POST", STORE + "/" + resource, {}, user), [401, 403], "generic Extension write")
            expect(request("PUT", STORE + "/" + resource + "/" + object_id, {}, user), [401, 403], "generic Extension update")
    check(True, "anonymous, unprivileged and other-owner access denied; generic CRUD cannot bypass")
    for resource, object_id in [("callsigninstances", aid),
                                ("activities", ia["defaultActivity"]["activityId"]), ("qsos", qso["qsoId"])]:
        resource_path = STORE + "/" + resource
        expect(request("POST", resource_path, {}, admin), [403], "superadmin generic create")
        expect(request("PUT", resource_path + "/" + object_id, {}, admin), [403], "superadmin generic update")
        expect(request("PATCH", resource_path + "/" + object_id, "[]", admin,
                       "application/json-patch+json"), [403], "superadmin generic patch")
        expect(request("DELETE", resource_path + "/" + object_id, user=admin), [403], "superadmin generic delete")
    check(True, "registered write guard blocks superadmin generic POST/PUT/PATCH/DELETE")
    admin_list = expect(request("GET", path, user=admin), [200], "superadmin controlled query")
    check(admin_list["items"] == [qso], "superadmin controlled query sees persisted record")
    state["persistence"] = {"instance": ia, "qso": qso}
    save(state)
    result = {"checkedAt": datetime.now(timezone.utc).isoformat(), "passed": passes,
              "instanceId": aid, "qsoId": qso["qsoId"]}
    (ROOT / ".dev" / "m0-smoke-result.json").write_text(
        json.dumps(result, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def verify_restart(state):
    fixture = state["persistence"]
    saved = fixture["instance"]
    actual = expect(request("GET", API + "/instances/" + saved["callsignId"], user=state["m0-owner-a"]),
                    [200], "instance after restart")
    assert actual == saved, "instance or default activity changed after restart"
    actual_qsos = expect(request("GET", API + "/instances/" + saved["callsignId"] + "/qsos",
                                user=state["m0-owner-a"]), [200], "QSO after restart")
    assert actual_qsos["items"] == [fixture["qso"]], "QSO changed after restart"
    print("PASS: restart preserves instance, default activity, QSO IDs and all saved fields")


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=["init", "install", "test", "verify-restart"])
    parser.add_argument("--jar", type=Path, default=ROOT / "build/libs/qsl-management-3.0.0-m1.5.jar")
    args = parser.parse_args()
    if args.command == "init":
        initialize()
        return
    state = json.loads(STATE.read_text(encoding="utf-8"))
    assert state["base"] == BASE, "This fixture is only for the isolated M0 environment"
    if args.command == "install":
        install(state, args.jar)
    elif args.command == "test":
        smoke(state)
    else:
        verify_restart(state)


if __name__ == "__main__":
    main()
