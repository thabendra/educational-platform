"""Tests of sonar-report.py (PLT-09). Run: python3 -m unittest discover -s deploy/ci -p "test_*.py" """
import importlib.util
import json
import os
import tempfile
import unittest

_spec = importlib.util.spec_from_file_location(
    "sonar_report", os.path.join(os.path.dirname(os.path.abspath(__file__)), "sonar-report.py"))
sr = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(sr)


def issue(key, rule, *impacts, line=18, path="src/main/java/com/sparta/hello/SonarProbe.java"):
    return {"key": key, "rule": rule, "component": f"sparta-hello:{path}", "line": line, "severity": "MAJOR",
            "message": "Make sure using a dynamically formatted SQL query is safe here.",
            "impacts": [{"softwareQuality": q, "severity": s} for q, s in impacts]}


# As SonarQube Community 26.12 reported it for a string-built query (local run, 2026-12-19).
SQL = issue("a", "java:S2077", ("SECURITY", "MEDIUM"), ("MAINTAINABILITY", "LOW"))
SLOW_REGEX = issue("b", "java:S8786", ("RELIABILITY", "MEDIUM"), path="src/test/java/X.java")
MEASURES = {"component": {"measures": [{"metric": "files", "value": "7"}, {"metric": "ncloc", "value": "151"},
                                       {"metric": "coverage", "value": "92.3"}]}}


class SonarReportTest(unittest.TestCase):

    def test_string_built_sql_fails_although_sonarqube_rates_it_medium(self):  # AC-9
        issues, *_ = sr.evaluate([{"issues": [SQL]}], {"hotspots": []}, MEASURES)
        self.assertEqual(["java:S2077"], [i["rule"] for i in issues])

    def test_medium_reliability_or_maintainability_does_not_fail(self):
        self.assertFalse(sr.failing_issue(SLOW_REGEX))
        self.assertFalse(sr.failing_issue(issue("c", "java:S1", ("MAINTAINABILITY", "MEDIUM"))))
        self.assertFalse(sr.failing_issue(issue("d", "java:S2", ("SECURITY", "LOW"), ("RELIABILITY", "MEDIUM"))))

    def test_blocker_or_high_in_any_quality_fails(self):
        self.assertTrue(sr.failing_issue(issue("e", "java:S3", ("RELIABILITY", "HIGH"))))
        self.assertTrue(sr.failing_issue(issue("f", "java:S4", ("MAINTAINABILITY", "BLOCKER"))))

    def test_an_issue_in_both_answers_counts_once(self):
        issues, *_ = sr.evaluate([{"issues": [SQL]}, {"issues": [SQL, SLOW_REGEX]}], {"hotspots": []}, MEASURES)
        self.assertEqual(1, len(issues))

    def test_only_high_probability_hotspots_fail(self):
        hotspots = {"hotspots": [{"ruleKey": "java:S5332", "vulnerabilityProbability": "LOW"},
                                 {"ruleKey": "java:S4790", "vulnerabilityProbability": "HIGH", "component": "k:A.java"}]}
        _, high, to_review, _, _ = sr.evaluate([], hotspots, MEASURES)
        self.assertEqual((["java:S4790"], 2), ([h["ruleKey"] for h in high], to_review))

    def test_nothing_analysed_fails(self):
        *_, nothing = sr.evaluate([], {"hotspots": []}, {"component": {"measures": []}})
        self.assertTrue(nothing)

    def test_main_writes_the_summary_and_exits_1_on_a_finding(self):
        with tempfile.TemporaryDirectory() as tmp:
            def write(name, data):
                path = os.path.join(tmp, name)
                with open(path, "w", encoding="utf-8") as out:
                    json.dump(data, out)
                return path
            summary = os.path.join(tmp, "summary.md")
            args = ["--key", "sparta-hello", "--hotspots", write("h.json", {"hotspots": []}),
                    "--measures", write("m.json", MEASURES), "--summary", summary]
            self.assertEqual(0, sr.main(args + [write("clean.json", {"issues": [SLOW_REGEX]})]))
            self.assertEqual(1, sr.main(args + [write("sql.json", {"issues": [SQL]})]))
            with open(summary, encoding="utf-8") as text:
                report = text.read()
        self.assertIn("Analysed 7 files, 151 lines of code, coverage 92.3 %", report)
        self.assertIn("| security MEDIUM, maintainability LOW | MAJOR | java:S2077 | "
                      "`src/main/java/com/sparta/hello/SonarProbe.java:18` |", report)


if __name__ == "__main__":
    unittest.main()
