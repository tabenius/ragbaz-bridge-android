#!/usr/bin/env python3
"""Shell-authorized JSON bridge client; no exposed TCP control or shell interpolation."""
import argparse
import json
import shlex
import subprocess
import time
import uuid


def call(serial, request):
    request = dict(request, request_id=str(uuid.uuid4()))
    adb = ["adb", "-s", serial]
    command = ["am", "broadcast", "-n", "com.ragbaz.bridge/.RuntimeReceiver", "--es", "request",
               json.dumps(request, separators=(",", ":"))]
    subprocess.run(adb + ["shell", shlex.join(command)], check=True, capture_output=True, timeout=20)
    deadline = time.monotonic() + 30
    while time.monotonic() < deadline:
        result = subprocess.run(adb + ["shell", f"run-as com.ragbaz.bridge cat files/receipts/{request['request_id']}.json"],
                                capture_output=True, text=True, timeout=10)
        try:
            data = json.loads(result.stdout)
            if data.get("request_id") == request["request_id"]:
                return data
        except (ValueError, AttributeError):
            pass
        time.sleep(0.2)
    raise TimeoutError("bridge did not return a matching receipt")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("request", help="JSON object; see README runtime operations")
    args = parser.parse_args()
    result = call(args.serial, json.loads(args.request))
    print(json.dumps(result, ensure_ascii=False, indent=2))
    raise SystemExit(1 if result.get("ok") is False else 0)
