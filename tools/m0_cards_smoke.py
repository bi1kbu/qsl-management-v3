"""M0-03 HTTP checks; only the isolated 127.0.0.1:8091 Halo is supported."""

import argparse
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
import json
import sys
import uuid

from m0_smoke import API, BASE, ROOT, STATE, STORE, expect, request, save, session


def key():
    return str(uuid.uuid4())


def smoke(state):
    a, b = state["m0-owner-a"], state["m0-owner-b"]
    admin, outsider = state["admin"], state["m0-outsider"]
    for user in (a, b, admin, outsider):
        session(user)
    checks = []

    def check(condition, label):
        assert condition, label
        checks.append(label)
        print("PASS:", label)

    def create_instance(user):
        return expect(request("POST", API + "/instances",
                              {"requestId": key(), "callsign": "TEST-M003"}, user), [201], "instance")

    instance = create_instance(a)
    foreign = create_instance(a)  # Same actor and display callsign, different business instance.
    iid = instance["callsignId"]
    base = API + "/instances/" + iid
    other = API + "/instances/" + foreign["callsignId"]

    def design(path):
        body = {"requestId": key(), "name": "M0-03 测试卡款"}
        result = expect(request("POST", path + "/carddesigns", body, a), [201], "design")
        assert expect(request("POST", path + "/carddesigns", body, a), [201], "design retry") == result
        expect(request("POST", path + "/carddesigns", {**body, "name": "变更"}, a), [409], "design conflict")
        return result

    own_design, foreign_design = design(base), design(other)
    batch_body = {"requestId": key(), "cardDesignId": own_design["cardDesignId"],
                  "name": "M0-03 测试批次", "totalQuantity": 8, "initialAvailable": 4}
    batch = expect(request("POST", base + "/cardbatches", batch_body, a), [201], "batch")
    assert expect(request("POST", base + "/cardbatches", batch_body, a), [201], "batch retry") == batch
    expect(request("POST", base + "/cardbatches", {**batch_body, "initialAvailable": 3}, a), [409], "batch conflict")
    for changes in ({"initialAvailable": -1}, {"totalQuantity": 3}, {"initialAvailable": None}):
        expect(request("POST", base + "/cardbatches", {**batch_body, **changes, "requestId": key()}, a),
               [400], "batch quantities")
    for changes in ({"totalQuantity": 200.9}, {"initialAvailable": 1.0},
                    {"initialAvailable": "1"}, {"totalQuantity": 10 ** 30}):
        expect(request("POST", base + "/cardbatches", {**batch_body, **changes, "requestId": key()}, a),
               [400], "strict integer quantities")
    expect(request("POST", base + "/cardbatches",
                   {**batch_body, "requestId": key(), "cardDesignId": foreign_design["cardDesignId"]}, a),
           [404], "foreign design")
    check(batch["occupied"] == 0 and batch["available"] == 4, "design and batch identity, validation and instance isolation")

    def qso(path):
        return expect(request("POST", path + "/qsos", {
            "requestId": key(), "stationCallsign": "TEST-M003/P", "call": "TEST-DX/P",
            "qsoDate": "2026-10-18", "timeOn": "03:21", "mode": "SSB", "band": "20m",
            "freq": None, "myCity": "北京", "myGridsquare": None, "qth": None,
            "address": "测试邮寄地址（非通联地点）", "gridsquare": None,
        }, a), [201], "QSO")

    qsos = [qso(base) for _ in range(4)]
    foreign_qso = qso(other)
    card_path = base + "/cards"

    def command(qso_id):
        return {"requestId": key(), "batchId": batch["batchId"], "qsoIds": [qso_id]}

    def inventory():
        return expect(request("GET", base + "/cardbatches/" + batch["batchId"], user=a), [200], "inventory")

    original_command = command(qsos[0]["qsoId"])
    with ThreadPoolExecutor(max_workers=2) as pool:
        replies = list(pool.map(lambda _: request("POST", card_path, original_command, a), range(2)))
    originals = [expect(result, [201], "same command concurrent") for result in replies]
    card = originals[0]
    check(card == originals[1] and inventory()["occupied"] == 1,
          "concurrent identical request creates one card and consumes one blank")
    snapshot = card["qsoSnapshots"][0]
    check(snapshot["timeOn"] == "03:21" and snapshot["freq"] is None and snapshot["qth"] is None
          and snapshot["address"] == qsos[0]["address"] and card["currentQsoIds"] == [qsos[0]["qsoId"]],
          "snapshot preserves Chinese, minute precision, null and separate postal address")
    expect(request("POST", card_path, {**original_command, "qsoIds": [qsos[1]["qsoId"]]}, a), [409], "changed command")
    expect(request("POST", card_path, {**original_command, "requestId": key(), "qsoIds": []}, a), [400], "empty QSO selection")
    expect(request("POST", card_path, {**original_command, "requestId": key(),
                   "qsoIds": [qsos[0]["qsoId"], qsos[1]["qsoId"]]}, a), [400], "M0 single-QSO boundary")
    contenders = [command(qsos[1]["qsoId"]) for _ in range(2)]
    with ThreadPoolExecutor(max_workers=2) as pool:
        replies = list(pool.map(lambda data: request("POST", card_path, data, a), contenders))
    check(sorted(status for status, _ in replies) == [201, 409] and inventory()["occupied"] == 2,
          "two different requests for the same QSO yield one card and one explicit conflict")
    winner = next(body for status, body in replies if status == 201)
    item = card_path + "/" + card["cardId"]
    deleted = expect(request("POST", item + "/soft-delete", {"version": card["version"]}, a), [200], "soft delete")
    expect(request("POST", item + "/release", {"version": card["version"]}, a), [409], "stale version")
    assert expect(request("POST", item + "/soft-delete", {"version": card["version"]}, a), [200], "repeat delete") == deleted
    visible = expect(request("GET", card_path, user=a), [200], "default card list")
    expect(request("POST", card_path, command(qsos[0]["qsoId"]), a), [409], "deleted card still owns QSO")
    check(visible["total"] == 1 and visible["items"][0]["cardId"] == winner["cardId"]
          and deleted["currentQsoIds"] == card["currentQsoIds"] and inventory()["occupied"] == 2,
          "soft deletion hides the business row but retains stock and QSO ownership; stale release rejected")
    released = expect(request("POST", item + "/release", {"version": deleted["version"]}, a), [200], "release")
    assert expect(request("POST", item + "/release", {"version": deleted["version"]}, a), [200], "repeat release") == released
    assert expect(request("POST", card_path, original_command, a), [201], "old create after release") == released
    replacement = expect(request("POST", card_path, command(qsos[0]["qsoId"]), a), [201], "new card after release")
    check(released["released"] and released["deleted"] and released["currentQsoIds"] == []
          and released["qsoSnapshots"] == card["qsoSnapshots"] and replacement["cardId"] != card["cardId"]
          and inventory()["occupied"] == 2,
          "release preserves history, is idempotent, and permits only a new request to create another card")

    zero = expect(request("POST", base + "/cardbatches",
                          {**batch_body, "requestId": key(), "initialAvailable": 0}, a), [201], "zero batch")
    expect(request("POST", card_path, {**command(qsos[2]["qsoId"]), "batchId": zero["batchId"]}, a),
           [409], "zero available does not consume reserve")
    expect(request("POST", card_path, command(foreign_qso["qsoId"]), a), [404], "foreign QSO")
    expect(request("GET", other + "/cardbatches/" + batch["batchId"], user=a), [404], "foreign batch lookup")
    expect(request("POST", other + "/cards", command(foreign_qso["qsoId"]), a), [404], "foreign batch use")
    expect(request("GET", other + "/cards/" + card["cardId"], user=a), [404], "foreign card lookup")
    expect(request("GET", card_path + "?page=0", user=a), [400], "pagination")
    expect(request("POST", card_path + "/" + replacement["cardId"] + "/release", {}, a), [400], "missing version")
    for invalid_version in (replacement["version"] + 0.9, str(replacement["version"]), 10 ** 30):
        expect(request("POST", card_path + "/" + replacement["cardId"] + "/soft-delete",
                       {"version": invalid_version}, a), [400], "strict integer version")
    check(True, "normal zero-stock rejection, single-instance ownership and version input enforced")

    version_target = card_path + "/" + replacement["cardId"]
    with ThreadPoolExecutor(max_workers=2) as pool:
        replies = list(pool.map(lambda action: request("POST", version_target + "/" + action,
                                                      {"version": replacement["version"]}, a),
                                ["release", "soft-delete"]))
    check(sorted(status for status, _ in replies) == [200, 409],
          "concurrent release and soft-delete from the same version cannot overwrite each other")

    for user in (None, outsider, b):
        for path in (card_path, item, base + "/cardbatches/" + batch["batchId"],
                     base + "/carddesigns/" + own_design["cardDesignId"]):
            expect(request("GET", path, user=user), [401, 403], "private read")
        for path, body in ((card_path, command(qsos[3]["qsoId"])),
                           (base + "/carddesigns", {"requestId": key(), "name": "denied"}),
                           (base + "/cardbatches", {**batch_body, "requestId": key()}),
                           (item + "/release", {"version": released["version"]}),
                           (item + "/soft-delete", {"version": released["version"]})):
            expect(request("POST", path, body, user), [401, 403], "private write")
    for resource, object_id in (("carddesigns", own_design["cardDesignId"]),
                                ("cardbatches", batch["batchId"]), ("cards", card["cardId"])):
        for user in (None, outsider, a, b, admin):
            raw = STORE + "/" + resource
            expect(request("POST", raw, {}, user), [401, 403], "raw create denied")
            expect(request("PUT", raw + "/" + object_id, {}, user), [401, 403], "raw update denied")
            expect(request("PATCH", raw + "/" + object_id, "[]", user,
                           "application/json-patch+json"), [401, 403], "raw patch denied")
            expect(request("DELETE", raw + "/" + object_id, user=user), [401, 403], "raw delete denied")
            if user != admin:
                expect(request("GET", raw + "/" + object_id, user=user), [401, 403], "raw read denied")
    check(True, "all new controlled endpoints reject unauthorized access; generic storage CRUD cannot bypass")

    cards = [expect(request("GET", card_path + "/" + value["cardId"], user=a), [200], "persistence fixture")
             for value in (released, winner, replacement)]
    state["cardPersistence"] = {"callsignId": iid, "cards": cards, "batch": inventory()}
    save(state)
    evidence = {"checkedAt": datetime.now(timezone.utc).isoformat(), "base": BASE,
                "passed": checks, "callsignId": iid, "cards": [value["cardId"] for value in cards]}
    (ROOT / ".dev/m0-cards-http.json").write_text(json.dumps(evidence, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def verify_restart(state):
    expected = state["cardPersistence"]
    base = API + "/instances/" + expected["callsignId"]
    for card in expected["cards"]:
        actual = expect(request("GET", base + "/cards/" + card["cardId"], user=state["m0-owner-a"]), [200], "restart card")
        assert actual == card, "card snapshot, state or stable ID changed after restart"
    batch = expect(request("GET", base + "/cardbatches/" + expected["batch"]["batchId"],
                           user=state["m0-owner-a"]), [200], "restart count")
    assert batch == expected["batch"], "inventory changed after index rebuild"
    admin = state["admin"]
    expect(request("GET", "/apis/console.api.qslprobe.halo.run/v1alpha1/result", user=admin),
           [404], "normal plugin excludes the platform probe endpoint")
    plugin = expect(request("GET", "/apis/plugin.halo.run/v1alpha1/plugins/qsl-management", user=admin),
                    [200], "installed plugin version")
    result = {"checkedAt": datetime.now(timezone.utc).isoformat(), "base": BASE,
              "version": plugin["spec"]["version"], "callsignId": expected["callsignId"],
              "cardIds": [card["cardId"] for card in expected["cards"]],
              "cardsUnchanged": True, "inventoryUnchanged": True,
              "batchId": batch["batchId"], "occupied": batch["occupied"],
              "available": batch["available"], "probeEndpointStatus": 404}
    (ROOT / ".dev/m0-cards-restart.json").write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print("PASS: real restart preserves card snapshots, soft deletion, release and rebuilt inventory count")


def probe(state):
    path = "/apis/console.api.qslprobe.halo.run/v1alpha1"
    for user in (None, state["m0-owner-a"], state["m0-outsider"]):
        expect(request("POST", path + "/verify", {}, user), [401, 403], "probe access")
    result = expect(request("POST", path + "/verify", {}, state["admin"]), [200], "real Halo platform probes")
    (ROOT / ".dev/m0-cards-platform.json").write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(result, ensure_ascii=False, indent=2))


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=["test", "verify-restart", "probe"])
    args = parser.parse_args()
    state = json.loads(STATE.read_text(encoding="utf-8"))
    assert state["base"] == BASE, "Only the independent M0 environment is supported"
    {"test": smoke, "verify-restart": verify_restart, "probe": probe}[args.command](state)


if __name__ == "__main__":
    main()
