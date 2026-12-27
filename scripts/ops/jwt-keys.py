#!/usr/bin/env python3
"""Makes Account's signing key set (ACC-01, §8.5): the JSON the secret account-jwt-keys holds.

  python3 scripts/ops/jwt-keys.py init      a new set with one CURRENT key, on stdout

The set is [{kid, state, privateKeyPem, publicJwk, createdAt}], as Account's KeySetParser checks it: kid a UUIDv7,
an RSA 2048 key, privateKeyPem PKCS#8 ("BEGIN PRIVATE KEY"), publicJwk exactly kty, n, e, kid, alg RS256, use sig.
deploy/local/scripts/up.sh uses it for kind; scripts/ops/rotate-jwt-key.sh for the rotation steps.

Python's standard library and the openssl command only. The output holds a private key: write it only into the
secret (never into a file you keep, a log or a ticket).
"""
import base64
import datetime
import json
import os
import re
import subprocess
import sys
import time
import uuid

KEY_BITS = 2048
STATES = ("NEXT", "CURRENT", "PREVIOUS")


def uuid7(now_ms=None):
    """A UUIDv7 (RFC 9562): 48 bits of Unix milliseconds, then random bits, so kids sort by when they were made."""
    ms = int(time.time() * 1000) if now_ms is None else now_ms
    value = (ms & ((1 << 48) - 1)) << 80 | int.from_bytes(os.urandom(10), "big")
    value = (value & ~(0xF << 76)) | (0x7 << 76)        # version 7
    value = (value & ~(0x3 << 62)) | (0x2 << 62)        # variant 10
    return uuid.UUID(int=value)


def _openssl(*args, data=None):
    result = subprocess.run(["openssl", *args], input=data, capture_output=True, check=False)
    if result.returncode != 0:
        # openssl's error names the step only; the key itself is never in it.
        raise RuntimeError(f"openssl {args[0]} failed: {result.stderr.decode(errors='replace').strip()}")
    return result.stdout


def _b64url(number):
    raw = number.to_bytes((number.bit_length() + 7) // 8, "big")
    return base64.urlsafe_b64encode(raw).rstrip(b"=").decode("ascii")


def new_key(state, now=None):
    """One entry of the set: a new RSA 2048 key pair in the given state."""
    if state not in STATES:
        raise ValueError(f"state must be one of {', '.join(STATES)}")
    pem = _openssl("genpkey", "-algorithm", "RSA", "-pkeyopt", f"rsa_keygen_bits:{KEY_BITS}")
    modulus = int(re.fullmatch(r"Modulus=([0-9A-Fa-f]+)",
                               _openssl("rsa", "-noout", "-modulus", data=pem).decode("ascii").strip()).group(1), 16)
    exponent = int(re.search(r"publicExponent:\s*(\d+)",
                             _openssl("pkey", "-noout", "-text", data=pem).decode("ascii")).group(1))
    if modulus.bit_length() != KEY_BITS:
        raise RuntimeError(f"openssl made a {modulus.bit_length()}-bit key, not {KEY_BITS}")
    created = (now or datetime.datetime.now(datetime.timezone.utc)).replace(microsecond=0)
    kid = str(uuid7(int(created.timestamp() * 1000)))
    return {
        "kid": kid,
        "state": state,
        "privateKeyPem": pem.decode("ascii").replace("\r\n", "\n"),   # openssl on Windows writes \r\n
        "publicJwk": {"kty": "RSA", "n": _b64url(modulus), "e": _b64url(exponent), "kid": kid, "alg": "RS256",
                      "use": "sig"},
        "createdAt": created.isoformat().replace("+00:00", "Z"),
    }


def init():
    """A new key set: one CURRENT key."""
    return [new_key("CURRENT")]


def main(argv):
    if argv != ["init"]:
        print(__doc__.strip().splitlines()[2].strip(), file=sys.stderr)
        return 2
    json.dump(init(), sys.stdout)
    sys.stdout.write("\n")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
