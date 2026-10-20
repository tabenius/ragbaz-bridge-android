#!/usr/bin/env python3
"""Shell-authorized JSON bridge client; no exposed TCP control or shell interpolation."""
import argparse
import json
import shlex
import subprocess
import sys
import time
import uuid


def call(serial, request):
    request = dict(request, request_id=str(uuid.uuid4()))
    adb = ["adb", "-s", serial]
    command = ["am", "broadcast", "-n", "com.ragbaz.bridge/.RuntimeReceiver"]
    private = request.get("op") == "service.put"
    path = f"files/requests/{request['request_id']}.json"
    try:
        if private:
            # Only filenames enter argv. Secret-bearing JSON travels through stdin into app-private storage.
            subprocess.run(adb + ["shell", "run-as com.ragbaz.bridge mkdir -p files/requests"],
                           check=True, capture_output=True, timeout=10)
            write = ["run-as", "com.ragbaz.bridge", "sh", "-c", f"umask 077; cat > {path}"]
            subprocess.run(adb + ["shell", "-T", shlex.join(write)],
                           input=json.dumps(request, separators=(",", ":")).encode(),
                           check=True, capture_output=True, timeout=10)
            command += ["--es", "request_file", request["request_id"]]
        else:
            command += ["--es", "request", json.dumps(request, separators=(",", ":"))]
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
    finally:
        if private:
            subprocess.run(adb + ["shell", f"run-as com.ragbaz.bridge rm -f {path}"], capture_output=True, timeout=10)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("request", nargs="?", help="Non-secret JSON object; use --stdin for credentials")
    parser.add_argument("--stdin", action="store_true", help="Read the JSON request from stdin, not argv")
    args = parser.parse_args()
    if bool(args.request) == args.stdin:
        parser.error("provide a request or --stdin, not both")
    request = json.load(sys.stdin) if args.stdin else json.loads(args.request)
    if request.get("op") == "service.put" and not args.stdin:
        parser.error("credential provisioning requires --stdin or provision-service.py; never put keys in argv")
    result = call(args.serial, request)
    print(json.dumps(result, ensure_ascii=False, indent=2))
    raise SystemExit(1 if result.get("ok") is False else 0)
