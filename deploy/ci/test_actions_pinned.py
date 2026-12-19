"""Tests of actions-pinned.py (PLT-09 AC-13). Run: python3 -m unittest discover -s deploy/ci -p "test_*.py" """
import importlib.util
import os
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
_spec = importlib.util.spec_from_file_location("actions_pinned", os.path.join(HERE, "actions-pinned.py"))
ap = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(ap)

SHA = "3d3c42e5aac5ba805825da76410c181273ba90b1"


class ActionsPinnedTest(unittest.TestCase):

    def check(self, text):
        with tempfile.NamedTemporaryFile("w", suffix=".yml", delete=False, encoding="utf-8") as workflow:
            workflow.write(text)
        try:
            return [why for _, _, _, why in ap.check([workflow.name])[0]]
        finally:
            os.remove(workflow.name)

    def test_a_commit_with_its_version_is_fine(self):
        self.assertEqual([], self.check(f"    steps:\n      - uses: actions/checkout@{SHA}   # v7.0.1\n"))

    def test_a_path_inside_a_repository_is_fine(self):
        self.assertEqual([], self.check(f"      - uses: gradle/actions/setup-gradle@{SHA} # v6.5.0\n"))

    def test_own_workflows_and_actions_are_fine(self):
        self.assertEqual([], self.check("    uses: ./.github/workflows/_service.yml\n"))

    def test_a_tag_or_a_branch_fails(self):
        self.assertEqual(2, len(self.check("      - uses: actions/checkout@v4\n      - uses: org/tool@main\n")))

    def test_a_short_commit_fails(self):
        self.assertEqual(["not pinned to a full commit id (40 hex characters)"],
                         self.check("      - uses: actions/checkout@3d3c42e\n"))

    def test_a_commit_without_its_version_fails(self):
        self.assertEqual(["pinned, but without the version as a comment (# v1.2.3)"],
                         self.check(f"      - uses: actions/checkout@{SHA}\n"))

    def test_a_docker_image_needs_a_digest(self):
        self.assertEqual(["image without a sha256 digest"], self.check("      - uses: docker://alpine:3.22\n"))
        self.assertEqual([], self.check("      - uses: docker://alpine@sha256:" + "a" * 64 + "\n"))

    def test_quoted_references_are_read(self):
        self.assertEqual(1, len(self.check("      - uses: 'actions/checkout@v4'\n")))

    def test_the_repository_workflows(self):
        files = ap.default_files(os.path.join(HERE, "..", ".."))
        found, seen = ap.check(files)
        self.assertEqual([], found)
        self.assertGreater(seen, 10)


if __name__ == "__main__":
    unittest.main()
