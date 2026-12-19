#!/usr/bin/env python3
"""Which SonarQube findings fail the build, and the job-summary report (PLT-09, NFR-MA-11). Called by sonar-gate.sh.

    python3 deploy/ci/sonar-report.py --key sparta-hello --gate 0 --measures m.json --hotspots h.json \
        --summary $GITHUB_STEP_SUMMARY issues1.json [issues2.json ...]

Exit code 1 (and the count on stderr) on:
  - an open issue with impact severity BLOCKER or HIGH in any quality (security, reliability, maintainability);
  - an open issue with a SECURITY impact of MEDIUM: SonarQube Community rates string-built SQL (java:S2077) MEDIUM,
    and the analysis that would rate it HIGH (taint analysis) is not in Community (decided 2026-12-19, M1);
  - a security hotspot to review with HIGH probability;
  - an analysis of 0 files (a scan that saw nothing must not look green).
"""
import argparse
import json
import sys

FAILING = {"BLOCKER", "HIGH"}
SECURITY_FAILING = {"BLOCKER", "HIGH", "MEDIUM"}


def failing_issue(issue):
    for impact in issue.get("impacts", []):
        if impact.get("severity") in FAILING:
            return True
        if impact.get("softwareQuality") == "SECURITY" and impact.get("severity") in SECURITY_FAILING:
            return True
    return False


def evaluate(issue_pages, hotspots, measures):
    """(failing issues, failing hotspots, hotspots to review in all, measures dict, nothing analysed)"""
    issues, seen = [], set()
    for page in issue_pages:
        for issue in page.get("issues", []):
            if issue.get("key") not in seen and failing_issue(issue):
                seen.add(issue.get("key"))
                issues.append(issue)
    to_review = hotspots.get("hotspots", [])
    high = [h for h in to_review if h.get("vulnerabilityProbability") == "HIGH"]
    values = {m["metric"]: m.get("value") for m in measures.get("component", {}).get("measures", [])}
    nothing = int(values.get("files") or 0) == 0
    return issues, high, len(to_review), values, nothing


def _where(item):
    return item.get("component", "").split(":", 1)[-1] + (f":{item['line']}" if item.get("line") else "")


def _text(value):
    return str(value or "").replace("|", "/").replace("\n", " ")


def report(key, gate_failed, issues, high, to_review, values, nothing):
    lines = [f"### SonarQube: {key}", "",
             f"Analysed {values.get('files', 0)} files, {values.get('ncloc', 0)} lines of code, coverage "
             f"{values.get('coverage', '?')} %; {to_review} security hotspot(s) to review in all.", ""]
    if nothing:
        lines += ["**Nothing was analysed**: check the scan's sources and classes.", ""]
    if gate_failed:
        lines += ["The scan or the quality gate failed: see the job log.", ""]
    if not issues and not high:
        lines += ["No open BLOCKER or HIGH issue, no security issue of MEDIUM or higher and no HIGH-probability "
                  "security hotspot.", ""]
    else:
        lines += ["| Quality | Severity | Rule | Where | Message |", "|---|---|---|---|---|"]
        for issue in issues:
            impacts = ", ".join(f"{x['softwareQuality'].lower()} {x['severity']}" for x in issue.get("impacts", []))
            lines.append(f"| {impacts} | {_text(issue.get('severity'))} | {issue.get('rule')} | `{_where(issue)}` | "
                         f"{_text(issue.get('message'))} |")
        for hotspot in high:
            lines.append(f"| security hotspot | HIGH probability | {hotspot.get('ruleKey')} | `{_where(hotspot)}` | "
                         f"{_text(hotspot.get('message'))} |")
        lines.append("")
    return "\n".join(lines)


def main(argv):
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    parser.add_argument("--key", required=True)
    parser.add_argument("--gate", default="0", help="exit code of the scan step (0 = it passed)")
    parser.add_argument("--hotspots", required=True)
    parser.add_argument("--measures", required=True)
    parser.add_argument("--summary", help="append the Markdown report here (default: stdout)")
    parser.add_argument("issues", nargs="+", help="answers of api/issues/search")
    args = parser.parse_args(argv)

    def load(path):
        with open(path, encoding="utf-8") as file:
            return json.load(file)

    issues, high, to_review, values, nothing = evaluate(
        [load(p) for p in args.issues], load(args.hotspots), load(args.measures))
    text = report(args.key, args.gate != "0", issues, high, to_review, values, nothing)
    if args.summary:
        with open(args.summary, "a", encoding="utf-8") as out:
            out.write(text + "\n")
    else:
        sys.stdout.reconfigure(encoding="utf-8")
        print(text)
    count = len(issues) + len(high)
    sys.stderr.write(f"SonarQube {args.key}: {count} failing finding(s){', nothing analysed' if nothing else ''}\n")
    return 1 if count or nothing else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
