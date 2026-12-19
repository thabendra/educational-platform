#!/usr/bin/env python3
"""Markdown summary of JUnit results for the GitHub job summary (PLT-09).

    python3 deploy/ci/test-summary.py <folder>...    e.g. services/hello, or libs deploy/local

Reads <folder>/**/build/test-results/**/*.xml and prints one row per test task, then the failed tests.
"""
import glob
import os
import sys
import xml.etree.ElementTree as ET


def main(folders):
    rows, failures = {}, []
    for folder in folders:
        for path in glob.glob(os.path.join(folder, "**", "build", "test-results", "*", "*.xml"), recursive=True):
            task = os.path.relpath(path).replace(os.sep, "/").split("/build/test-results/")
            key = f"{task[0]} {task[1].split('/')[0]}"
            suite = ET.parse(path).getroot()
            counts = rows.setdefault(key, [0, 0, 0, 0.0])
            counts[0] += int(suite.get("tests", 0))
            counts[1] += int(suite.get("failures", 0)) + int(suite.get("errors", 0))
            counts[2] += int(suite.get("skipped", 0))
            counts[3] += float(suite.get("time", 0))
            for case in suite.iter("testcase"):
                problem = case.find("failure")
                if problem is None:
                    problem = case.find("error")
                if problem is not None:
                    message = (problem.get("message") or "").strip().splitlines()
                    failures.append(f"{case.get('classname')}.{case.get('name')}: {message[0][:200] if message else ''}")

    print("### Tests\n")
    if not rows:
        print("No test results found.\n")
        return
    print("| Module and task | Tests | Failed | Skipped | Time |")
    print("|---|---:|---:|---:|---:|")
    for key in sorted(rows):
        tests, failed, skipped, seconds = rows[key]
        mark = " ❌" if failed else ""
        print(f"| {key}{mark} | {tests} | {failed} | {skipped} | {seconds:.0f} s |")
    if failures:
        print("\n**Failed tests**\n")
        for line in failures[:50]:
            print(f"- `{line}`")
    print()


if __name__ == "__main__":
    main(sys.argv[1:] or ["."])
