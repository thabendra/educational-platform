#!/usr/bin/env python3
"""Breaking changes of the AsyncAPI contracts (PLT-09, NFR-CO-08, §7.1).

    python3 deploy/ci/asyncapi-breaking.py --base <main's contracts/asyncapi> --head <this one> [--summary FILE]

Events and real-time messages evolve by adding: a new message, or a new optional field. Anything else breaks a
producer or consumer that is still on the other version, and must be a new message (.v2 type) instead. Breaking,
exit code 1:
  - a file or a message (by its name, e.g. account.created) that the base has and this change doesn't, unless the
    message is listed in the file's x-retired with a retiredOn date (CON-01: a type replaced by its .v2);
  - a payload field removed, or its type, format or const changed (a const is e.g. the type);
  - for a message with a schemaVersion const (events, CON-01): new fields without schemaVersion + 1, or a
    schemaVersion that changes by anything but + 1 (it goes up by one with each merged change that adds fields);
  - a field that became required, or a new required field (old producers don't send it);
  - a field that was required and no longer is (consumers rely on it being there);
  - an enum value removed.
Listed, not failing: new messages, new optional fields, new enum values, schemaVersion + 1, retired messages. Channels, operations and queue settings are
not compared here. Payload schemas are read with local $refs, allOf (merged) and oneOf (fields of every branch,
none required) resolved.
"""
import argparse
import copy
import datetime
import glob
import os
import sys

try:
    import yaml
except ImportError:
    sys.exit("asyncapi-breaking.py needs PyYAML: python3 -m pip install pyyaml")


# ── Reading ──────────────────────────────────────────────────────────────────────────────────────────────────────

def _resolve(doc, node, seen=()):
    """The schema with local $refs (#/...) replaced; a $ref loop stops at the second visit."""
    if isinstance(node, list):
        return [_resolve(doc, item, seen) for item in node]
    if not isinstance(node, dict):
        return node
    if isinstance(node.get("$ref"), str) and node["$ref"].startswith("#/"):
        ref = node["$ref"]
        if ref in seen:
            return {}
        target = doc
        for part in ref[2:].split("/"):
            target = (target or {}).get(part.replace("~1", "/").replace("~0", "~"))
        merged = dict(_resolve(doc, copy.deepcopy(target or {}), seen + (ref,)))
        merged.update({k: _resolve(doc, v, seen) for k, v in node.items() if k != "$ref"})
        return merged
    return {k: _resolve(doc, v, seen) for k, v in node.items()}


def fields(schema, prefix="", out=None):
    """{path: {"type", "format", "const", "enum", "required"}} of a resolved schema; the root itself is not a field.
    required is the field's own: listed in its parent's required (a parent that is optional itself still promises
    the field whenever it is there)."""
    out = {} if out is None else out
    if not isinstance(schema, dict):
        return out
    for part in schema.get("allOf") or []:
        fields(part, prefix, out)
    for part in (schema.get("oneOf") or []) + (schema.get("anyOf") or []):
        branch = fields(part, prefix, {})
        for path, info in branch.items():       # a field of one branch only is never promised
            merged = out.setdefault(path, {})
            merged.update({k: v for k, v in info.items() if k != "required"})
            merged.setdefault("required", False)
    needed = set(schema.get("required") or [])
    for name, sub in (schema.get("properties") or {}).items():
        path = f"{prefix}{name}"
        sub = sub if isinstance(sub, dict) else {}
        info = out.setdefault(path, {})
        for key in ("type", "format", "const"):
            if key in sub:
                info[key] = sub[key]
        if "enum" in sub:
            info["enum"] = list(sub["enum"])
        info["required"] = info.get("required", False) or name in needed
        fields(sub, path + ".", out)
        if isinstance(sub.get("items"), dict):
            fields(sub["items"], path + "[].", out)
    return out


def messages(path):
    """{message name: {field path: info}} of one AsyncAPI file."""
    with open(path, encoding="utf-8") as file:
        doc = yaml.safe_load(file) or {}
    result = {}
    for key, message in ((doc.get("components") or {}).get("messages") or {}).items():
        message = _resolve(doc, message or {})
        result[message.get("name") or key] = fields(message.get("payload") or {})
    return result


def retired(path):
    """{message name: x-retired entry} of one AsyncAPI file (CON-01); [] or no list: none."""
    with open(path, encoding="utf-8") as file:
        doc = yaml.safe_load(file) or {}
    entries = doc.get("x-retired") or []
    return {e["type"]: e for e in entries if isinstance(e, dict) and isinstance(e.get("type"), str)}


def _version(found):
    """The schemaVersion const of a message's fields, or None (real-time messages have none)."""
    const = (found.get("schemaVersion") or {}).get("const")
    return const if isinstance(const, int) and not isinstance(const, bool) else None


def _date(value):
    """True for an ISO date such as 2027-03-01 (YAML may already have read it as a date)."""
    if isinstance(value, datetime.date):
        return True
    try:
        datetime.date.fromisoformat(str(value))
        return True
    except ValueError:
        return False


# ── Comparing ────────────────────────────────────────────────────────────────────────────────────────────────────

def compare_message(base, head):
    """(breaking, notes) for one message: lists of text."""
    breaking, notes = [], []
    old_version, new_version = _version(base), _version(head)
    versioned = old_version is not None and new_version is not None
    for path, before in sorted(base.items()):
        after = head.get(path)
        if after is None:
            breaking.append(f"field `{path}` removed")
            continue
        for key in ("type", "format", "const"):
            if versioned and path == "schemaVersion" and key == "const":
                continue                                    # the version rule below
            if before.get(key) != after.get(key):
                breaking.append(f"field `{path}`: {key} {before.get(key)!r} → {after.get(key)!r}")
        if not before.get("required") and after.get("required"):
            breaking.append(f"field `{path}` became required")
        if before.get("required") and not after.get("required"):
            breaking.append(f"field `{path}` is no longer required")
        if "enum" in before:
            gone = [v for v in before["enum"] if v not in (after.get("enum") or [])]
            if gone:
                breaking.append(f"field `{path}`: enum value(s) removed: {', '.join(map(str, gone))}")
            new = [v for v in (after.get("enum") or []) if v not in before["enum"]]
            if new:
                notes.append(f"field `{path}`: new enum value(s): {', '.join(map(str, new))}")
    for path, after in sorted(head.items()):
        if path not in base:
            if after.get("required"):
                breaking.append(f"new field `{path}` is required")
            else:
                notes.append(f"new optional field `{path}`")
    if versioned:
        added = sorted(set(head) - set(base))
        if new_version == old_version + 1:
            notes.append(f"schemaVersion {old_version} → {new_version}")
        elif new_version != old_version:
            breaking.append(f"schemaVersion {old_version} → {new_version}: it goes up by exactly 1")
        elif added:
            breaking.append(f"new field(s) without schemaVersion + 1 (still {old_version}): "
                            + ", ".join(f"`{p}`" for p in added))
    return breaking, notes


def compare(base_dir, head_dir):
    """[(file, message, breaking, notes)] for every file of the base and every new file of the head."""
    rows = []
    base_files = {os.path.basename(p): p for p in glob.glob(os.path.join(base_dir, "*.yaml"))}
    head_files = {os.path.basename(p): p for p in glob.glob(os.path.join(head_dir, "*.yaml"))}
    for name in sorted(base_files):
        if name not in head_files:
            rows.append((name, "(whole file)", ["file removed"], []))
            continue
        base, head = messages(base_files[name]), messages(head_files[name])
        gone = retired(head_files[name])
        for message in sorted(base):
            if message not in head:
                entry = gone.get(message)
                if entry is None:
                    rows.append((name, message, ["message removed"], []))
                elif not _date(entry.get("retiredOn")):
                    rows.append((name, message, ["message removed: its x-retired entry needs a retiredOn date"], []))
                else:
                    rows.append((name, message, [], [f"retired on {entry['retiredOn']} (x-retired)"]))
                continue
            breaking, notes = compare_message(base[message], head[message])
            if breaking or notes:
                rows.append((name, message, breaking, notes))
        for message in sorted(set(head) - set(base)):
            rows.append((name, message, [], ["new message"]))
    for name in sorted(set(head_files) - set(base_files)):
        rows.append((name, "(whole file)", [], ["new file"]))
    return rows


def report(rows):
    lines = ["### AsyncAPI", ""]
    broken = [r for r in rows if r[2]]
    if not rows:
        return "\n".join(lines + ["No change of messages or payloads.", ""])
    if broken:
        lines += [f"**{sum(len(r[2]) for r in broken)} breaking change(s)**: make a new message (.v2) instead.", ""]
    lines += ["| File | Message | Breaking | Other changes |", "|---|---|---|---|"]
    for file, message, breaking, notes in rows:
        lines.append(f"| {file} | `{message}` | {'<br>'.join(breaking) or '–'} | {'<br>'.join(notes) or '–'} |")
    return "\n".join(lines + [""])


def main(argv):
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    parser.add_argument("--base", required=True, help="main's contracts/asyncapi folder")
    parser.add_argument("--head", required=True, help="this change's contracts/asyncapi folder")
    parser.add_argument("--summary", help="append the Markdown report here (default: stdout)")
    args = parser.parse_args(argv)
    rows = compare(args.base, args.head)
    text = report(rows)
    if args.summary:
        with open(args.summary, "a", encoding="utf-8") as out:
            out.write(text + "\n")
    else:
        sys.stdout.reconfigure(encoding="utf-8")
        print(text)
    count = sum(len(r[2]) for r in rows)
    sys.stderr.write(f"AsyncAPI: {count} breaking change(s) in {len(rows)} changed message(s)\n")
    return 1 if count else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
