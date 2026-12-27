#!/usr/bin/env python3
"""Makes and changes Account's signing key set (ACC-01, §8.5): the JSON the secret account-jwt-keys holds.

  python3 scripts/ops/jwt-keys.py init|add-next|promote|retire|emergency|show [options]

  init                       a new set with one CURRENT key, on stdout
  add-next                   rotation step 1: drops the old PREVIOUS (step 4 of the last rotation), adds a NEXT key
  promote                    rotation step 2: NEXT -> CURRENT, CURRENT -> PREVIOUS (still with its private key);
                             only when NEXT is --min-next-age-sec old (account.jwt.publish-ahead-sec, 600)
  retire --promoted-at T     rotation step 3: PREVIOUS loses its private key; only --min-wait-sec (3600) after T,
                             the time of step 2
  emergency                  a set with only a new CURRENT key: every other key is gone at once
  show                       one line per key, "<state> <kid> <createdAt> private|public", never key material

Every command but init reads the set on stdin, checks it, and (but show) writes the new set on stdout; a refused
change exits 1 with the reason on stderr and writes nothing. scripts/ops/rotate-jwt-key.sh runs the steps against
the secret; deploy/local/scripts/up.sh uses init for kind.

The set is [{kid, state, privateKeyPem, publicJwk, createdAt}], as Account's KeySetParser checks it: kid a UUIDv7,
an RSA 2048 key, privateKeyPem PKCS#8 ("BEGIN PRIVATE KEY"), publicJwk exactly kty, n, e, kid, alg RS256, use sig.

Python's standard library and the openssl command only. The output holds a private key: write it only into the
secret (never into a file you keep, a log or a ticket).
"""
import argparse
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
# contracts/config/config-catalogue.yaml (deploy/ci/test_jwt_keys.py checks they match)
PUBLISH_AHEAD_SEC = 600     # account.jwt.publish-ahead-sec
RETIRE_AFTER_SEC = 3600     # §8.5: step 3 at least 1 hour after step 2


class KeySetError(Exception):
    """A key set, or a change of it, that the rules refuse. The message never holds key material."""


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


def _now():
    return datetime.datetime.now(datetime.timezone.utc)


def _instant(text):
    return datetime.datetime.fromisoformat(text.replace("Z", "+00:00"))


def iso(moment):
    return moment.replace(microsecond=0).isoformat().replace("+00:00", "Z")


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
    created = (now or _now()).replace(microsecond=0)
    kid = str(uuid7(int(created.timestamp() * 1000)))
    return {
        "kid": kid,
        "state": state,
        "privateKeyPem": pem.decode("ascii").replace("\r\n", "\n"),   # openssl on Windows writes \r\n
        "publicJwk": {"kty": "RSA", "n": _b64url(modulus), "e": _b64url(exponent), "kid": kid, "alg": "RS256",
                      "use": "sig"},
        "createdAt": iso(created),
    }


def by_state(keys):
    """{state: entry}, after the checks a change needs: states known and unique, exactly one CURRENT, and a private
    key on CURRENT and NEXT. Account's KeySetParser checks the rest (key sizes, matching pairs) on every load."""
    if not isinstance(keys, list) or not all(isinstance(key, dict) for key in keys):
        raise KeySetError("the key set is not a JSON array of keys")
    found = {}
    for key in keys:
        state = key.get("state")
        if state not in STATES:
            raise KeySetError(f"key {key.get('kid')}: state is not NEXT, CURRENT or PREVIOUS")
        if state in found:
            raise KeySetError(f"more than one {state} key")
        if state != "PREVIOUS" and not key.get("privateKeyPem"):
            raise KeySetError(f"the {state} key {key.get('kid')} has no privateKeyPem")
        found[state] = key
    if "CURRENT" not in found:
        raise KeySetError("no CURRENT key")
    return found


def _ordered(found):
    return [found[state] for state in STATES if state in found]


def init():
    """A new key set: one CURRENT key."""
    return [new_key("CURRENT")]


def add_next(keys, now=None):
    """Step 1 (and step 4 of the last rotation): the old PREVIOUS goes, a new NEXT key comes."""
    found = by_state(keys)
    if "NEXT" in found:
        raise KeySetError(f"there is a NEXT key already ({found['NEXT']['kid']}): run step 2")
    previous = found.pop("PREVIOUS", None)
    if previous is not None and previous.get("privateKeyPem"):
        raise KeySetError(f"PREVIOUS {previous['kid']} still has its private key: run step 3 first")
    found["NEXT"] = new_key("NEXT", now)
    return _ordered(found)


def promote(keys, now=None, min_next_age_sec=PUBLISH_AHEAD_SEC):
    """Step 2: NEXT signs from now on (CURRENT), the old CURRENT stays published as PREVIOUS."""
    found = by_state(keys)
    if "NEXT" not in found:
        raise KeySetError("there is no NEXT key: run step 1")
    if "PREVIOUS" in found:
        raise KeySetError(f"there is a PREVIOUS key ({found['PREVIOUS']['kid']}): step 1 removes it first")
    age = ((now or _now()) - _instant(found["NEXT"]["createdAt"])).total_seconds()
    if age < min_next_age_sec:
        raise KeySetError(f"NEXT {found['NEXT']['kid']} is {int(age)} s old; step 2 needs {min_next_age_sec} s "
                          f"(account.jwt.publish-ahead-sec): {int(min_next_age_sec - age) + 1} s more")
    old, new = found["CURRENT"], found["NEXT"]
    return [dict(new, state="CURRENT"), dict(old, state="PREVIOUS")]


def retire(keys, promoted_at, now=None, min_wait_sec=RETIRE_AFTER_SEC):
    """Step 3: PREVIOUS stays published (old tokens still check) but can never sign again."""
    found = by_state(keys)
    previous = found.get("PREVIOUS")
    if previous is None or not previous.get("privateKeyPem"):
        raise KeySetError("there is no PREVIOUS key with a private key: nothing to retire")
    waited = ((now or _now()) - _instant(promoted_at)).total_seconds()
    if waited < min_wait_sec:
        raise KeySetError(f"step 2 was {int(waited)} s ago; step 3 needs {min_wait_sec} s: "
                          f"{int(min_wait_sec - waited) + 1} s more")
    found["PREVIOUS"] = {name: value for name, value in previous.items() if name != "privateKeyPem"}
    return _ordered(found)


def emergency(now=None):
    """A leaked key: a set with only a new CURRENT key. Tokens of every other key fail from the next refresh."""
    return [new_key("CURRENT", now)]


def show(keys):
    found = by_state(keys)
    return [f"{state} {key['kid']} {key['createdAt']} {'private' if key.get('privateKeyPem') else 'public'}"
            for state, key in ((state, found[state]) for state in STATES if state in found)]


def main(argv):
    parser = argparse.ArgumentParser(prog="jwt-keys.py", add_help=False)
    parser.add_argument("command", nargs="?")
    parser.add_argument("--min-next-age-sec", type=int, default=PUBLISH_AHEAD_SEC)
    parser.add_argument("--promoted-at")
    parser.add_argument("--min-wait-sec", type=int, default=RETIRE_AFTER_SEC)
    try:
        args = parser.parse_args(argv)
    except SystemExit:
        args = None
    commands = ("init", "add-next", "promote", "retire", "emergency", "show")
    if args is None or args.command not in commands or (args.command == "retire" and not args.promoted_at):
        print(__doc__.strip().splitlines()[2].strip(), file=sys.stderr)
        return 2
    try:
        if args.command == "init":
            result = init()
        elif args.command == "emergency":
            result = emergency()
        else:
            try:
                keys = json.load(sys.stdin)
            except ValueError:
                raise KeySetError("the key set is not JSON") from None
            if args.command == "show":
                print("\n".join(show(keys)))
                return 0
            if args.command == "add-next":
                result = add_next(keys)
            elif args.command == "promote":
                result = promote(keys, min_next_age_sec=args.min_next_age_sec)
            else:
                result = retire(keys, args.promoted_at, min_wait_sec=args.min_wait_sec)
    except KeySetError as refused:
        print(f"jwt-keys: {refused}", file=sys.stderr)
        return 1
    json.dump(result, sys.stdout)
    sys.stdout.write("\n")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
