"""Tests of affected-services.py (PLT-09). Run: python3 -m unittest discover -s deploy/ci -p "test_*.py" """
import contextlib
import glob
import io
import importlib.util
import os
import re
import shutil
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.normpath(os.path.join(HERE, "..", ".."))
_spec = importlib.util.spec_from_file_location("affected_services", os.path.join(HERE, "affected-services.py"))
af = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(af)

# A small repo: shop uses lib web, web uses lib core (and only tests with lib events), core reads contracts/errors.
FILES = {
    "services/shop/build.gradle.kts": 'dependencies {\n    implementation(project(":libs:web"))\n}\n',
    "services/_template/build.gradle.kts": 'dependencies {\n    implementation(project(":libs:core"))\n}\n',
    "services/old/build.gradle.kts": "plugins { java }\n",
    "services/old/settings.gradle.kts": 'rootProject.name = "old"\n',
    "libs/web/build.gradle.kts": ('dependencies {\n    api(project(":libs:core"))\n'
                                  '    testImplementation(project(":libs:events"))\n}\n'),
    "libs/core/build.gradle.kts": ('val catalogue = rootProject.layout.projectDirectory.file('
                                   '"contracts/errors/error-catalogue.yaml")\n'),
    "libs/events/build.gradle.kts": 'val c = rootProject.layout.projectDirectory.file("contracts/asyncapi/events.yaml")\n',
    "sparta-spec/backend/03-shop/SHP-01-cart.yml": "id: SHP-01\ntitle: cart\n",
    "status/specs-done.txt": "PLT-01\n",
}


class AffectedTest(unittest.TestCase):

    @classmethod
    def setUpClass(cls):
        cls.dir = tempfile.mkdtemp()
        for path, text in FILES.items():
            full = os.path.join(cls.dir, path)
            os.makedirs(os.path.dirname(full), exist_ok=True)
            with open(full, "w", encoding="utf-8") as f:
                f.write(text)
        cls.repo = af.Repo(cls.dir)

    @classmethod
    def tearDownClass(cls):
        shutil.rmtree(cls.dir)

    def run_for(self, *files, done_ids=frozenset()):
        return sorted(self.repo.affected(list(files), set(done_ids)))

    def test_a_folder_with_its_own_settings_has_no_pipeline(self):
        self.assertEqual(["_template", "shop"], self.repo.services)

    def test_its_own_folder(self):
        self.assertEqual(["shop"], self.run_for("services/shop/src/main/java/A.java"))

    def test_a_library_it_uses_through_another_one(self):
        self.assertEqual(["shop"], self.run_for("libs/core/src/main/java/C.java"))

    def test_a_library_only_used_by_another_librarys_tests_starts_nothing(self):
        self.assertEqual([], self.run_for("libs/events/src/main/java/E.java"))

    def test_the_contract_a_used_library_reads(self):
        self.assertEqual(["shop"], self.run_for("contracts/errors/error-catalogue.yaml"))
        self.assertEqual([], self.run_for("contracts/asyncapi/events.yaml"))

    def test_the_template_runs_for_its_folder_and_the_shared_build_only(self):
        self.assertEqual(["_template"], self.run_for("services/_template/src/main/java/App.java"))
        self.assertEqual(["_template", "shop"], self.run_for("gradle/libs.versions.toml"))
        self.assertEqual(["_template", "shop"], self.run_for(".github/workflows/_service.yml"))
        self.assertEqual(["shop"], self.run_for("libs/core/build.gradle.kts"))   # the template uses core, but no

    def test_a_ci_script_only_when_the_service_pipeline_runs_it(self):
        self.assertEqual(["shop"], self.run_for("deploy/ci/sonar-gate.sh"))
        self.assertEqual([], self.run_for("deploy/ci/platform-smoke.sh"))
        self.assertEqual([], self.run_for("deploy/ci/test_generate_policies.py"))

    def test_a_markdown_file_starts_no_service_wherever_it_is(self):
        self.assertEqual([], self.run_for("services/shop/README.md", "services/_template/README.md",
                                          "libs/core/README.md", "libs/web/docs/guide.md",
                                          "sparta-spec/backend/03-shop/notes.md"))
        self.assertEqual(["shop"], self.run_for("services/shop/README.md", "services/shop/smoke/smoke.sh"))

    def test_platform_terraform_and_docs_start_no_service(self):
        self.assertEqual([], self.run_for("deploy/platform/allowed-calls.yaml", "deploy/terraform/envs/aws/main.tf",
                                          "README.md", ".github/workflows/infra.yml"))

    def test_its_specs_and_the_contracts_its_coverage_reads(self):
        self.assertEqual(["shop"], self.run_for("sparta-spec/backend/03-shop/SHP-01-cart.yml"))
        self.assertEqual(["shop"], self.run_for("contracts/openapi/shop.yaml"))
        self.assertEqual(["shop"], self.run_for("contracts/graphql/schema.graphqls"))

    def test_specs_done_only_for_the_service_of_the_ids(self):
        self.assertEqual(["shop"], self.run_for("status/specs-done.txt", done_ids={"SHP-01"}))
        self.assertEqual([], self.run_for("status/specs-done.txt", done_ids={"CON-02"}))
        self.assertEqual(["shop"], sorted(self.repo.affected(["status/specs-done.txt"], None)))   # unknown: its specs

    def test_any_librarys_migrations(self):   # the migration upgrade test copies every library's
        self.assertEqual(["shop"], self.run_for("libs/events/src/main/resources/db/migration/V1__e.sql"))

    def test_main_prints_the_list_and_the_reasons(self):
        summary = os.path.join(self.dir, "summary.md")
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            self.assertEqual(0, af.main(["--root", self.dir, "--files", '["libs/core/x"]', "--summary", summary]))
        self.assertEqual('["shop"]', out.getvalue().strip())
        with open(summary, encoding="utf-8") as f:
            self.assertIn("**shop**: libs/core", f.read())


class RealRepoTest(unittest.TestCase):
    """The real services, libraries and pipeline."""

    repo = af.Repo(ROOT)

    def test_a_change_like_con_02s_needs_only_the_services_of_the_grpc_client(self):
        # Only the services that use libs/contracts-grpc, which reads client-policies.yaml: hello (CON-02), account
        # (its Video call, ACC-07), video (its Account sync call, VID-01), engagement and chat (their two sync calls,
        # ENG-01, CHT-01) through libs/platform-grpc-client, and
        # worker through libs/contracts-test (its EventContract, WRK-01), whose GrpcStub brings libs/contracts-grpc
        # along.
        files = ["libs/platform-grpc-client/src/main/java/X.java", "contracts/proto/client-policies.yaml",
                 "deploy/ci/platform-smoke.sh", "deploy/platform/allowed-calls.yaml", "services/hello/build.gradle.kts"]
        self.assertEqual(["account", "chat", "engagement", "hello", "video", "worker"],
                         sorted(self.repo.affected(files, set())))

    # Paths the service pipeline's files name that are no input of it, and why.
    NOT_INPUTS = {
        "deploy/platform": "chart-check.sh --platform (infra), not its chart mode",
        "deploy/platform/install.sh": "chart-check.sh --platform (infra)",
        "deploy/terraform": "security-scan.sh config (infra)",
        "deploy/local": "the local cluster (up.sh, lib.sh, versions.env): the platform smoke checks it",
        "deploy/ci/install-kind-tools.sh": "the kind tools: the platform smoke installs them the same way",
        "deploy/local/versions.env": "a comment in chart-check.sh",
        "deploy/local/postgres/build.gradle.kts": "a module of the platform job",
        "deploy/platform/jobs/build.gradle.kts": "a module of the platform job",
        "libs/build.gradle.kts": "the libraries' Sonar project (platform job)",
        "gradle/actions/setup-gradle": "an action's name, not a path",
    }
    COVERED_ELSEWHERE = ("libs/", "services/", "contracts/", "sparta-spec/", "status/")

    def test_every_path_the_service_pipeline_reads_starts_it(self):
        sources = [".github/workflows/_service.yml", "build.gradle.kts", "settings.gradle.kts",
                   *glob.glob(os.path.join(ROOT, "gradle", "build-logic", "src", "main", "kotlin", "*.kts")),
                   *[p for p in af.PIPELINE if p.startswith("deploy/ci/")]]
        missing = set()
        for source in sources:
            with open(os.path.join(ROOT, source), encoding="utf-8") as f:
                text = f.read()
            source = os.path.relpath(os.path.join(ROOT, source), ROOT)
            for path in re.findall(r"(?:deploy|gradle|\.github)/[A-Za-z0-9_./-]*[A-Za-z0-9_-]", text):
                path = path.split("/*")[0].rstrip("/")
                exempt = any(path == n or path.startswith(n + "/") for n in self.NOT_INPUTS)
                if exempt or path.startswith(self.COVERED_ELSEWHERE):
                    continue
                if not any(af.under(path, p) or af.under(path + "/", p) or p.startswith(path + "/")
                           for p in af.BUILD + af.PIPELINE):
                    missing.add(f"{path} (in {source})")
        self.assertEqual(set(), missing, "add each to BUILD or PIPELINE, or to NOT_INPUTS with the reason")


if __name__ == "__main__":
    unittest.main()
