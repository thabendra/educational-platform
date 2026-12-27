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
        self.assertTrue(pem.startswith("-----BEGIN PRIVATE KEY-----\n"))
        self.assertTrue(pem.rstrip().endswith("-----END PRIVATE KEY-----"))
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


if __name__ == "__main__":
    unittest.main()
