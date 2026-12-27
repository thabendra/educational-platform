"""Tests of scripts/ops/jwt-keys.py (ACC-01): the key set follows every rule Account's KeySetParser checks.
Run: python3 -m unittest discover -s deploy/ci -p "test_*.py" (needs the openssl command)"""
import base64
import datetime
import importlib.util
import io
import json
import os
import re
import subprocess
import unittest
import uuid
from contextlib import redirect_stdout

_path = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "..", "scripts", "ops", "jwt-keys.py")
_spec = importlib.util.spec_from_file_location("jwt_keys", _path)
jk = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(jk)


# The PEM markers, built so the secret scanner (gitleaks) doesn't take these tests for a key.
PEM_LABEL = "PRIVATE" + " KEY"
PEM_BEGIN, PEM_END = f"-----BEGIN {PEM_LABEL}-----", f"-----END {PEM_LABEL}-----"


def _int(b64url):
    return int.from_bytes(base64.urlsafe_b64decode(b64url + "=" * (-len(b64url) % 4)), "big")


class JwtKeysTest(unittest.TestCase):

    @classmethod
    def setUpClass(cls):
        cls.key = jk.new_key("CURRENT", now=datetime.datetime(2026, 12, 1, 10, 0, 0, 123456,
                                                               tzinfo=datetime.timezone.utc))

    def test_an_entry_has_exactly_the_fields_of_the_key_set(self):
        self.assertEqual({"kid", "state", "privateKeyPem", "publicJwk", "createdAt"}, set(self.key))
        self.assertEqual("CURRENT", self.key["state"])
        self.assertEqual("2026-12-01T10:00:00Z", self.key["createdAt"])   # ISO-8601, whole seconds, UTC

    def test_the_kid_is_a_lower_case_uuid_v7_of_the_creation_time(self):
        kid = uuid.UUID(self.key["kid"])
        self.assertEqual(7, kid.version)
        self.assertEqual(str(kid), self.key["kid"])
        self.assertEqual(int(datetime.datetime(2026, 12, 1, 10, tzinfo=datetime.timezone.utc).timestamp() * 1000),
                         kid.int >> 80)
        self.assertNotEqual(jk.uuid7(1), jk.uuid7(1))   # random bits differ

    def test_the_public_jwk_is_exactly_the_public_parts_of_an_rs256_signing_key(self):
        jwk = self.key["publicJwk"]
        self.assertEqual({"kty", "n", "e", "kid", "alg", "use"}, set(jwk))
        self.assertEqual(("RSA", "RS256", "sig", self.key["kid"]), (jwk["kty"], jwk["alg"], jwk["use"], jwk["kid"]))
        self.assertEqual(2048, _int(jwk["n"]).bit_length())
        self.assertEqual("AQAB", jwk["e"])
        self.assertNotIn("=", jwk["n"])   # base64url without padding

    def test_the_private_key_is_pkcs8_of_the_same_pair(self):
        pem = self.key["privateKeyPem"]
        self.assertTrue(pem.startswith(PEM_BEGIN + "\n"))
        self.assertTrue(pem.rstrip().endswith(PEM_END))
        self.assertNotIn("\r", pem)
        out = subprocess.run(["openssl", "rsa", "-noout", "-modulus"], input=pem.encode(), capture_output=True,
                             check=True).stdout.decode()
        self.assertEqual(_int(self.key["publicJwk"]["n"]), int(re.search(r"Modulus=(\w+)", out).group(1), 16))

    def test_init_prints_a_set_with_one_current_key(self):
        out = io.StringIO()
        with redirect_stdout(out):
            self.assertEqual(0, jk.main(["init"]))
        keys = json.loads(out.getvalue())
        self.assertEqual(["CURRENT"], [key["state"] for key in keys])

    def test_a_wrong_state_or_command_is_refused(self):
        with self.assertRaises(ValueError):
            jk.new_key("ACTIVE")
        self.assertEqual(2, jk.main([]))
        self.assertEqual(2, jk.main(["rotate"]))
        self.assertEqual(2, jk.main(["retire"]))   # needs --promoted-at, the time of step 2


T0 = datetime.datetime(2026, 12, 1, 10, 0, 0, tzinfo=datetime.timezone.utc)


def _at(seconds):
    return T0 + datetime.timedelta(seconds=seconds)


def _fake(state, kid, created=T0, private=True):
    """An entry for the rules of a change; the key material only needs to be there (Account checks it)."""
    entry = {"kid": kid, "state": state, "publicJwk": {"kid": kid}, "createdAt": jk.iso(created)}
    if private:
        entry["privateKeyPem"] = f"pem of {kid}"
    return entry


def _states(keys):
    return [(key["state"], key["kid"], "privateKeyPem" in key) for key in keys]


class RotationTest(unittest.TestCase):
    """The steps of §8.5: add NEXT, promote after publish-ahead-sec, retire after 1 hour; and the emergency."""

    def test_step_1_adds_a_next_key_and_drops_the_old_public_only_previous(self):
        keys = jk.add_next([_fake("CURRENT", "k2"), _fake("PREVIOUS", "k1", private=False)], now=_at(0))
        self.assertEqual(["NEXT", "CURRENT"], [key["state"] for key in keys])
        self.assertEqual(("CURRENT", "k2", True), _states(keys)[1])
        self.assertTrue(keys[0]["privateKeyPem"].startswith(PEM_BEGIN))
        self.assertEqual("2026-12-01T10:00:00Z", keys[0]["createdAt"])

    def test_step_1_waits_for_step_3_and_runs_once(self):
        with self.assertRaisesRegex(jk.KeySetError, "PREVIOUS k1 still has its private key: run step 3 first"):
            jk.add_next([_fake("CURRENT", "k2"), _fake("PREVIOUS", "k1")])
        with self.assertRaisesRegex(jk.KeySetError, "NEXT key already .k2.: run step 2"):
            jk.add_next([_fake("NEXT", "k2"), _fake("CURRENT", "k1")])

    def test_step_2_only_after_publish_ahead_sec(self):
        keys = [_fake("NEXT", "k2", created=T0), _fake("CURRENT", "k1")]
        with self.assertRaisesRegex(jk.KeySetError, r"NEXT k2 is 599 s old; step 2 needs 600 s .*: 2 s more"):
            jk.promote(keys, now=_at(599))
        self.assertEqual([("CURRENT", "k2", True), ("PREVIOUS", "k1", True)], _states(jk.promote(keys, now=_at(600))))

    def test_step_2_needs_a_next_key_and_no_previous(self):
        with self.assertRaisesRegex(jk.KeySetError, "no NEXT key: run step 1"):
            jk.promote([_fake("CURRENT", "k1")], now=_at(9999))
        with self.assertRaisesRegex(jk.KeySetError, "PREVIOUS key .k0.: step 1 removes it first"):
            jk.promote([_fake("NEXT", "k2"), _fake("CURRENT", "k1"), _fake("PREVIOUS", "k0", private=False)],
                       now=_at(9999))

    def test_step_3_removes_the_private_key_of_previous_after_an_hour(self):
        keys = [_fake("CURRENT", "k2"), _fake("PREVIOUS", "k1")]
        with self.assertRaisesRegex(jk.KeySetError, "step 2 was 3599 s ago; step 3 needs 3600 s: 2 s more"):
            jk.retire(keys, jk.iso(T0), now=_at(3599))
        retired = jk.retire(keys, jk.iso(T0), now=_at(3600))
        self.assertEqual([("CURRENT", "k2", True), ("PREVIOUS", "k1", False)], _states(retired))
        self.assertEqual({"kid": "k1"}, retired[1]["publicJwk"])   # still published
        with self.assertRaisesRegex(jk.KeySetError, "no PREVIOUS key with a private key"):
            jk.retire(retired, jk.iso(T0), now=_at(9999))

    def test_a_whole_rotation_twice(self):
        keys = [_fake("CURRENT", "k1")]
        for _ in range(2):
            keys = jk.add_next(keys, now=_at(0))
            new = keys[0]["kid"]
            keys = jk.retire(jk.promote(keys, now=_at(600)), jk.iso(_at(600)), now=_at(4200))
            self.assertEqual([("CURRENT", new, True), ("PREVIOUS", keys[1]["kid"], False)], _states(keys))

    def test_the_emergency_leaves_only_a_new_current_key(self):
        keys = jk.emergency(now=_at(0))
        self.assertEqual(["CURRENT"], [key["state"] for key in keys])
        self.assertTrue(keys[0]["privateKeyPem"])

    def test_a_set_a_change_cannot_start_from(self):
        for keys, reason in (({"kid": "k1"}, "not a JSON array"),
                             ([_fake("NEXT", "k2")], "no CURRENT key"),
                             ([_fake("CURRENT", "k1"), _fake("CURRENT", "k2")], "more than one CURRENT"),
                             ([_fake("CURRENT", "k1"), _fake("NEXT", "k2", private=False)], "NEXT key k2 has no"),
                             ([_fake("ACTIVE", "k1")], "state is not")):
            with self.subTest(reason), self.assertRaisesRegex(jk.KeySetError, reason):
                jk.add_next(keys)

    def test_show_names_kids_and_states_never_key_material(self):
        lines = jk.show([_fake("CURRENT", "k2"), _fake("PREVIOUS", "k1", private=False)])
        self.assertEqual(["CURRENT k2 2026-12-01T10:00:00Z private", "PREVIOUS k1 2026-12-01T10:00:00Z public"], lines)
        self.assertNotIn("pem of", "\n".join(lines))

    def test_a_refused_change_exits_1_and_writes_no_set(self):
        script = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "..", "scripts", "ops", "jwt-keys.py")
        python = "python" if os.name == "nt" else "python3"
        run = subprocess.run([python, script, "promote"], input=json.dumps([_fake("CURRENT", "k1")]),
                             capture_output=True, text=True, check=False)
        self.assertEqual((1, ""), (run.returncode, run.stdout))
        self.assertIn("jwt-keys: there is no NEXT key: run step 1", run.stderr)


class CatalogueTest(unittest.TestCase):
    """The waits are the catalogue's settings (contracts/config/config-catalogue.yaml)."""

    @staticmethod
    def default(service, key):
        path = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "..", "contracts", "config",
                            "config-catalogue.yaml")
        with open(path, encoding="utf-8") as f:
            text = f.read()
        section = re.search(rf"^  {service}:\n(.*?)(?=^  \S|\Z)", text, re.M | re.S).group(1)
        return int(re.search(rf"^    {re.escape(key)}:\n(?:      .*\n)*?      default: (\d+)", section, re.M).group(1))

    def test_publish_ahead_is_account_jwt_publish_ahead_sec(self):
        self.assertEqual(self.default("account", "jwt.publish-ahead-sec"), jk.PUBLISH_AHEAD_SEC)


if __name__ == "__main__":
    unittest.main()
