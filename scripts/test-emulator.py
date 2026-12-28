#!/usr/bin/env python3
"""Exercise a disposable API 34 AOSP emulator with the debug APK installed.

Reboots the AVD, toggles radios, writes synthetic data, simulates a lost SQLite
commit and downloads the small public example.org page. Requires sqlite3 on AVD.
"""
import argparse
import datetime
import json
import re
import shlex
import subprocess
import time
import uuid

from bridge import call

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("--serial", required=True)
parser.add_argument("--disposable-avd", required=True)
args = parser.parse_args()
package = "com.ragbaz.bridge"


def adb(*command):
    return subprocess.check_output(["adb", "-s", args.serial, *command], text=True, timeout=30, stderr=subprocess.PIPE).strip()


def shell(*command):
    return adb("shell", shlex.join(command))


def guard():
    if (not re.fullmatch(r"emulator-[0-9]+", args.serial)
            or adb("emu", "avd", "name").splitlines()[0] != args.disposable_avd
            or shell("getprop", "ro.kernel.qemu") != "1"
            or shell("getprop", "ro.build.version.sdk") != "34"):
        parser.error("requires the named disposable API 34 emulator")


def sql(statement):
    return shell("run-as", package, "sqlite3", "databases/bridge.db", statement)


def rpc(op, **params):
    result = call(args.serial, dict(op=op, **params))
    assert result.get("ok") is not False, result.get("error")
    return result


def wait(description, check, seconds=100):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        result = check()
        if result:
            return result
        time.sleep(1)
    raise AssertionError("timed out waiting for " + description)


def last_id():
    return int(sql("SELECT coalesce(max(id),0) FROM events"))


def transition(after, online, initial=False):
    for event in rpc("event.list", after=after)["events"]:
        if (event["kind"] == ("network.up" if online else "network.down")
                and json.loads(event["payload"]) == dict(validated=online, initial=initial)):
            return int(event["id"])


def schedule(when, name):
    result = rpc("schedule.add", when=when, timezone="UTC",
                 command=dict(op="download", url="https://example.org/", filename=name))
    assert result["armed"]
    return str(uuid.UUID(result["uuid"]))


def submitted(item):
    for row in rpc("schedule.list")["schedules"]:
        if row["uuid"] == item:
            assert row["state"] != "error", row["error"]
            if row["state"] == "submitted":
                return int(row["download_id"])


def status(item):
    result = rpc("class.call", uuid=item, procedure="download.status")
    assert result["status"] != 16, result["reason"]
    return result


def reboot():
    guard()
    previous = shell("cat", "/proc/sys/kernel/random/boot_id")
    adb("reboot")

    def ready():
        try:
            return (shell("getprop", "sys.boot_completed") == "1"
                    and shell("cat", "/proc/sys/kernel/random/boot_id") != previous)
        except subprocess.CalledProcessError:
            return False

    wait("new boot", ready, 150)
    guard()
    # Do not start the activity or send a runtime request until boot is proven.
    wait("foreground service after reboot", lambda: package + "/.BridgeService" in
         shell("dumpsys", "activity", "services", package))


def exercise():
    shell("am", "start", "-W", "-n", package + "/.MainActivity")
    wait("initial connectivity", lambda: sql(
        "SELECT kind FROM events WHERE kind LIKE 'network.%' ORDER BY id DESC LIMIT 1") == "network.up")
    assert sql("PRAGMA user_version") == "4"
    note = rpc("inventory.register", information={"class": "file", "filename": "test.txt"})["uuid"]
    rpc("class.call", uuid=note, procedure="annotate", **{"class": "test.data"}, data={"value": 42})
    before = last_id()
    shell("svc", "data", "disable")
    shell("svc", "wifi", "disable")
    wait("loss before reconnect", lambda: transition(before, False))
    item = schedule("now", "offline.html")
    original = wait("offline submission", lambda: submitted(item))
    assert status(item)["status"] in (1, 4)
    print("PASS offline queue and validated network loss", flush=True)

    # A second pending schedule must survive reboot and fire without a user launch.
    now = int(shell("date", "+%s"))
    when = datetime.datetime.fromtimestamp(now + 100, datetime.timezone.utc).strftime("%H:%M")
    future = schedule(when, "after-boot.html")
    # Restore a lost SQLite commit and a separate handoff without a matching download.
    unknown = str(uuid.uuid4())
    sql(f"""PRAGMA foreign_keys=ON;
        BEGIN IMMEDIATE;
        DELETE FROM information WHERE uuid='{item}';
        DELETE FROM events WHERE kind='download.submitted' AND payload LIKE '%{item}%';
        UPDATE schedules SET state='submitting', download_id=NULL WHERE uuid='{item}';
        INSERT INTO schedules (uuid,expression,timezone,next_ms,payload,state)
        SELECT '{unknown}',expression,timezone,next_ms,payload,state FROM schedules WHERE uuid='{item}';
        COMMIT;""")
    before = last_id()
    reboot()
    wait("offline boot observation", lambda: transition(before, False, initial=True))
    assert wait("reconciliation", lambda: submitted(item)) == original
    assert status(item)["status"] in (1, 4)
    wait("unconfirmed handoff", lambda: sql(
        f"SELECT state FROM schedules WHERE uuid='{unknown}' AND download_id IS NULL") == "error")
    recovered = sql(f"SELECT payload FROM events WHERE kind='download.submitted' AND payload LIKE '%{item}%'")
    assert json.loads(recovered)["recovered"] is True
    info = rpc("class.call", uuid=note, procedure="describe")
    assert json.loads(info["classes"][0]["data"]) == {"value": 42}
    assert info["information"][0]["filename"] == "test.txt"
    print("PASS recovered original download ID, offline reboot, service and inventory", flush=True)
    second = wait("persisted timed submission", lambda: submitted(future), 190)
    assert second != original
    assert status(future)["status"] in (1, 4)
    before = last_id()
    shell("svc", "wifi", "enable")
    wait("validated reconnect", lambda: transition(before, True))
    for job, expected in ((item, original), (future, second)):
        wait("download completion", lambda: status(job)["status"] == 8, 120)
        result = status(job)
        assert submitted(job) == expected
        assert result["bytes"] > 0
        filename = rpc("class.call", uuid=job, procedure="describe")["information"][0]["filename"]
        assert int(shell("stat", "-c", "%s", filename)) == result["bytes"]
        assert sql(f"SELECT count(*) FROM events WHERE kind='download.submitted' AND payload LIKE '%{job}%'") == "1"
        print(f"PASS download {expected} completed ({result['bytes']} bytes) with one submission")
    assert sql("PRAGMA integrity_check") == "ok"
    assert sql("PRAGMA foreign_key_check") == ""
    print("PASS timed execution, validated reconnect, SQLite integrity and foreign keys")


guard()
try:
    exercise()
finally:
    guard()
    shell("svc", "wifi", "enable")
    shell("svc", "data", "enable")
