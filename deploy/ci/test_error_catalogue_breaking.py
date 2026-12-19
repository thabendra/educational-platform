"""Tests of error-catalogue-breaking.py (PLT-09). Run: python3 -m unittest discover -s deploy/ci -p "test_*.py" """
import importlib.util
import os
import tempfile
import unittest

_spec = importlib.util.spec_from_file_location(
    "catalogue", os.path.join(os.path.dirname(os.path.abspath(__file__)), "error-catalogue-breaking.py"))
ec = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(ec)

BASE = """
catalogue: SPARTA error codes
codes:
  USERNAME_TAKEN: {http: 409, grpc: ALREADY_EXISTS, message: "That username is taken", retry: NEVER}
  RATE_LIMITED: {http: 429, grpc: RESOURCE_EXHAUSTED, message: "Too many requests", retry: LATER}
  NOT_FOUND: {http: 404, grpc: NOT_FOUND, message: "Not found", retry: NEVER}
"""


class ErrorCatalogueBreakingTest(unittest.TestCase):

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.base = self.write("base.yaml", BASE)

    def tearDown(self):
        self.tmp.cleanup()

    def write(self, name, text):
        path = os.path.join(self.tmp.name, name)
        with open(path, "w", encoding="utf-8") as out:
            out.write(text)
        return path

    def run_check(self, head_text):
        summary = os.path.join(self.tmp.name, "summary.md")
        code = ec.main(["--base", self.base, "--head", self.write("head.yaml", head_text), "--summary", summary])
        with open(summary, encoding="utf-8") as text:
            return code, text.read()

    def test_a_removed_code_fails(self):  # AC-6, CON-03 AC-2
        code, summary = self.run_check(BASE.replace(
            '  USERNAME_TAKEN: {http: 409, grpc: ALREADY_EXISTS, message: "That username is taken", retry: NEVER}\n', ""))
        self.assertEqual(1, code)
        self.assertIn("`USERNAME_TAKEN`", summary)

    def test_a_renamed_code_is_a_removal(self):
        code, summary = self.run_check(BASE.replace("USERNAME_TAKEN:", "NAME_TAKEN:"))
        self.assertEqual(1, code)
        self.assertIn("removed or renamed", summary)
        self.assertIn("New: `NAME_TAKEN`", summary)

    def test_a_new_code_and_a_new_message_are_fine(self):
        head = BASE.replace('"Not found"', '"We could not find that"') \
            + '  VIDEO_GONE: {http: 410, grpc: NOT_FOUND, message: "Gone", retry: NEVER}\n'
        code, summary = self.run_check(head)
        self.assertEqual(0, code)
        self.assertIn("New: `VIDEO_GONE`", summary)

    def test_a_changed_status_is_a_warning_only(self):
        code, summary = self.run_check(BASE.replace("http: 429", "http: 503"))
        self.assertEqual(0, code)
        self.assertIn("| `RATE_LIMITED` | http | 429 | 503 |", summary)

    def test_no_catalogue_on_the_base_is_not_breaking(self):
        self.base = os.path.join(self.tmp.name, "missing.yaml")
        code, summary = self.run_check(BASE)
        self.assertEqual(0, code)
        self.assertIn("nothing to compare", summary)

    def test_the_real_catalogue_against_itself(self):
        real = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "..", "contracts", "errors",
                            "error-catalogue.yaml")
        removed, added, changed = ec.compare(ec.load(real), ec.load(real))
        self.assertEqual(([], [], []), (removed, added, changed))
        self.assertGreater(len(ec.load(real)), 50)


if __name__ == "__main__":
    unittest.main()
