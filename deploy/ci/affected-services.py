#!/usr/bin/env python3
"""Which service pipelines a change needs (PLT-09, A-25): only the services that use what changed.

  python3 deploy/ci/affected-services.py --files '<JSON list of changed paths>' [--base <sha>] [--summary FILE]
        prints the JSON list of services (ci.yml's changes job feeds it to the service matrix)
  python3 deploy/ci/affected-services.py --verify [service ...]
        CI: Gradle's real project dependencies (testRuntimeClasspath) of each service must all be in this script's graph

A service (services/<name>/ with a build.gradle.kts and no settings file of its own) runs when one of these changed:
  - its own folder, or its specs (sparta-spec/backend/NN-<name>/), or an ID of its specs in status/specs-done.txt
  - a library it uses, followed through the libraries' own project(":libs:...") dependencies; a library includes
    the contract files its build reads (contracts/proto for contracts-grpc, contracts/errors for platform-core, ...)
  - the build every service shares (BUILD), and what its pipeline runs (PIPELINE: the CI scripts _service.yml and the
    build logic call, the library chart's local values, the agent test's collector)
  - contracts/openapi or contracts/graphql when it has specs (the @ApiTest coverage reads them, test-coverage.py)
  - any library's migrations: the migration upgrade test copies every libs/*/src/main/resources/db
services/_template is the starting point of new services, not a deployed one: it runs only for its own folder and BUILD.
Anything else (a CI script no service pipeline runs, deploy/platform, deploy/terraform, docs) starts no service; nor
does a Markdown file (.md) anywhere, a README in a service's folder or a library included: no build, test or check
reads one.
"""
import argparse
import glob
import json
import os
import re
import subprocess
import sys

ROOT = os.path.normpath(os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", ".."))
TEMPLATE = "_template"

# The build of every service, the template's included. A path ending in / is a folder.
BUILD = [
    "gradle/", "build.gradle.kts", "settings.gradle.kts", "gradle.properties", "settings-gradle.lockfile", "gradlew",
    "deploy/helm/sparta-service/", "deploy/docker/", ".github/workflows/_service.yml",
]
# What a real service's pipeline runs besides its build (test_affected_services checks this list is complete).
PIPELINE = [
    "deploy/ci/affected-services.py",   # its --verify step
    "deploy/ci/chart-check.sh", "deploy/ci/security-scan.sh", "deploy/ci/trivy-report.py", "deploy/ci/sonar-gate.sh",
    "deploy/ci/sonar-report.py", "deploy/ci/test-coverage.py", "deploy/ci/test-summary.py",
    "deploy/ci/log-inspection.txt", ".trivyignore",
    "deploy/ci/service-smoke.sh", "deploy/local/scripts/deploy.sh",   # the smoke stage on main (PLT-09 step 7)
    "deploy/helm/values/",              # chart-check renders each chart with the local values
    "deploy/helm/otel-collector/",      # the agent test's collector configuration (PLT-08)
]
COVERAGE_CONTRACTS = ["contracts/openapi/", "contracts/graphql/"]
LIB_MIGRATIONS = re.compile(r"^libs/[^/]+/src/main/resources/db/")
PROJECT_LIB = re.compile(r"""project\(\s*":libs:([\w-]+)"\s*\)""")
CONTRACT_PATH = re.compile(r'"(contracts/[^"$]+)"')
CONTRACT_IN_DIR = re.compile(r'contractsDir\.(?:file|dir)\("([^"]+)"\)')
SPEC_ID = re.compile(r"^id:\s*([\w-]+)", re.M)
GRADLE_LIB = re.compile(r"project '?:libs:([\w-]+)'?")


def under(path, prefix):
    return path.startswith(prefix) if prefix.endswith("/") else path == prefix


def read(path):
    with open(path, encoding="utf-8") as f:
        return f.read()


class Repo:
    def __init__(self, root=ROOT):
        self.root = root
        # As settings.gradle.kts: a folder with a settings file of its own is a standalone build from before PLT-01,
        # outside the root build and without a pipeline until its spec moves it onto sparta.java-service.
        self.services = sorted(os.path.basename(os.path.dirname(p))
                               for p in glob.glob(os.path.join(root, "services", "*", "build.gradle.kts"))
                               if not os.path.exists(os.path.join(os.path.dirname(p), "settings.gradle.kts")))
        self.libs = {}       # lib -> the libs its build names
        self.reads = {}      # lib -> the contract paths its build reads
        for p in glob.glob(os.path.join(root, "libs", "*", "build.gradle.kts")):
            lib, text = os.path.basename(os.path.dirname(p)), read(p)
            # A library's own tests (testImplementation, ...) are not part of what a service gets from it; its test
            # fixtures (testFixturesApi, ...) are: a service's tests use them.
            shipped = "\n".join(line for line in text.splitlines()
                                if not re.match(r"\s*test(?!Fixtures)\w*\(", line))
            self.libs[lib] = set(PROJECT_LIB.findall(shipped)) - {lib}
            self.reads[lib] = ({c for c in CONTRACT_PATH.findall(text)}
                               | {"contracts/" + c for c in CONTRACT_IN_DIR.findall(text)})
        self.spec_dirs = {}  # service -> sparta-spec/backend/NN-<service>/
        for d in glob.glob(os.path.join(root, "sparta-spec", "backend", "*-*", "")):
            name = os.path.basename(os.path.dirname(d)).split("-", 1)[1]
            if name in self.services:
                self.spec_dirs[name] = os.path.relpath(d, root).replace(os.sep, "/") + "/"

    def uses(self, service):
        """Every library the service uses, directly or through another library."""
        todo = set(PROJECT_LIB.findall(read(os.path.join(self.root, "services", service, "build.gradle.kts"))))
        seen = set()
        while todo:
            lib = todo.pop()
            if lib not in seen:
                seen.add(lib)
                todo |= self.libs.get(lib, set())
        return seen

    def spec_ids(self, service):
        d = self.spec_dirs.get(service)
        if not d:
            return set()
        return {m.group(1) for p in glob.glob(os.path.join(self.root, d, "*.yml"))
                if (m := SPEC_ID.search(read(p)))}

    def why(self, service, path, done_ids):
        """Why the change of path needs the service's pipeline, or None."""
        if path.endswith(".md"):   # documentation: nothing in a pipeline reads it
            return None
        own = f"services/{service}/"
        if path.startswith(own):
            return "its folder"
        if any(under(path, b) for b in BUILD):
            return "the shared build"
        if service == TEMPLATE:
            return None
        if any(under(path, p) for p in PIPELINE):
            return "its pipeline's scripts"
        if LIB_MIGRATIONS.match(path):
            return "the migration upgrade test (every library's migrations)"
        d = self.spec_dirs.get(service)
        if d and path.startswith(d):
            return "its specs"
        if d and any(under(path, c) for c in COVERAGE_CONTRACTS):
            return "the contracts its @ApiTest coverage reads"
        if path == "status/specs-done.txt":
            ids = self.spec_ids(service)
            if done_ids is None and ids:
                return "status/specs-done.txt (its change unknown)"
            if done_ids and ids & done_ids:
                return "status/specs-done.txt: " + ", ".join(sorted(ids & done_ids))
            return None
        for lib in sorted(self.uses(service)):
            if path.startswith(f"libs/{lib}/"):
                return f"libs/{lib}"
            if any(path == c or path.startswith(c.rstrip("/") + "/") for c in self.reads.get(lib, ())):
                return f"libs/{lib} reads {path}"
        return None

    def affected(self, files, done_ids):
        """{service: [reasons]} for the services the changed files need."""
        out = {}
        for s in self.services:
            reasons = sorted({r for f in files if (r := self.why(s, f, done_ids))})
            if reasons:
                out[s] = reasons
        return out


def done_ids_changed(root, base):
    """The IDs added to or removed from status/specs-done.txt since base; None when base can't be read."""
    def ids(text):
        return {line.split("#")[0].strip() for line in text.splitlines()} - {""}
    try:
        old = subprocess.run(["git", "show", f"{base}:status/specs-done.txt"], cwd=root, capture_output=True,
                             text=True, check=True).stdout
        new = read(os.path.join(root, "status", "specs-done.txt"))
    except (subprocess.CalledProcessError, OSError):
        return None
    return ids(old) ^ ids(new)


def verify(repo, services):
    """Gradle's project dependencies of each service must be in the graph above (one Gradle run)."""
    services = services or repo.services
    args = []
    for s in services:
        args += [f":services:{s}:dependencies", "--configuration", "testRuntimeClasspath"]
    gradlew = os.path.join(repo.root, "gradlew.bat" if os.name == "nt" else "gradlew")
    out = subprocess.run([gradlew, "-q", "--no-daemon", "--no-parallel", *args], cwd=repo.root, capture_output=True, text=True)
    if out.returncode != 0:
        print(out.stdout[-2000:] + out.stderr[-2000:], file=sys.stderr)
        return 1
    sections = re.split(r"^Project '?:services:([\w-]+)'?.*$", out.stdout, flags=re.M)
    real = {sections[i]: set(GRADLE_LIB.findall(sections[i + 1])) for i in range(1, len(sections) - 1, 2)}
    bad = 0
    for s in services:
        if s not in real:
            print(f"{s}: no dependencies report from Gradle", file=sys.stderr)
            bad = 1
            continue
        missing = real[s] - repo.uses(s)
        if missing:
            print(f"{s}: Gradle uses {sorted(missing)}, which affected-services.py doesn't see: its project(...) "
                  "lines are in a form the script doesn't read", file=sys.stderr)
            bad = 1
        else:
            print(f"{s}: {len(real[s])} libraries, as the script sees them")
    return bad


def main(argv=None):
    p = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    p.add_argument("--files", help="JSON list of the changed paths")
    p.add_argument("--base", help="the commit the change is compared with (for status/specs-done.txt)")
    p.add_argument("--summary", help="append the reasons as Markdown")
    p.add_argument("--verify", nargs="*", metavar="SERVICE")
    p.add_argument("--root", default=ROOT)
    a = p.parse_args(argv)
    repo = Repo(a.root)
    if a.verify is not None:
        return verify(repo, a.verify)
    files = json.loads(a.files or "[]")
    done_ids = set()
    if "status/specs-done.txt" in files:   # without a base to compare with, which IDs changed is unknown
        done_ids = done_ids_changed(a.root, a.base) if a.base else None
    found = repo.affected(files, done_ids)
    print(json.dumps(sorted(found)))
    if a.summary:
        with open(a.summary, "a", encoding="utf-8") as out:
            out.write("### Service pipelines\n\n")
            if not found:
                out.write("No service uses what changed.\n\n")
            for s, reasons in found.items():
                out.write(f"- **{s}**: {'; '.join(reasons)}\n")
            out.write("\n")
    return 0


if __name__ == "__main__":
    sys.exit(main())
