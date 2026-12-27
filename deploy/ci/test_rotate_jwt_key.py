"""Tests of scripts/ops/rotate-jwt-key.sh aws (ACC-01) against a fake aws command: what it reads and writes in
Secrets Manager, the tag of step 2 and the rotation log. The local mode and the pod checks of step 2 are tried on
kind (a whole rotation), since they need a cluster.
Run: python3 -m unittest discover -s deploy/ci -p "test_*.py" (needs bash and openssl)"""
import json
import os
import shutil
import subprocess
import tempfile
import unittest

_here = os.path.dirname(os.path.abspath(__file__))
SCRIPT = os.path.join(_here, "..", "..", "scripts", "ops", "rotate-jwt-key.sh").replace("\\", "/")
BASH = shutil.which("bash") or "bash"   # on Windows Git Bash; a bare "bash" there can be WSL's

# Keeps the secret's value in $FAKE_AWS/secret and the tag in $FAKE_AWS/tag; refuses anything else.
FAKE_AWS = r"""#!/usr/bin/env bash
set -eu
store="$FAKE_AWS"
echo "$*" >>"$store/calls"
case "$1 $2" in
  "secretsmanager get-secret-value")
    [ -s "$store/secret" ] || { echo "ResourceNotFoundException" >&2; exit 254; }
    cat "$store/secret" ;;
  "secretsmanager put-secret-value")
    while [ $# -gt 0 ]; do [ "$1" = --secret-string ] && cp "${2#file://}" "$store/secret"; shift; done ;;
  "secretsmanager describe-secret")
    if [ -s "$store/tag" ]; then cat "$store/tag"; else echo None; fi ;;
  "secretsmanager tag-resource")
    while [ $# -gt 0 ]; do [ "$1" = --tags ] && echo "${2#*Value=}" >"$store/tag"; shift; done ;;
  *) echo "fake aws: unexpected $*" >&2; exit 1 ;;
esac
"""


class RotateAwsTest(unittest.TestCase):

    def setUp(self):
        self.dir = tempfile.mkdtemp()
        bin_dir = os.path.join(self.dir, "bin")
        os.mkdir(bin_dir)
        with open(os.path.join(bin_dir, "aws"), "w", newline="\n") as f:
            f.write(FAKE_AWS)
        os.chmod(os.path.join(bin_dir, "aws"), 0o755)
        self.log = os.path.join(self.dir, "log.md")
        self.env = dict(os.environ, FAKE_AWS=self.dir.replace("\\", "/"), SPARTA_ROTATION_LOG=self.log,
                        PATH=bin_dir + os.pathsep + os.environ["PATH"])
        self.env.pop("SPARTA_KUBE_CONTEXT", None)

    def tearDown(self):
        shutil.rmtree(self.dir, ignore_errors=True)

    def run_script(self, *args):
        return subprocess.run([BASH, SCRIPT, "aws", *args], env=self.env, capture_output=True, text=True,
                              check=False)

    def secret(self):
        with open(os.path.join(self.dir, "secret"), encoding="utf-8") as f:
            return json.load(f)

    def states(self):
        return [key["state"] for key in self.secret()]

    def test_init_writes_one_current_key_once_and_logs_it(self):
        run = self.run_script("init")
        self.assertEqual(0, run.returncode, run.stderr)
        self.assertEqual(["CURRENT"], self.states())
        kid = self.secret()[0]["kid"]
        with open(self.log, encoding="utf-8") as f:
            self.assertRegex(f.read(), rf"\| \d{{4}}-\d\d-\d\dT[\d:]+Z \| init \| {kid} \|")
        again = self.run_script("init")
        self.assertEqual(1, again.returncode)
        self.assertIn("already holds a key set", again.stderr)

    def test_step1_adds_next_and_step2_waits_for_publish_ahead(self):
        self.run_script("init")
        step1 = self.run_script("step1")
        self.assertEqual(0, step1.returncode, step1.stderr)
        self.assertEqual(["NEXT", "CURRENT"], self.states())
        step2 = self.run_script("step2")   # NEXT is seconds old: refused before any cluster is asked
        self.assertEqual(1, step2.returncode)
        self.assertIn("step 2 needs 600 s (account.jwt.publish-ahead-sec)", step2.stderr)
        self.assertEqual(["NEXT", "CURRENT"], self.states())

    def test_the_kind_waits_cannot_be_shortened_on_aws(self):
        self.run_script("init")
        self.run_script("step1")
        self.env["SPARTA_ROTATE_PUBLISH_AHEAD_SEC"] = "0"
        self.assertIn("step 2 needs 600 s", self.run_script("step2").stderr)

    def test_step3_needs_the_time_of_step_2(self):
        self.run_script("init")
        run = self.run_script("step3")
        self.assertEqual(1, run.returncode)
        self.assertIn("no time of step 2", run.stderr)

    def test_the_emergency_leaves_one_new_current_key_and_logs_it(self):
        self.run_script("init")
        self.run_script("step1")
        before = {key["kid"] for key in self.secret()}
        run = self.run_script("--emergency")
        self.assertEqual(0, run.returncode, run.stderr)
        self.assertEqual(["CURRENT"], self.states())
        self.assertNotIn(self.secret()[0]["kid"], before)
        with open(self.log, encoding="utf-8") as f:
            self.assertIn("| emergency |", f.read())

    def test_no_key_material_on_the_screen(self):
        out = self.run_script("init")
        step1 = self.run_script("step1")
        for run in (out, step1):
            self.assertNotIn("PRIVATE KEY", run.stdout + run.stderr)
            self.assertNotIn('"n":', run.stdout + run.stderr)

    def test_a_wrong_mode_or_step_shows_the_usage(self):
        run = subprocess.run([BASH, SCRIPT, "aws", "rotate"], env=self.env, capture_output=True, text=True,
                             check=False)
        self.assertEqual(2, run.returncode)
        self.assertIn("rotate-jwt-key.sh <local|aws> <step>", run.stderr)


if __name__ == "__main__":
    unittest.main()
