"""Tests of terraform-rules.py (PLT-10 AC-4, AC-10). Run: python3 -m unittest discover -s deploy/ci -p "test_*.py" """
import importlib.util
import os
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
_spec = importlib.util.spec_from_file_location("terraform_rules", os.path.join(HERE, "terraform-rules.py"))
tr = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(tr)


class TerraformRulesTest(unittest.TestCase):

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = self.tmp.name

    def tearDown(self):
        self.tmp.cleanup()

    def write(self, rel, text):
        path = os.path.join(self.root, *rel.split("/"))
        os.makedirs(os.path.dirname(path), exist_ok=True)
        with open(path, "w", encoding="utf-8") as out:
            out.write(text)

    def problems(self):
        return [(f.replace(os.sep, "/"), n, p) for f, n, p in tr.check(self.root)]

    def test_caller_identity_in_a_module_fails_naming_it(self):  # AC-4
        self.write("modules/network/main.tf", 'resource "aws_vpc" "this" {}\n\ndata "aws_caller_identity" "me" {}\n')
        [(path, line, problem)] = self.problems()
        self.assertEqual(("modules/network/main.tf", 3), (path, line))
        self.assertIn('data "aws_caller_identity" "me"', problem)

    def test_policy_documents_and_other_providers_are_allowed(self):
        self.write("modules/iam/main.tf", 'data "aws_iam_policy_document" "assume" {}\n'
                                          'data "tls_certificate" "github" {}\n')
        self.assertEqual([], self.problems())

    def test_envs_local_may_use_data_sources(self):  # it talks to LocalStack
        self.write("envs/local/main.tf", 'data "aws_region" "current" {}\n')
        self.assertEqual([], self.problems())

    def test_only_ci_tfvars_are_allowed(self):  # AC-10
        self.write("envs/aws/ci.tfvars", 'account_id = "123456789012"\n')
        self.write("envs/aws/prod.tfvars", 'account_id = "999999999999"\n')
        self.write("modules/x/ci.tfvars", "a = 1\n")
        found = sorted(p for p, _, _ in self.problems())
        self.assertEqual(["envs/aws/prod.tfvars", "modules/x/ci.tfvars"], found)

    def test_provider_caches_are_skipped(self):
        self.write("envs/aws/.terraform/modules/x/main.tf", 'data "aws_region" "r" {}\n')
        self.assertEqual([], self.problems())

    def test_the_repository(self):
        self.assertEqual([], tr.check(os.path.join(HERE, "..", "terraform")))

    def test_main_exit_code(self):
        self.write("envs/aws/main.tf", 'data "aws_partition" "p" {}\n')
        self.assertEqual(1, tr.main([self.root]))


if __name__ == "__main__":
    unittest.main()
