"""Tests of trivy-report.py (PLT-09). Run: python3 -m unittest discover -s deploy/ci -p "test_*.py" """
import importlib.util
import json
import os
import tempfile
import unittest

_spec = importlib.util.spec_from_file_location(
    "trivy_report", os.path.join(os.path.dirname(os.path.abspath(__file__)), "trivy-report.py"))
tr = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(tr)


def vuln(cve, pkg, installed, fixed, severity="HIGH"):
    return {"VulnerabilityID": cve, "PkgName": pkg, "InstalledVersion": installed, "FixedVersion": fixed,
            "Severity": severity}


# As Trivy 0.77.0 reported platform-outbox's lockfile before the version floors (local run, 2026-12-19).
OUTBOX = "libs/platform-outbox/gradle.lockfile"
BEFORE = {"Results": [
    {"Target": "libs/platform-core/gradle.lockfile", "Type": "gradle"},
    {"Target": OUTBOX, "Type": "gradle", "Vulnerabilities": [
        vuln("CVE-2026-40542", "org.apache.httpcomponents.client5:httpclient5", "5.6", "5.6.1"),
        vuln("CVE-2026-54399", "org.apache.httpcomponents.core5:httpcore5", "5.4", "5.4.3, 5.5-beta2"),
        vuln("CVE-2026-54399", "org.apache.httpcomponents.core5:httpcore5", "5.4.2", "5.4.3, 5.5-beta2"),
        vuln("CVE-2026-54428", "org.apache.httpcomponents.core5:httpcore5-h2", "5.4", "5.4.3, 5.5-beta2"),
    ]},
]}


class TrivyReportTest(unittest.TestCase):

    def test_high_with_a_fix_fails(self):  # AC-8
        fixable, unfixed, scanned = tr.evaluate(BEFORE)
        self.assertEqual((4, 0, 2), (len(fixable), len(unfixed), scanned))

    def test_without_a_fixed_version_is_listed_but_does_not_fail(self):
        report = {"Results": [{"Target": OUTBOX, "Vulnerabilities": [vuln("CVE-1", "a:b", "1.0", "")]}]}
        fixable, unfixed, _ = tr.evaluate(report)
        self.assertEqual((0, 1), (len(fixable), len(unfixed)))
        self.assertIn("none yet", tr.report("outbox", fixable, unfixed, 1))

    def test_medium_and_low_are_not_counted(self):
        report = {"Results": [{"Target": OUTBOX, "Vulnerabilities": [vuln("CVE-2", "a:b", "1.0", "1.1", "MEDIUM")]}]}
        self.assertEqual(([], [], 1), tr.evaluate(report))

    def test_the_same_finding_twice_counts_once(self):
        twice = vuln("CVE-3", "a:b", "1.0", "1.1", "CRITICAL")
        report = {"Results": [{"Target": OUTBOX, "Vulnerabilities": [twice, dict(twice)]}]}
        self.assertEqual(1, len(tr.evaluate(report)[0]))

    def test_main_exit_codes_and_summary(self):
        with tempfile.TemporaryDirectory() as tmp:
            def write(name, data):
                path = os.path.join(tmp, name)
                with open(path, "w", encoding="utf-8") as out:
                    json.dump(data, out)
                return path
            summary = os.path.join(tmp, "summary.md")
            self.assertEqual(1, tr.main(["--name", "libs", "--summary", summary, write("before.json", BEFORE)]))
            clean = {"Results": [{"Target": OUTBOX, "Type": "gradle"}]}
            self.assertEqual(0, tr.main(["--name", "libs", "--summary", summary, write("after.json", clean)]))
            self.assertEqual(1, tr.main(["--name", "libs", "--summary", summary, write("none.json", {})]))
            # Two lockfiles handed in, one scanned: one was not recognised, so nothing may pass silently.
            self.assertEqual(1, tr.main(["--name", "libs", "--expected", "2", "--summary", summary,
                                         write("short.json", clean)]))
            with open(summary, encoding="utf-8") as text:
                written = text.read()
        self.assertIn("| HIGH | CVE-2026-40542 | `org.apache.httpcomponents.client5:httpclient5` | 5.6 | 5.6.1 | "
                      f"`{OUTBOX}` |", written)
        self.assertIn("No HIGH or CRITICAL vulnerability.", written)

    def test_an_image_report(self):  # AC-10: the image is scanned before it is pushed
        image = {"Results": [
            {"Target": "ghcr.io/o/sparta-hello:abc (ubuntu 24.04)", "Type": "ubuntu",
             "Vulnerabilities": [vuln("CVE-2026-1", "libssl3t64", "3.0.13-0ubuntu3.5", "3.0.13-0ubuntu3.6")]},
            {"Target": "app/BOOT-INF/lib/netty-codec-4.2.1.jar", "Type": "jar"},
        ]}
        fixable, unfixed, scanned = tr.evaluate(image)
        self.assertEqual((1, 0, 2), (len(fixable), len(unfixed), scanned))
        text = tr.report("hello", fixable, unfixed, scanned, image=True)
        self.assertIn("### Image (Trivy): hello", text)
        self.assertIn("| HIGH | CVE-2026-1 | `libssl3t64` | 3.0.13-0ubuntu3.5 | 3.0.13-0ubuntu3.6 |", text)


if __name__ == "__main__":
    unittest.main()
