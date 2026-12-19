#!/usr/bin/env python3
"""Every third-party action is pinned to a commit (PLT-09 AC-13; threat: a tampered third-party action).

    python3 deploy/ci/actions-pinned.py [--summary FILE] [files...]      default: .github/workflows/*.yml|yaml
                                                                           and .github/actions/**/action.yml|yaml

A tag or branch (@v4, @main) can be moved to other code by whoever controls the repository; a full commit id can't.
Every `uses:` must be one of:
  ./path                                    a workflow or action of this repository
  owner/repo[/path]@<40 hex>  # v1.2.3      a commit, with the version it is as a comment (Dependabot keeps both)
  docker://image@sha256:<64 hex>            an image by digest
Anything else is listed and makes the exit code 1.
"""
import argparse
import glob
import os
import re
import sys

USES = re.compile(r"""^\s*(?:-\s*)?uses:\s*['"]?([^\s'"#]+)['"]?\s*(#.*)?$""")
COMMIT = re.compile(r"^[\w.-]+/[\w.-]+(/[\w./-]+)?@[0-9a-f]{40}$")
DIGEST = re.compile(r"^docker://[^@\s]+@sha256:[0-9a-f]{64}$")
VERSION_COMMENT = re.compile(r"#\s*v?\d")


def problem(target, comment):
    """None when the reference is fine, else why not."""
    if target.startswith("./"):
        return None
    if target.startswith("docker://"):
        return None if DIGEST.match(target) else "image without a sha256 digest"
    if not COMMIT.match(target):
        return "not pinned to a full commit id (40 hex characters)"
    if not comment or not VERSION_COMMENT.search(comment):
        return "pinned, but without the version as a comment (# v1.2.3)"
    return None


def check(paths):
    """[(file, line number, reference, problem)] and the number of references seen."""
    found, seen = [], 0
    for path in paths:
        with open(path, encoding="utf-8") as text:
            for number, line in enumerate(text, 1):
                match = USES.match(line)
                if not match:
                    continue
                seen += 1
                why = problem(match.group(1), match.group(2))
                if why:
                    found.append((path, number, match.group(1), why))
    return found, seen


def default_files(root):
    patterns = [".github/workflows/*.yml", ".github/workflows/*.yaml",
                ".github/actions/**/action.yml", ".github/actions/**/action.yaml"]
    return sorted({p for pattern in patterns for p in glob.glob(os.path.join(root, pattern), recursive=True)})


def main(argv):
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    parser.add_argument("--summary", help="append the Markdown report here (default: stdout)")
    parser.add_argument("files", nargs="*")
    args = parser.parse_args(argv)
    root = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "..")
    files = args.files or default_files(root)
    found, seen = check(files)
    lines = [f"### Actions pinned {'❌' if found else '✅'}", ""]
    if found:
        lines += ["| File | Line | uses | Problem |", "|---|---|---|---|"]
        lines += [f"| {os.path.relpath(f, root)} | {n} | `{t}` | {w} |" for f, n, t, w in found]
    else:
        lines.append(f"{seen} `uses:` in {len(files)} file(s), every one pinned.")
    text = "\n".join(lines + [""])
    if args.summary:
        with open(args.summary, "a", encoding="utf-8") as out:
            out.write(text + "\n")
    else:
        sys.stdout.reconfigure(encoding="utf-8")
        print(text)
    return 1 if found else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
