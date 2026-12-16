"""Bounded HTTP role-revision checks using the existing M2-01 synthetic fixture.

Run `versions` against the current package, or `all` only after installing the final
package containing the final role-revision fixes. Does not provision users,
install plugins, restart Halo, or modify original M0 users/plugin role templates.
Only the fixture's m201 custom Role and its existing m201 RoleBinding are changed.
Role metadata version changes preserve grants; real declared rule/dependency changes
invalidate them. RoleBinding version changes still require explicit renewal.
Credentials are loaded by shared helpers; evidence stays in ignored .dev files.
"""

import argparse
from copy import deepcopy
from datetime import datetime, timezone
import json
import sys
import time
import uuid
from urllib.parse import quote

from m0_smoke import BASE, ROOT, STATE
from m1_01_smoke import write_json
from m2_01_smoke import (CHECKS, FIXTURE, OPERATOR_ROLE, call, check, current_grant,
                          denied, edit_grant, roles_require_regrant)


NATIVE = "/api/v1alpha1"
MARKER = "qsl.halo.run/m201-role-revision-probe"


def object_path(resource, name):
    return NATIVE + "/" + resource + "/" + quote(name, safe="")


def stable_role(path, admin):
    """Allow native dependency reconciliation to finish; never retry a mutation."""
    previous = None
    for _ in range(12):
        role = call("GET", path, user=admin, label="read synthetic role reconciliation")
        current = role["metadata"]["version"]
        if previous == current:
            return role
        previous = current
        time.sleep(0.5)
    raise AssertionError("synthetic role did not reach a stable native version")


def creation_document(role):
    metadata = role["metadata"]
    return {"apiVersion": role["apiVersion"], "kind": "Role",
            "metadata": {field: deepcopy(metadata[field]) for field in ("name", "labels", "annotations")
                         if field in metadata}, "rules": deepcopy(role.get("rules", []))}


def grant_state(base, owner, target, effective):
    value = current_grant(base, owner, target["name"])
    check(value["effective"] is effective, "grant effectiveness matches current native role identity")
    return value


def renew(base, owner, target):
    value = current_grant(base, owner, target["name"])
    value = edit_grant(base, owner, value, active=True)
    check(value["effective"], "explicit grant renewal is effective")
    call("GET", base, user=target, label="explicit renewal restores existing account access")
    return value


def invalidate(base, owner, target, label):
    denied("GET", base, None, target, label)
    return grant_state(base, owner, target, False)


def version_changes(base, owner, target, admin, role_path, binding_path, evidence):
    renew(base, owner, target)
    for resource, path in (("Role", role_path), ("RoleBinding", binding_path)):
        before = call("GET", path, user=admin, label="read dedicated " + resource)
        changed = deepcopy(before)
        changed["metadata"]["annotations"] = dict(changed["metadata"].get("annotations") or {})
        changed["metadata"]["annotations"][MARKER] = uuid.uuid4().hex
        call("PUT", path, changed, admin, label="adjust dedicated " + resource + " metadata")
        after = stable_role(path, admin) if resource == "Role" else call(
            "GET", path, user=admin, label="read adjusted dedicated RoleBinding")
        check(after["metadata"]["version"] != before["metadata"]["version"],
              resource + " metadata edit advances its real native version")
        if resource == "Role":
            call("GET", base, user=target, label="Role metadata version alone preserves shared access")
            renewed = grant_state(base, owner, target, True)
        else:
            invalidate(base, owner, target, resource + " version invalidates old shared grant")
            renewed = renew(base, owner, target)
        evidence.append({"resource": resource, "name": after["metadata"]["name"],
                         "beforeVersion": before["metadata"]["version"],
                         "afterVersion": after["metadata"]["version"],
                         "renewedGrantVersion": renewed["version"]})


def permission_changes(base, owner, target, admin, role_path, additional_dependency, evidence):
    original = stable_role(role_path, admin)
    dependency_key = "rbac.authorization.halo.run/dependencies"
    original_rules = deepcopy(original.get("rules", []))
    original_dependencies = original["metadata"].get("annotations", {}).get(dependency_key)
    try:
        changed = deepcopy(original)
        changed["rules"] = original_rules + [{"apiGroups": ["qsl-management-v3.bi1kbu.com"],
            "resources": ["callsigninstances"], "verbs": ["get"]}]
        call("PUT", role_path, changed, admin, label="adjust dedicated Role declared policy rule")
        stable_role(role_path, admin)
        invalidate(base, owner, target, "declared Role policy change invalidates old grant")
        renew(base, owner, target)
        changed = call("GET", role_path, user=admin, label="read Role for dependency adjustment")
        dependencies = json.loads(changed["metadata"]["annotations"].get(dependency_key, "[]"))
        assert additional_dependency not in dependencies, "additional dependency must be a new declaration"
        changed["metadata"]["annotations"][dependency_key] = json.dumps(dependencies + [additional_dependency])
        call("PUT", role_path, changed, admin, label="adjust dedicated Role declared dependency")
        stable_role(role_path, admin)
        invalidate(base, owner, target, "declared Role dependency change invalidates old grant")
        renew(base, owner, target)
        evidence.append({"resource": "Role", "declaredRulesAndDependenciesChanged": True})
    finally:
        current = call("GET", role_path, user=admin, label="read dedicated Role for semantic restoration")
        current["rules"] = original_rules
        if original_dependencies is None:
            current["metadata"].setdefault("annotations", {}).pop(dependency_key, None)
        else:
            current["metadata"].setdefault("annotations", {})[dependency_key] = original_dependencies
        call("PUT", role_path, current, admin, label="restore dedicated Role declared permissions")
        stable_role(role_path, admin)
    invalidate(base, owner, target, "restoring declared permissions invalidates last renewed configuration")
    renew(base, owner, target)


def missing_role(base, owner, target, admin, role_path, binding_path, evidence):
    renew(base, owner, target)
    original = stable_role(role_path, admin)
    restore = creation_document(original)
    removed = False
    try:
        call("DELETE", role_path, user=admin, statuses=(200, 202, 204), label="delete dedicated custom Role")
        removed = True
        for _ in range(20):
            role = call("GET", role_path, user=admin, statuses=(200, 404),
                        label="wait for dedicated Role removal")
            if isinstance(role, dict) and role.get("kind") == "Role":
                time.sleep(0.25)
                continue
            break
        else:
            raise AssertionError("dedicated Role was not removed within five seconds")
        # This is the actual dangling-direct-role case, not just an unbound guest.
        binding = call("GET", binding_path, user=admin, label="missing Role keeps existing direct binding")
        check(binding["roleRef"]["name"] == original["metadata"]["name"],
              "missing direct Role remains referenced by the dedicated account")
        value = invalidate(base, owner, target, "missing direct Role cannot retain shared permissions")
        check(value["active"], "missing Role preserves stored active configuration but makes it ineffective")
        call("POST", NATIVE + "/roles", restore, admin, (200, 201),
             "restore first missing custom Role identity")
        stable_role(role_path, admin)
        invalidate(base, owner, target, "recreated Role cannot revive an active old grant")
        renew(base, owner, target)
        # A second bounded removal separately exercises revoke/view with a missing root.
        call("DELETE", role_path, user=admin, statuses=(200, 202, 204),
             label="remove dedicated Role for missing-root revoke")
        for _ in range(20):
            current = call("GET", role_path, user=admin, statuses=(200, 404),
                           label="wait for second dedicated Role removal")
            if isinstance(current, dict) and current.get("kind") == "Role":
                time.sleep(0.25)
                continue
            break
        else:
            raise AssertionError("dedicated Role second removal exceeded five seconds")
        value = invalidate(base, owner, target, "second missing Role invalidates renewed grant")
        revoked = call("POST", base + "/grants/" + value["grantId"] + "/revoke",
                       {"version": value["version"]}, owner, label="revoke grant while direct Role is missing")
        check(not revoked["active"] and not revoked["effective"],
              "missing direct Role still permits owner revoke and returned grant view")
        grant_state(base, owner, target, False)
        evidence.append({"resource": "missing-Role", "name": original["metadata"]["name"],
                         "revokedGrantVersion": revoked["version"]})
    finally:
        # Restore only this dedicated Role's actual definition; never recreate bindings or history.
        if removed:
            current = call("GET", role_path, user=admin, statuses=(200, 404),
                           label="inspect dedicated Role before restoration")
            if not isinstance(current, dict) or current.get("kind") != "Role":
                call("POST", NATIVE + "/roles", restore, admin, (200, 201),
                     "restore dedicated custom Role definition")
            stable_role(role_path, admin)
    # Restoring the same name must neither reverse revocation nor reuse the old grant identity.
    invalidate(base, owner, target, "restored custom Role cannot revive revoked grant")
    renew(base, owner, target)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=("versions", "missing-role", "all"),
                        help="missing-role/all requires the final role-revision implementation")
    args = parser.parse_args()
    state = json.loads(STATE.read_text(encoding="utf-8"))
    fixture = json.loads(FIXTURE.read_text(encoding="utf-8"))
    assert state.get("base") == BASE and fixture.get("base") == BASE, "only isolated 8091 is supported"
    owner, target = fixture["users"]["owner"], fixture["users"]["custom"]
    name = fixture["customRole"]
    assert name.startswith("m201-custom-") and target["name"].startswith("m201-custom-"), "dedicated custom fixture required"
    assert owner["name"].startswith("m201-owner-"), "dedicated owner fixture required"
    role_path = object_path("roles", name)
    # Halo RoleBinding.create(username, role) uses this exact native business name.
    binding_path = object_path("rolebindings", target["name"] + "-" + name + "-binding")
    admin, base = state["admin"], fixture["basePath"]
    evidence = []
    report = ROOT / ".dev" / ("m2-01-role-revision-" + args.command + ".json")
    try:
        initial_grants = call("GET", base + "/grants?size=100", user=owner,
                              label="capture existing synthetic grant effectiveness")
        fixture_names = {user["name"] for user in fixture["users"].values()}
        preserve = {row["username"] for row in initial_grants["items"]
                    if row["username"] in fixture_names and row["active"] and row["effective"]}
        role = stable_role(role_path, admin)
        dependencies = json.loads(role["metadata"].get("annotations", {}).get(
            "rbac.authorization.halo.run/dependencies", "[]"))
        assert OPERATOR_ROLE in dependencies, "custom fixture must retain operator dependency"
        binding = call("GET", binding_path, user=admin, label="read existing dedicated RoleBinding")
        assert binding["roleRef"] == {"apiGroup": "", "kind": "Role", "name": name}, "unexpected dedicated binding target"
        assert binding["subjects"] == [{"apiGroup": "", "kind": "User", "name": target["name"]}], "binding must affect only dedicated custom user"
        if args.command in ("versions", "all"):
            version_changes(base, owner, target, admin, role_path, binding_path, evidence)
            assert fixture["rawRole"].startswith("m201-raw-"), "dedicated dependency fixture required"
            permission_changes(base, owner, target, admin, role_path, fixture["rawRole"], evidence)
        if args.command in ("missing-role", "all"):
            missing_role(base, owner, target, admin, role_path, binding_path, evidence)
        # The smoke's operator may also use this custom Role. Explicitly renew any
        # previously effective fixture grants affected by its identity adjustments.
        for username in sorted(preserve):
            current = current_grant(base, owner, username)
            if not current["effective"]:
                refreshed = edit_grant(base, owner, current, active=True)
                check(refreshed["effective"], "restore previously effective synthetic shared grant")
        if args.command == "all":
            operator = fixture["users"]["operator"]
            assert operator["name"].startswith("m201-operator-"), "dedicated operator fixture required"
            value = renew(base, owner, operator)
            value = roles_require_regrant(base, owner, admin, operator, value, name)
            profile_user = call("GET", object_path("users", operator["name"]), user=admin,
                                label="read dedicated operator for ordinary nickname edit")
            profile_user["spec"]["displayName"] = "M201 display name only " + uuid.uuid4().hex[:8]
            call("PUT", object_path("users", operator["name"]), profile_user, admin,
                 label="change dedicated operator nickname without changing roles")
            call("GET", base, user=operator, label="ordinary nickname edit preserves existing shared access")
            after_profile = grant_state(base, owner, operator, True)
            check(after_profile["version"] == value["version"],
                  "ordinary nickname edit needs no stored grant mutation or renewal")
            evidence.append({"resource": "User", "nativeRoleAdjustmentsRequireRegrant": True,
                             "ordinaryNicknamePreservesGrant": True,
                             "unchangedGrantVersionAfterNickname": after_profile["version"]})
        write_json(report, {"origin": BASE, "command": args.command, "passed": True,
                           "checks": CHECKS, "evidence": evidence,
                           "completedAt": datetime.now(timezone.utc).isoformat()})
        print("PASS: bounded native role revision checks completed; private evidence saved")
    except Exception:
        write_json(report, {"origin": BASE, "command": args.command, "passed": False,
                           "checks": CHECKS, "evidence": evidence})
        raise


if __name__ == "__main__":
    try:
        main()
    except Exception as error:
        # Login/native responses may contain secrets; never stringify arbitrary exceptions.
        message = str(error) if isinstance(error, AssertionError) else type(error).__name__
        print("FAIL:", message, file=sys.stderr)
        sys.exit(1)
