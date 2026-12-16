"""FUT-10 recovery experiment, confined to labelled localhost:8098 fixtures.

Run only after fut10_http.py has completed. The source container/volume and both
original archives are retained. There is no container/volume deletion operation.

An explicitly labelled *account fixture* is derived from a native source backup:
all QSL Extension objects are omitted and only plugin JARs are copied from its
workdir. It constructs an empty QSL target with identical fictitious Halo account
identities; it is NOT evidence that an edited archive is a supported user-facing
native backup. The original QSL ZIP is imported unchanged through ordinary APIs.
One target-only fictitious account is created with a new native identity to
exercise mismatch alongside the preserved-account positive case. If native
deletion is stranded by restored device state, a replacement empty fixture may
omit only that account and its native dependants; prior targets remain retained.

Phases are separate commands so a human can inspect each boundary:
  python tools/fut10_recovery.py capture
  python tools/fut10_recovery.py target
  python tools/fut10_recovery.py restore
  python tools/fut10_recovery.py restart
  python tools/fut10_recovery.py verify
No SMTP configuration, email-code request or real email is performed.
"""

from __future__ import annotations

import argparse
import base64
from datetime import datetime, timezone
import hashlib
import json
from pathlib import Path, PurePosixPath
import secrets
import time
import uuid
from urllib.parse import quote, urlencode
from urllib.request import Request
import zipfile

import fut10_env as env

BASE = "http://127.0.0.1:8098"
ROOT_PRIVATE = env.PRIVATE
RECOVERY = ROOT_PRIVATE / "recovery"
STATE = RECOVERY / "state.json"
SOURCE = RECOVERY / "source-environment.json"
SOURCE_CREDS = RECOVERY / "source-credentials.json"
TARGET = RECOVERY / "target-environment.json"
TARGET_CREDS = RECOVERY / "target-credentials.json"
CANONICAL_POINTER = env.POINTER
CANONICAL_CREDS = env.CREDENTIALS
HTTP_STATE = ROOT_PRIVATE / "http-state.json"
API = "/apis/console.api.qsl.halo.run/v1alpha1"
UC = "/apis/uc.api.qsl.halo.run/v1alpha1"
PUBLIC = "/apis/api.qsl.halo.run/v1alpha1/registration-invitation"
NATIVE_BACKUPS = "/apis/migration.halo.run/v1alpha1/backups"
NATIVE_MIGRATION = "/apis/console.api.migration.halo.run/v1alpha1"
NATIVE_CONSOLE = "/apis/api.console.halo.run/v1alpha1"
SAFE_KINDS = {"SharedProfile", "ProfileClaim", "SelfProfileSettings", "RegistrationInvitation",
              "InvitationRegistration", "InvitationRevocationCommand", "DailyAudit", "AuditRetention"}


def now():
    return datetime.now(timezone.utc).isoformat()


def read(path):
    return env.read(path)


def save(path, value):
    env.write(path, value)


def digest(path):
    with Path(path).open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def state():
    result = read(STATE)
    assert result["base"] == BASE and result["runId"] == read(HTTP_STATE)["runId"]
    return result


def bind(profile):
    assert profile in ("source", "target")
    env.POINTER = SOURCE if profile == "source" else TARGET
    env.CREDENTIALS = SOURCE_CREDS if profile == "source" else TARGET_CREDS
    env.PRIVATE = RECOVERY / (profile + "-sessions")
    env.PRIVATE.mkdir(parents=True, exist_ok=True)
    p, info = env.target()
    assert p["base"] == BASE
    if SOURCE.exists() and profile == "target":
        assert p["container"] != read(SOURCE)["container"] and p["volume"] != read(SOURCE)["volume"]
    return p, info


def active(profile):
    p, info = bind(profile)
    assert info["State"]["Running"], "Required fixture is not running"
    other = TARGET if profile == "source" else SOURCE
    if other.exists():
        other_info = json.loads(env.docker("inspect", read(other)["container"]))[0]
        assert not other_info["State"]["Running"], "Other 8098 fixture must be stopped"
    return p


def check(condition, label):
    if not condition:
        raise AssertionError(label)
    value = state()
    if label not in value["checks"]:
        value["checks"].append(label)
        save(STATE, value)
    print("PASS:", label, flush=True)


def headers(client, public=False):
    session = client.call("GET", PUBLIC + "/session" if public else UC + "/self-profile-session")
    return {"X-QSL-Self-CSRF": session["token"], "Origin": BASE, "Sec-Fetch-Site": "same-origin"}


def poll(client, job_id, expected, timeout=600):
    end = time.monotonic() + timeout
    while time.monotonic() < end:
        detail = client.call("GET", API + "/backups/" + job_id)
        if detail["job"]["state"] in expected:
            return detail
        if detail["job"]["state"] in ("FAILED", "PAUSED"):
            save(RECOVERY / "last-backup-failure.json", detail)
            raise RuntimeError("Backup operation paused/failed; inspect private failure record")
        time.sleep(.5)
    raise TimeoutError("Backup still pending; keep the original job")


def download(client, path, destination):
    assert path.startswith("/") and not path.startswith("//")
    if destination.exists():
        return
    request = Request(BASE + path, headers={"X-Requested-With": "XMLHttpRequest"})
    # Each phase records its job before downloading; an interrupted partial file
    # is detected by size/hash checks, never silently treated as a complete ZIP.
    with client.opener.open(request, timeout=180) as response, destination.open("xb") as output:
        assert response.status == 200
        for chunk in iter(lambda: response.read(65536), b""):
            output.write(chunk)


def plugin_backup(client, label):
    folder = RECOVERY / label
    folder.mkdir(parents=True, exist_ok=True)
    job_path = folder / "job.json"
    if not job_path.exists():
        save(job_path, client.call("POST", API + "/backups"))
    detail = poll(client, read(job_path)["id"], {"READY"})
    save(job_path, detail["job"])
    path = folder / "backup.zip"
    download(client, API + "/backups/" + detail["job"]["id"] + "/download", path)
    assert path.stat().st_size == detail["job"]["size"] and digest(path) == detail["job"]["sha256"]
    return path


def plugin_records(path):
    with zipfile.ZipFile(path) as archive:
        assert archive.testzip() is None
        manifest = json.loads(archive.read("manifest.json"))
        assert manifest["format"] == 3 and not manifest["attachments"], "Only the file-free FUT-10 fixture is accepted"
        result = {}
        for record in manifest["records"]:
            body = archive.read(record["path"])
            assert len(body) == record["size"] and hashlib.sha256(body).hexdigest() == record["sha256"]
            value = json.loads(body)
            if record["kind"] == "EquipmentModel":
                # The own-profile privacy check needs one approved equipment model.
                # Permit exactly that request-derived fixture, not other business models.
                owner = read(SOURCE_CREDS)["admin"]["name"]
                request_id = read(HTTP_STATE)["requests"]["private-rig"]
                model_id = "model-" + str(uuid.UUID(bytes=hashlib.md5(
                    (owner + ":" + request_id).encode("utf-8")).digest(), version=3))
                spec = value["spec"]
                assert record["name"] == model_id and value["metadata"]["name"] == model_id
                assert (spec["category"] == "RIG" and spec["model"] == "FUT10 private rig"
                        and spec["source"] == "FUT-10 test-only model" and spec["createdBy"] == owner
                        and spec["review"] == "APPROVED" and not spec["deleted"]
                        and not spec.get("brand") and not spec["aliases"])
            else:
                assert record["kind"] in SAFE_KINDS, "Unexpected non-FUT-10 business data; stop before switching environments"
            key = (record["kind"], record["name"])
            assert key not in result
            result[key] = value
    return result


def native_backup(client):
    folder = RECOVERY / "source-native"
    folder.mkdir(parents=True, exist_ok=True)
    job_path = folder / "job.json"
    if not job_path.exists():
        request = {"apiVersion": "migration.halo.run/v1alpha1", "kind": "Backup",
                   "metadata": {"name": "fut10-recovery-" + secrets.token_hex(8)}, "spec": {"format": "zip"}}
        save(job_path, client.call("POST", NATIVE_BACKUPS, request, expected=(200, 201)))
    name = read(job_path)["metadata"]["name"]
    end = time.monotonic() + 600
    while time.monotonic() < end:
        job = client.call("GET", NATIVE_BACKUPS + "/" + name)
        save(job_path, job)
        phase = job.get("status", {}).get("phase")
        if phase == "SUCCEEDED":
            break
        if phase == "FAILED":
            raise RuntimeError("Native fixture capture failed; inspect private job")
        time.sleep(1)
    else:
        raise TimeoutError("Native backup still pending")
    filename = job["status"]["filename"]
    assert Path(filename).name == filename and filename.endswith(".zip")
    path = folder / "backup.zip"
    download(client, NATIVE_MIGRATION + "/backups/" + quote(name, safe="") + "/files/" + quote(filename, safe=""), path)
    assert path.stat().st_size == job["status"]["size"]
    return path


def account_fixture(source, excluded_account=None):
    destination = RECOVERY / "empty-qsl-account-fixture.zip"
    source_hash = digest(source)
    with zipfile.ZipFile(source) as archive:
        assert archive.testzip() is None
        stores = json.loads(archive.read("extensions.data"))
        kept, omitted, omitted_account_records = [], [], []
        for store in stores:
            value = json.loads(base64.b64decode(store["data"], validate=True))
            group = value.get("apiVersion", "").split("/")[0]
            if group == "qsl-management-v3.bi1kbu.com":
                omitted.append({"kind": value["kind"], "name": value["metadata"]["name"]})
                continue
            assert group != "qsl-management.bi1kbu.com", "Unexpected legacy data in FUT-10 fixture"
            if value.get("kind") == "User":
                name = value["metadata"]["name"]
                email = value.get("spec", {}).get("email")
                system_email = {"anonymousUser": "anonymous@example.com", "ghost": "ghost@example.com"}.get(name)
                if system_email:
                    # Exact disabled built-ins from Halo v2.27.2 extensions/user.yaml.
                    assert email == system_email and value["spec"]["disabled"] is True
                    assert value["metadata"].get("labels", {}).get("halo.run/hidden-user") == "true"
                    assert "system-protection" in value["metadata"].get("finalizers", [])
                else:
                    assert name.startswith("fut10"), "Non-fixture account; stop"
                    assert not email or email.endswith("@example.invalid"), "Non-fixture email; stop"
            if excluded_account:
                assert excluded_account == read(HTTP_STATE)["users"]["charlie"]["name"]
                spec = value.get("spec", {})
                kind = value.get("kind")
                account_record = ((kind == "User" and value["metadata"]["name"] == excluded_account)
                    or (kind == "Device" and spec.get("principalName") == excluded_account)
                    or (kind in ("RememberMeToken", "PersonalAccessToken", "UserConnection")
                        and spec.get("username") == excluded_account)
                    or (kind == "Notification" and spec.get("recipient") == excluded_account)
                    or (kind == "Subscription" and spec.get("subscriber", {}).get("name") == excluded_account))
                if kind == "RoleBinding" and any(item.get("name") == excluded_account
                        and item.get("kind") == "User" for item in value.get("subjects", [])):
                    assert len(value["subjects"]) == 1, "Do not alter shared role bindings in a fixture"
                    account_record = True
                if account_record:
                    omitted_account_records.append({"kind": kind, "name": value["metadata"]["name"]})
                    continue
            kept.append(store)
        assert omitted and kept
        jar_entries = []
        for item in archive.infolist():
            path = PurePosixPath(item.filename)
            assert not path.is_absolute() and ".." not in path.parts
            # Never restore qsl-backups, task files, credentials, or arbitrary
            # workdir content. Only ordinary plugin JARs are necessary here.
            if item.filename.startswith("workdir/plugins/") and item.filename.endswith(".jar") and not item.is_dir():
                jar_entries.append(item)
        assert jar_entries, "Native fixture must include the installed ordinary plugin JAR"
        with zipfile.ZipFile(destination, "x", zipfile.ZIP_DEFLATED) as target:
            target.writestr("extensions.data", json.dumps(kept, ensure_ascii=False).encode("utf-8"))
            for item in jar_entries:
                target.writestr(item.filename, archive.read(item.filename))
    assert digest(source) == source_hash
    save(RECOVERY / "account-fixture.json", {
        "purpose": "TEST FIXTURE ONLY: empty QSL target preserving selected fictitious Halo account identities; not a native full-site restore acceptance result",
        "omittedAccount": excluded_account,
        "sourceSha256": source_hash, "fixtureSha256": digest(destination), "omittedQslRecords": omitted,
        "omittedAccountRecords": omitted_account_records,
        "copiedWorkdirFiles": [item.filename for item in jar_entries], "createdAt": now(),
    })
    return destination


def replacement_target():
    value = state()
    assert value.get("nativeFixtureRestored") and not value.get("restoreId")
    assert value.get("requeuedSourceDevice") and not value.get("fixtureMismatchAccountOmitted")
    p = active("target")
    client = env.admin()
    assert client.call("GET", API + "/profile-claims?size=1")["total"] == 0
    env.docker("stop", "--time", "30", p["container"])
    previous = RECOVERY / "prior-target-account-deletion"
    previous.mkdir(exist_ok=False)
    save(previous / "state.json", value)
    for path in (TARGET, TARGET_CREDS, RECOVERY / "empty-qsl-account-fixture.zip", RECOVERY / "account-fixture.json"):
        path.rename(previous / path.name)
    fixture = account_fixture(RECOVERY / "source-native/backup.zip", value["mismatchedAccount"]["username"])
    value["priorTargetAttempt"] = {"container": p["container"], "volume": p["volume"],
        "retained": True, "reason": "restored already-deleting Device did not reconcile after unchanged PUT; no forced finalizer removal"}
    for key in ("nativeFixtureStarted", "nativeFixtureRestored", "targetContainer", "recreateStarted", "requeuedSourceDevice"):
        value.pop(key, None)
    value["fixtureMismatchAccountOmitted"] = True
    value["fixtureSha256"] = digest(fixture)
    save(STATE, value)
    print("PASS: retained prior target and prepared a separately labelled account fixture without charlie", flush=True)


def capture():
    source_http = read(HTTP_STATE)
    assert source_http["base"] == BASE and "final-readback" in source_http["completed"] and not source_http.get("failure"), "Finish HTTP checks first"
    RECOVERY.mkdir(parents=True, exist_ok=True)
    if not STATE.exists():
        env.target()
        save(SOURCE, read(CANONICAL_POINTER))
        save(SOURCE_CREDS, read(CANONICAL_CREDS))
        save(RECOVERY / "source-deployment.json", read(ROOT_PRIVATE / "deployment.json"))
        save(STATE, {"base": BASE, "runId": source_http["runId"], "checks": [], "createdAt": now()})
    active("source")
    client = env.admin()
    plugin = client.call("GET", env.PLUGIN)
    deployment = read(ROOT_PRIVATE / "deployment.json")
    assert plugin["spec"]["version"] == deployment["version"] and plugin.get("status", {}).get("phase") == "STARTED"
    assert deployment["base"] == BASE
    instances = client.call("GET", API + "/instances")
    assert not instances["items"] and not instances["incompleteItems"], "Unexpected business instances"
    qsl = plugin_backup(client, "source-qsl")
    records = plugin_records(qsl)
    matched_id = source_http["claims"]["alice-reclaim"]
    mismatched_id = source_http["claims"]["charlie"]
    claims = [records[("ProfileClaim", key)] for key in (matched_id, mismatched_id)]
    assert all(value["state"] == "APPROVED" and not value.get("pendingAudit") for value in claims)
    used = [value for (kind, _), value in records.items() if kind == "RegistrationInvitation" and value.get("usedAt")]
    unused = [value for (kind, _), value in records.items() if kind == "RegistrationInvitation" and not value.get("usedAt") and not value.get("revokedAt")]
    assert len(used) >= 2 and unused, "Expected completed signup history and an active unused code"
    for claim in claims:
        account = claim["spec"]["account"]
        user = client.call("GET", "/api/v1alpha1/users/" + account["username"])
        assert user["metadata"]["creationTimestamp"] == account["createdAt"] and not user["spec"].get("disabled", False)
    native = native_backup(client)
    fixture = RECOVERY / "empty-qsl-account-fixture.zip"
    if not fixture.exists():
        account_fixture(native)
    metadata = read(RECOVERY / "account-fixture.json")
    assert metadata["sourceSha256"] == digest(native) and metadata["fixtureSha256"] == digest(fixture)
    value = state()
    value.update(sourceQslSha256=digest(qsl), sourceNativeSha256=digest(native), fixtureSha256=digest(fixture),
                 version=deployment["version"], candidateSha256=deployment["sha256"],
                 matchedClaim=matched_id, mismatchedClaim=mismatched_id,
                 matchedAccount=claims[0]["spec"]["account"], mismatchedAccount=claims[1]["spec"]["account"],
                 usedInvitations=[item["metadata"]["name"] for item in used],
                 unusedInvitations=[item["metadata"]["name"] for item in unused], capturedAt=now())
    save(STATE, value)
    check(True, "source QSL/native archives captured unchanged; account-only empty-QSL fixture prepared separately")


def multipart(path):
    boundary = "fut10-recovery-" + secrets.token_hex(12)
    prefix = (f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="fixture.zip"\r\n'
              'Content-Type: application/zip\r\n\r\n').encode("ascii")
    suffix = f"\r\n--{boundary}--\r\n".encode("ascii")
    def content():
        yield prefix
        with path.open("rb") as stream:
            yield from iter(lambda: stream.read(65536), b"")
        yield suffix
    return content(), {"Content-Type": "multipart/form-data; boundary=" + boundary,
                       "Content-Length": str(len(prefix) + path.stat().st_size + len(suffix)),
                       "X-Requested-With": "XMLHttpRequest"}


def target():
    value = state()
    assert value.get("capturedAt"), "Capture and inspect source first"
    fixture = RECOVERY / "empty-qsl-account-fixture.zip"
    assert digest(fixture) == value["fixtureSha256"]
    source, source_info = bind("source")
    if source_info["State"]["Running"]:
        env.docker("stop", "--time", "30", source["container"])
    if not TARGET.exists():
        # setup is bound to separate pointer/credentials paths. Its new random
        # name/volume/network retain the same strict qsl.fut10 label and 8098 guard.
        env.POINTER, env.CREDENTIALS = TARGET, TARGET_CREDS
        env.PRIVATE = RECOVERY / "target-sessions"
        env.setup()
    else:
        _, info = bind("target")
        if not info["State"]["Running"]:
            env.docker("start", info["Name"].lstrip("/"))
        env.health()
    p = active("target")
    client = env.admin()
    value = state()
    if not value.get("nativeFixtureRestored"):
        assert not value.get("nativeFixtureStarted"), "Previous native fixture attempt needs inspection; no automatic destructive retry"
        value.update(nativeFixtureStarted=now(), targetContainer=p["container"])
        save(STATE, value)
        body, request_headers = multipart(fixture)
        request = Request(BASE + NATIVE_MIGRATION + "/restorations", data=body, headers=request_headers, method="POST")
        with client.opener.open(request, timeout=600) as response:
            assert response.status == 200
            response.read()
        env.docker("restart", "--time", "30", p["container"])
        env.health()
        # The native account fixture now contains the source's fictitious admin.
        save(RECOVERY / "target-credentials-before-fixture.json", read(TARGET_CREDS))
        save(TARGET_CREDS, read(SOURCE_CREDS))
        client = env.admin()
        end = time.monotonic() + 180
        while time.monotonic() < end:
            status, plugin = client.raw("GET", env.PLUGIN)
            if (status == 200 and plugin.get("status", {}).get("phase") == "STARTED"
                    and plugin["spec"]["version"] == value["version"] and client.raw("GET", API + "/instances")[0] == 200):
                break
            time.sleep(1)
        else:
            raise TimeoutError("Candidate plugin failed to start from account fixture")
        instances = client.call("GET", API + "/instances")
        assert not instances["items"] and not instances["incompleteItems"]
        assert client.call("GET", API + "/profile-claims?size=1")["total"] == 0
        for key in ("matchedAccount", "mismatchedAccount"):
            account = value[key]
            if key == "mismatchedAccount" and value.get("fixtureMismatchAccountOmitted"):
                assert client.raw("GET", "/api/v1alpha1/users/" + account["username"])[0] == 404
                continue
            user = client.call("GET", "/api/v1alpha1/users/" + account["username"])
            assert user["metadata"]["creationTimestamp"] == account["createdAt"]
        value["nativeFixtureRestored"] = now()
        save(STATE, value)
    # Keep the source pointer/credentials in recovery/, make the verified target
    # the normal helper's current environment only after successful fixture load.
    save(CANONICAL_POINTER, read(TARGET))
    save(CANONICAL_CREDS, read(TARGET_CREDS))
    save(ROOT_PRIVATE / "deployment.json", {"base": BASE, "version": value["version"],
         "sha256": value["candidateSha256"], "phase": "STARTED", "at": now(),
         "source": "FUT-10 empty-QSL account fixture; source deployment preserved in recovery state"})
    check(True, "new empty target keeps source account identities; source container and volume retained")


def recreate_target_account(client):
    value = state()
    expected = value["mismatchedAccount"]
    source_http = read(HTTP_STATE)
    credential = source_http["users"]["charlie"]
    assert credential["name"] == expected["username"] and credential["name"].startswith("fut10")
    path = "/api/v1alpha1/users/" + credential["name"]
    if not value.get("recreatedAccount"):
        status, user = client.raw("GET", path)
        if not value.get("recreateStarted"):
            if value.get("fixtureMismatchAccountOmitted"):
                assert status == 404
            else:
                assert status == 200 and user["metadata"]["creationTimestamp"] == expected["createdAt"]
            assert client.call("GET", API + "/profile-claims?size=1")["total"] == 0
            value["recreateStarted"] = now()
            save(STATE, value)
            if not value.get("fixtureMismatchAccountOmitted"):
                client.call("DELETE", path, expected=(200, 202))
        if status == 200 and user["metadata"]["creationTimestamp"] == expected["createdAt"]:
            requeue_restored_deleting_device(client, credential["name"])
            end = time.monotonic() + 180
            while time.monotonic() < end:
                status, user = client.raw("GET", path)
                if status == 404:
                    break
                assert status == 200
                time.sleep(.5)
            else:
                raise TimeoutError("Native account deletion pending; no forced deletion")
        if status == 404:
            client.call("POST", NATIVE_CONSOLE + "/users", {**credential, "displayName": "FUT-10 recreated identity",
                        "email": credential["name"] + "@example.invalid",
                        "annotations": {"qsl.halo.run/fut10-fixture": source_http["runId"]}}, expected=(200, 201))
        client.call("POST", NATIVE_CONSOLE + "/users/" + credential["name"] + "/permissions", {"roles": ["guest"]})
        user = client.call("GET", path)
        assert user["metadata"]["creationTimestamp"] != expected["createdAt"]
        assert user["metadata"].get("annotations", {}).get("qsl.halo.run/fut10-fixture") == source_http["runId"]
        value = state()
        value["recreatedAccount"] = {"username": credential["name"], "createdAt": user["metadata"]["creationTimestamp"]}
        save(STATE, value)
    else:
        user = client.call("GET", path)
        assert user["metadata"]["creationTimestamp"] == value["recreatedAccount"]["createdAt"]


def requeue_restored_deleting_device(client, username):
    value = state()
    if value.get("requeuedSourceDevice"):
        return
    # Halo 2.27.2 DeviceReconciler does not sync existing objects on startup.
    # A source Device already pending deletion can therefore strand native user
    # deletion after the account fixture restore. Re-submit its unchanged value
    # to trigger the normal reconciler; never remove finalizers ourselves.
    path = "/apis/security.halo.run/v1alpha1/devices"
    devices = client.call("GET", path + "?size=1000")
    assert devices["total"] <= 1000
    pending = [item for item in devices["items"] if item["spec"]["principalName"] == username
               and item["metadata"].get("deletionTimestamp")]
    if not pending:
        return
    assert len(pending) == 1, "Unexpected deleting devices; inspect fixture before proceeding"
    device = pending[0]
    with zipfile.ZipFile(RECOVERY / "source-native/backup.zip") as archive:
        source_objects = [json.loads(base64.b64decode(item["data"], validate=True))
                          for item in json.loads(archive.read("extensions.data"))]
    original = next(item for item in source_objects if item.get("kind") == "Device"
                    and item["metadata"]["name"] == device["metadata"]["name"])
    assert original["spec"] == device["spec"]
    assert original["metadata"].get("deletionTimestamp") == device["metadata"]["deletionTimestamp"]
    assert device["metadata"]["finalizers"] == original["metadata"]["finalizers"] == ["device-protection"]
    client.call("PUT", path + "/" + device["metadata"]["name"], device)
    value["requeuedSourceDevice"] = {"name": device["metadata"]["name"], "owner": username,
                                    "at": now(), "finalizersRemovedManually": False,
                                    "reason": "native fixture restored already-deleting Device; unchanged PUT triggers Halo reconciler"}
    save(STATE, value)


def restore():
    active("target")
    value = state()
    assert value.get("nativeFixtureRestored")
    client = env.admin()
    if not value.get("restoreId"):
        recreate_target_account(client)
        value = state()
        qsl = RECOVERY / "source-qsl/backup.zip"
        assert digest(qsl) == value["sourceQslSha256"] and qsl.stat().st_size < 16 * 1024 * 1024
        overview = client.call("GET", API + "/backups")
        assert not overview["maintaining"]
        policy = next(item for item in overview["policies"] if item["name"] == "default-policy")
        # Small fixed test fixture; product upload itself remains streaming.
        imported = client.call("POST", API + "/backups/import?" + urlencode({"policyName": policy["name"]}),
                               qsl.read_bytes(), media="application/zip")
        value["restoreId"] = imported["id"]
        save(STATE, value)
    detail = poll(client, value["restoreId"], {"READY", "COMPLETED"})
    if detail["job"]["state"] == "READY":
        preview = detail["preview"]
        checks = {item["claimId"]: item for item in preview["profileClaims"]}
        assert checks[value["matchedClaim"]]["account"]["matches"] is True
        assert checks[value["mismatchedClaim"]]["account"]["matches"] is False
        assert preview["detachAccounts"] is False and not preview["missingAttachments"]
        save(RECOVERY / "plugin-restore-preflight.json", detail)
        client.call("POST", API + "/backups/" + value["restoreId"] + "/restore",
                    {"detachAccounts": False, "confirmMissingFiles": False})
        detail = poll(client, value["restoreId"], {"COMPLETED"})
    save(RECOVERY / "plugin-restore-result.json", detail)
    check(detail["job"]["completed"] == detail["job"]["total"], "unchanged QSL ZIP restored via public maintenance APIs with independent claim identity decisions")


def restart():
    p = active("target")
    value = state()
    assert not value.get("verifiedAt"), "Restart before the first readback verification"
    client = env.admin()
    detail = client.call("GET", API + "/backups/" + value["restoreId"])
    assert detail["job"]["state"] == "COMPLETED", "Finish plugin restore before restarting"
    before = env.target()[1]["State"]["StartedAt"]
    env.docker("restart", "--time", "30", p["container"])
    env.health()
    client = env.admin()
    end = time.monotonic() + 180
    while time.monotonic() < end:
        code, plugin = client.raw("GET", env.PLUGIN)
        if (code == 200 and plugin.get("status", {}).get("phase") == "STARTED"
                and plugin["spec"]["version"] == value["version"]):
            break
        time.sleep(1)
    else:
        raise TimeoutError("Candidate plugin did not start after plugin recovery restart")
    after = env.target()[1]["State"]["StartedAt"]
    assert before != after
    value["postRestoreRestart"] = {"container": p["container"], "beforeStartedAt": before,
                                   "afterStartedAt": after, "checkedAt": now()}
    save(STATE, value)
    check(True, "restored target normally restarted after QSL independent recovery")


def verify():
    active("target")
    value = state()
    assert value.get("postRestoreRestart"), "Restart restored target before readback verification"
    client = env.admin()
    detail = client.call("GET", API + "/backups/" + value["restoreId"])
    assert detail["job"]["state"] == "COMPLETED"
    source_records = plugin_records(RECOVERY / "source-qsl/backup.zip")
    target_zip = plugin_backup(client, "target-qsl-readback")
    restored = plugin_records(target_zip)
    matching = restored[("ProfileClaim", value["matchedClaim"])]
    mismatch = restored[("ProfileClaim", value["mismatchedClaim"])]
    check(matching["state"] == "APPROVED" and matching["businessRevision"] == source_records[("ProfileClaim", value["matchedClaim"])]["businessRevision"],
          "matching username and creation timestamp preserve approved claim")
    check(mismatch["state"] == "REVOKED" and "重新申请" in mismatch["reviewReason"], "recreated same-name account cannot inherit source claim")
    for key in value["unusedInvitations"]:
        item = restored[("RegistrationInvitation", key)]
        check(bool(item.get("revokedAt")) and item["revokedReason"] == "备份恢复后邀请码失效", "restored unused invitation permanently invalid: " + key)
    for key in value["usedInvitations"]:
        before, after = source_records[("RegistrationInvitation", key)], restored[("RegistrationInvitation", key)]
        check(all(before.get(field) == after.get(field) for field in ("spec", "usedAt", "usedBy", "registrationId")), "used sponsorship history preserved: " + key)
    source_http = read(HTTP_STATE)
    matched_client = env.Client(source_http["users"]["alice"])
    matched_client.call("GET", UC + "/profiles/" + value["matchedClaim"])
    check(True, "matching claimant can maintain own profile after restore")
    mismatched_client = env.Client(source_http["users"]["charlie"])
    mismatched_client.call("GET", UC + "/profile-claims?size=100")
    check(True, "recreated guest retains normal UC self-service access before old-claim denial check")
    status, _ = mismatched_client.raw("GET", UC + "/profiles/" + value["mismatchedClaim"])
    check(status in (403, 404), "recreated user is denied old profile through live UC API")
    outsider = env.Client()
    tokens = {item["id"]: item["token"] for item in source_http["invitations"].values() if item.get("id")}
    for key in value["unusedInvitations"]:
        assert key in tokens
        status, _ = outsider.raw("POST", PUBLIC + "/context", {"token": tokens[key]}, headers=headers(outsider, True))
        check(status == 409, "old unused bearer link rejected after restore: " + key)
    used_listing = matched_client.call("GET", UC + "/registration-invitations?size=100")
    used_views = {item["id"] for item in used_listing["items"] if item["state"] == "USED"}
    check(set(value["usedInvitations"]).issubset(used_views), "matched sponsor sees retained used-code history through UC API")
    instances = client.call("GET", API + "/instances")
    check(not instances["items"] and not instances["incompleteItems"], "recovery creates no callsign business instances")
    check(digest(RECOVERY / "source-qsl/backup.zip") == value["sourceQslSha256"]
          and digest(RECOVERY / "source-native/backup.zip") == value["sourceNativeSha256"], "both source archives remain byte-identical")
    check(not json.loads(env.docker("inspect", read(SOURCE)["container"]))[0]["State"]["Running"], "source container remains stopped and retained")
    value = state()
    value["verifiedAt"] = now()
    save(STATE, value)
    save(RECOVERY / "evidence.json", {"base": BASE, "runId": value["runId"], "verifiedAt": value["verifiedAt"],
         "checks": value["checks"], "sourceQslSha256": value["sourceQslSha256"], "sourceNativeSha256": value["sourceNativeSha256"],
         "fixturePurpose": read(RECOVERY / "account-fixture.json")["purpose"], "targetQslSha256": digest(target_zip),
         "postRestoreRestart": value["postRestoreRestart"],
         "fixtureDeviceRequeue": value.get("requeuedSourceDevice"),
         "priorTargetAttempt": value.get("priorTargetAttempt"),
         "sourcePreserved": True, "actualEmailSent": False, "notVerified": ["browser visual checks", "general native full-site restore"]})
    print("PASS: FUT-10 plugin recovery; target remains current on 8098", flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("phase", choices=("capture", "replacement-target", "target", "restore", "restart", "verify"))
    arguments = parser.parse_args()
    assert env.BASE == BASE
    {"capture": capture, "replacement-target": replacement_target, "target": target,
     "restore": restore, "restart": restart, "verify": verify}[arguments.phase]()
