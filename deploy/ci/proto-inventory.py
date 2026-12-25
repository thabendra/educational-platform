#!/usr/bin/env python3
"""Lists the gRPC services and methods of contracts/proto (CON-02 AC-1), from buf's JSON image.

    buf build --exclude-source-info -o image.json && python3 deploy/ci/proto-inventory.py image.json

Prints one line per service (file, service, number of methods) and the totals, for the job summary. It checks
nothing itself: a removed service or method is a breaking change, which buf breaking's FILE rules refuse, and new
ones are allowed (add-only). Files buf pulls in as imports (google/protobuf/...) are left out.
"""
import argparse
import json
import sys


def inventory(image):
    """[(file, package, service, [method names])] of the image's own files, in file and service order."""
    found = []
    for f in image.get("file", []):
        if (f.get("bufExtension") or {}).get("isImport") or not f.get("name", "").startswith("sparta/"):
            continue
        for service in f.get("service", []):
            found.append((f["name"], f.get("package", ""), service["name"],
                          [m["name"] for m in service.get("method", [])]))
    return found


def report(services):
    lines = ["| File | Service | Methods |", "|---|---|---|"]
    lines += [f"| {path} | {package}.{name} | {len(methods)} |" for path, package, name, methods in services]
    total = sum(len(methods) for *_, methods in services)
    lines += ["", f"{len(services)} services, {total} methods."]
    return "\n".join(lines)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("image", help="buf build -o <file>.json")
    args = parser.parse_args(argv)
    with open(args.image, encoding="utf-8") as text:
        services = inventory(json.load(text))
    if not services:
        print("No gRPC service in the image.", file=sys.stderr)
        return 1
    print(report(services))
    return 0


if __name__ == "__main__":
    sys.exit(main())
