#!/usr/bin/env python3
"""Provision (URL, API key, service type) without putting a key in shell arguments."""
import argparse
import getpass
import json
from pathlib import Path
from bridge import call

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('--serial', required=True)
parser.add_argument('--url', required=True, help='HTTPS origin or hostname (e.g. falcon.ragbaz.cc)')
parser.add_argument('--type', required=True, dest='service_type', help='Adapter type, initially falcon')
parser.add_argument('--key-file', type=Path, help='Read key from a private file; otherwise prompt without echo')
parser.add_argument('--login', action='store_true', help='Check the stored credential after provisioning')
args = parser.parse_args()
key = args.key_file.expanduser().read_text().strip() if args.key_file else getpass.getpass('Service API key: ')
result = call(args.serial, dict(op='service.put', url=args.url, key=key, type=args.service_type))
print(json.dumps(result, indent=2)) # Only redacted server metadata, never the request.
if result.get('ok') is False:
    raise SystemExit(1)
if args.login:
    result = call(args.serial, dict(op='service.login', uuid=result['uuid']))
    print(json.dumps(result, indent=2))
    raise SystemExit(0 if result.get('ok') else 1)
