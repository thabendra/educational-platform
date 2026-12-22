#!/usr/bin/env python3
"""Rules for deploy/terraform that terraform validate can't see (PLT-10 AC-4, AC-10).

    python3 deploy/ci/terraform-rules.py [--summary FILE] [root]       default root: deploy/terraform

1. Offline plan rule: envs/aws, envs/bootstrap and every module run their plan with fake credentials, so no data
   source may call AWS. Allowed: data "aws_iam_policy_document" (built locally) and anything not from the AWS provider.
   envs/local is exempt: it talks to LocalStack.
2. No tfvars with real values: the only .tfvars files are envs/<env>/ci.tfvars (fake values for CI).
Each finding names the file and line; exit code 1 when there is one.
"""
import argparse
import os
import re
import sys

DATA = re.compile(r'^\s*data\s+"(aws_[a-z0-9_]+)"\s+"([^"]+)"')
ALLOWED_DATA = {"aws_iam_policy_document"}
EXEMPT_DIRS = {os.path.join("envs", "local")}
SKIP_DIRS = {".terraform"}


def walk(root):
    for folder, dirs, files in os.walk(root):
        dirs[:] = sorted(d for d in dirs if d not in SKIP_DIRS)
        for name in sorted(files):
            yield os.path.join(folder, name)


def check(root):
    """[(path relative to root, line, problem)]."""
    found = []
    for path in walk(root):
        rel = os.path.relpath(path, root)
        if path.endswith(".tfvars") and not re.fullmatch(r"envs[\\/][^\\/]+[\\/]ci\.tfvars", rel):
            found.append((rel, 0, "a tfvars file other than envs/<env>/ci.tfvars: real values never go into the "
                                  "repository (pass them at plan time)"))
        if not path.endswith(".tf") or any(rel.startswith(e + os.sep) for e in EXEMPT_DIRS):
            continue
        with open(path, encoding="utf-8") as text:
            for number, line in enumerate(text, 1):
                match = DATA.match(line)
                if match and match.group(1) not in ALLOWED_DATA:
                    found.append((rel, number, f'data "{match.group(1)}" "{match.group(2)}" calls AWS: the offline '
                                               "plan can't run it; make the value a variable or another module's "
                                               "output"))
    return found


def main(argv):
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    parser.add_argument("--summary", help="append the Markdown report here (default: stdout)")
    parser.add_argument("root", nargs="?",
                        default=os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "terraform"))
    args = parser.parse_args(argv)
    found = check(args.root)
    lines = [f"### Terraform rules {'❌' if found else '✅'}", ""]
    if found:
        lines += ["| File | Line | Problem |", "|---|---|---|"]
        lines += [f"| `{f}` | {n or '–'} | {p} |" for f, n, p in found]
    else:
        lines.append("No AWS data source outside envs/local; no tfvars besides ci.tfvars.")
    text = "\n".join(lines + [""])
    if args.summary:
        with open(args.summary, "a", encoding="utf-8") as out:
            out.write(text + "\n")
    # Always in the log as well, so a failure can be read without the summary page.
    sys.stdout.reconfigure(encoding="utf-8")
    print(text)
    return 1 if found else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
