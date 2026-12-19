#!/usr/bin/env python3
"""Which Trivy findings fail the build, and the job-summary report (PLT-09, NFR-SE-11). Called by security-scan.sh.

    python3 deploy/ci/trivy-report.py --name hello [--image] [--summary FILE] trivy.json

--image: the report of an image scan (operating-system packages and the jars inside), not of lockfiles.

Exit code 1 when a HIGH or CRITICAL vulnerability has a fixed version: upgrade it (a version floor in
gradle/libs.versions.toml, then ./gradlew resolveAndLockAll --write-locks), or accept it in .trivyignore with a reason
and an expiry date. A vulnerability without a fixed version doesn't fail; it is listed so it is seen, and the weekly
rescan finds it again once a fix exists.
"""
import argparse
import json
import sys

FAILING = {"HIGH", "CRITICAL"}


def evaluate(report):
    """(fixable, unfixed, lockfiles scanned): lists of (target, vulnerability) for HIGH and CRITICAL only."""
    fixable, unfixed, seen = [], [], set()
    results = report.get("Results") or []
    for result in results:
        for vuln in result.get("Vulnerabilities") or []:
            if vuln.get("Severity") not in FAILING:
                continue
            key = (result.get("Target"), vuln.get("VulnerabilityID"), vuln.get("PkgName"), vuln.get("InstalledVersion"))
            if key in seen:
                continue
            seen.add(key)
            (fixable if (vuln.get("FixedVersion") or "").strip() else unfixed).append((result.get("Target"), vuln))
    return fixable, unfixed, len(results)


def _row(target, vuln):
    return (f"| {vuln.get('Severity')} | {vuln.get('VulnerabilityID')} | `{vuln.get('PkgName')}` | "
            f"{vuln.get('InstalledVersion')} | {vuln.get('FixedVersion') or 'none yet'} | `{target}` |")


def report(name, fixable, unfixed, scanned, image=False):
    if image:
        lines = [f"### Image (Trivy): {name}", "", f"{scanned} part(s) scanned (operating system, jars).", ""]
        header = ["| Severity | Vulnerability | Package | Installed | Fixed in | Where |", "|---|---|---|---|---|---|"]
    else:
        lines = [f"### Dependencies (Trivy): {name}", "", f"{scanned} lockfile(s) scanned.", ""]
        header = ["| Severity | Vulnerability | Package | Locked | Fixed in | Lockfile |", "|---|---|---|---|---|---|"]
    if fixable:
        lines += [f"**{len(fixable)} HIGH or CRITICAL with a fix: upgrade, or accept in .trivyignore with a reason "
                  "and an expiry date.**", ""] + header + [_row(t, v) for t, v in fixable] + [""]
    if unfixed:
        lines += [f"{len(unfixed)} HIGH or CRITICAL without a fixed version yet (not failing):", ""] \
            + header + [_row(t, v) for t, v in unfixed] + [""]
    if not fixable and not unfixed:
        lines += ["No HIGH or CRITICAL vulnerability.", ""]
    return "\n".join(lines)


def main(argv):
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    parser.add_argument("--name", required=True)
    parser.add_argument("--expected", type=int, default=0, help="lockfiles handed to Trivy; fewer scanned fails")
    parser.add_argument("--image", action="store_true", help="an image scan, not lockfiles")
    parser.add_argument("--summary", help="append the Markdown report here (default: stdout)")
    parser.add_argument("report", help="trivy --format json output")
    args = parser.parse_args(argv)
    with open(args.report, encoding="utf-8") as file:
        fixable, unfixed, scanned = evaluate(json.load(file))
    text = report(args.name, fixable, unfixed, scanned, args.image)
    if scanned < args.expected:
        text += f"\n**Only {scanned} of {args.expected} lockfiles were scanned.**\n"
    if args.summary:
        with open(args.summary, "a", encoding="utf-8") as out:
            out.write(text + "\n")
    else:
        sys.stdout.reconfigure(encoding="utf-8")
        print(text)
    sys.stderr.write(f"Trivy {args.name}: {len(fixable)} fixable, {len(unfixed)} without a fix, "
                     f"{scanned} lockfile(s)\n")
    if scanned == 0 or scanned < args.expected:
        sys.stderr.write(f"Trivy scanned {scanned} of {args.expected or '?'} lockfile(s): some were not checked\n")
        return 1
    return 1 if fixable else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
