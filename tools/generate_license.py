#!/usr/bin/env python3
"""Generate an offline KEEL Bridge Pro license key.

The private EC key stays outside the public repo. Default location:
~/workspace/keel-bridge-public-signing/license-private.pem

Examples:
  # $30 one-time perpetual Pro key for Gumroad fulfillment
  python3 tools/generate_license.py --kind perpetual --id gumroad-ORDERID

  # Future monthly subscription key (expiry enforced offline by the app)
  python3 tools/generate_license.py --kind subscription --days 35 --id sub-ORDERID

The app verifies ECDSA P-256/SHA-256 locally. No server or phone-home.
"""
from __future__ import annotations

import argparse
import base64
import os
import subprocess
import tempfile
import time
import uuid
from pathlib import Path


def b64url(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).decode().rstrip("=")


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--kind", choices=["perpetual", "subscription"], default="perpetual")
    ap.add_argument("--days", type=int, default=35,
                    help="subscription validity in days (ignored for perpetual)")
    ap.add_argument("--id", default="",
                    help="opaque fulfillment/order id; generated if omitted")
    ap.add_argument("--private-key", default=str(
        Path.home() / "workspace/keel-bridge-public-signing/license-private.pem"))
    ap.add_argument("--issued-at", type=int, default=0,
                    help="epoch seconds; defaults to now (tests may pin it)")
    args = ap.parse_args()

    private_key = Path(args.private_key).expanduser()
    if not private_key.is_file():
        raise SystemExit(f"private license key not found: {private_key}")
    mode = private_key.stat().st_mode & 0o777
    if mode & 0o077:
        raise SystemExit("refusing to use a group/world-readable private key; chmod 600 it")

    iat = args.issued_at or int(time.time())
    exp = 0 if args.kind == "perpetual" else iat + args.days * 86400
    license_id = args.id.strip() or ("kb-" + uuid.uuid4().hex[:16])
    if any(c in license_id for c in ";\n\r"):
        raise SystemExit("license id must not contain semicolons or newlines")
    payload = (
        f"v=1;plan=pro;kind={args.kind};exp={exp};iat={iat};id={license_id}"
    ).encode()

    with tempfile.NamedTemporaryFile(delete=False) as tmp:
        tmp.write(payload)
        payload_path = tmp.name
    try:
        signed = subprocess.run(
            ["openssl", "dgst", "-sha256", "-sign", str(private_key), payload_path],
            check=True, capture_output=True)
    finally:
        os.unlink(payload_path)

    print(f"KB1.{b64url(payload)}.{b64url(signed.stdout)}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
