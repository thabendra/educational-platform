#!/usr/bin/env python3
"""Breaking changes of the error catalogue (PLT-09, NFR-CO-08, CON-03 AC-2).

    python3 deploy/ci/error-catalogue-breaking.py --base <main's error-catalogue.yaml> --head <this one> [--summary F]

Clients act on the code, never on the message, so a code that main has and this change doesn't (removed, or renamed:
a rename is a removal plus a new code) is breaking: exit code 1. A code whose http status, gRPC status or retry advice
changed still exists, but clients may act on those too: listed as a warning, not failing. New codes and changed
messages are fine.
"""
import argparse
import os
import sys

try:
    import yaml
except ImportError:
    sys.exit("error-catalogue-breaking.py needs PyYAML: python3 -m pip install pyyaml")

WATCHED = ("http", "grpc", "retry")


def load(path):
    if not path or not os.path.isfile(path):
        return {}
    with open(path, encoding="utf-8") as file:
        return (yaml.safe_load(file) or {}).get("codes") or {}


def compare(base, head):
    """(removed, added, changed): changed is [(code, field, before, after)]."""
    removed = sorted(set(base) - set(head))
    added = sorted(set(head) - set(base))
    changed = []
    for code in sorted(set(base) & set(head)):
        for field in WATCHED:
            before, after = (base[code] or {}).get(field), (head[code] or {}).get(field)
            if before != after:
                changed.append((code, field, before, after))
    return removed, added, changed


def report(removed, added, changed, base_count):
    lines = ["### Error catalogue", ""]
    if not base_count:
        lines += ["No catalogue on the base: nothing to compare.", ""]
        return "\n".join(lines)
    if removed:
        lines += [f"**{len(removed)} code(s) removed or renamed (breaking: clients act on the code):** "
                  + ", ".join(f"`{c}`" for c in removed), "",
                  "Keep the code; add a new one next to it instead, and stop using the old one.", ""]
    if changed:
        lines += ["Changed for an existing code (not failing; check the clients that act on it):", "",
                  "| Code | Field | Before | After |", "|---|---|---|---|"]
        lines += [f"| `{c}` | {f} | {b} | {a} |" for c, f, b, a in changed] + [""]
    if added:
        lines += ["New: " + ", ".join(f"`{c}`" for c in added), ""]
    if not removed and not changed and not added:
        lines += ["No change of codes.", ""]
    return "\n".join(lines)


def main(argv):
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    parser.add_argument("--base", required=True)
    parser.add_argument("--head", required=True)
    parser.add_argument("--summary", help="append the Markdown report here (default: stdout)")
    args = parser.parse_args(argv)
    base = load(args.base)
    if not os.path.isfile(args.head):
        sys.stderr.write(f"no catalogue at {args.head}\n")
        return 1
    removed, added, changed = compare(base, load(args.head))
    text = report(removed, added, changed, len(base))
    if args.summary:
        with open(args.summary, "a", encoding="utf-8") as out:
            out.write(text + "\n")
    else:
        sys.stdout.reconfigure(encoding="utf-8")
        print(text)
    sys.stderr.write(f"Error catalogue: {len(removed)} removed, {len(changed)} changed, {len(added)} new\n")
    return 1 if removed else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
