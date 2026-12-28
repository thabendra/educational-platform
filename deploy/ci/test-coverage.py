#!/usr/bin/env python3
"""API and access-test coverage against the contracts (PLT-09, NFR-MA-10).

    python3 deploy/ci/test-coverage.py <service> [--all-specs] [--summary FILE] [--root DIR]

Which operations count: those listed by the specs of <service> (folder sparta-spec/backend/NN-<service>/) whose ID is
in status/specs-done.txt (with --all-specs: every spec of the service, to check specs ahead of time). A developer PR
adds its own ID there, so a spec's operations count from its own PR on. Read from each spec:
api.external (operation), api.grpc_serves (method), api.realtime (message), messaging.produces/consumes (event).

What must exist in services/<service>/src/test:
  - @ApiTest("<id>") for every operation;
  - for a GraphQL field with @auth(roles: [...]): @AccessTest(value = "<id>", role = "<ROLE>") for every allowed role,
    one for a role that is not allowed (when there is one), and one with role = "NONE" (no token);
  - for a REST operation with a security requirement: an @AccessTest with a role and one with role = "NONE"
    (the REST contract does not list its roles).
An api.external entry with access_by: <spec> needs only the @ApiTest: that spec owns the access tests (GW-01 routes
every operation; the token checks are GW-02's).
Operation ids are the specs' own strings: startSignup, Mutation.startUpload, VideoService/GetWatchVideo,
account.created. A spec naming an operation that is not in its contract fails too. A spec may also point at a part of
a contract that is no operation: an OpenAPI security scheme (securitySchemes.bearerAuth) or an AsyncAPI channel
(stream). It must exist, and needs no test of its own (the operations that use it have theirs).
Exit code 1 when anything is missing; the report is Markdown (for the GitHub job summary).
"""
import argparse
import glob
import os
import re
import sys

try:
    import yaml
except ImportError:
    sys.exit("test-coverage.py needs PyYAML: python3 -m pip install pyyaml")

NO_TOKEN = "NONE"


# ── Contracts ────────────────────────────────────────────────────────────────────────────────────────────────────

class Contracts:
    """Operation ids per contract file, and what access each one needs."""

    def __init__(self, root):
        self.root = os.path.join(root, "contracts")
        self._cache = {}
        self._parts = {}
        self.graphql_roles = self._graphql_role_enum()

    def operations(self, contract):
        """{id: access} for a contract path relative to contracts/, or None when the file doesn't exist.
        access is None (no access test), ("roles", [allowed roles]) or ("secured",)."""
        if contract not in self._cache:
            path = os.path.join(self.root, contract)
            if not os.path.isfile(path):
                self._cache[contract] = None
            elif contract.endswith(".graphqls"):
                # One schema in several files (extend type Query ...): a field may live in any of them.
                merged = {}
                for each in sorted(glob.glob(os.path.join(self.root, "graphql", "*.graphqls"))):
                    merged.update(self._graphql(each))
                self._cache[contract] = merged
            elif contract.endswith(".proto"):
                self._cache[contract] = self._proto(path)
            elif contract.startswith("asyncapi/"):
                self._cache[contract] = self._asyncapi(path)
            else:
                self._cache[contract] = self._openapi(path)
        return self._cache[contract]

    def parts(self, contract):
        """The names of a contract's parts that are no operation: securitySchemes.<name>, headers.<name> and
        responses.<name> of an OpenAPI file's components, the channels of an AsyncAPI file. Empty for other contracts
        and for a file that doesn't exist."""
        if contract not in self._parts:
            path = os.path.join(self.root, contract)
            found = set()
            if os.path.isfile(path) and contract.startswith(("openapi/", "asyncapi/")):
                doc = yaml.safe_load(_read(path)) or {}
                if contract.startswith("openapi/"):
                    components = doc.get("components") or {}
                    found = {kind + "." + name for kind in ("securitySchemes", "headers", "responses")
                             for name in (components.get(kind) or {})}
                else:
                    found = set(doc.get("channels") or {})
            self._parts[contract] = found
        return self._parts[contract]

    @staticmethod
    def _openapi(path):
        doc = yaml.safe_load(_read(path)) or {}
        default = doc.get("security")
        result = {}
        for item in (doc.get("paths") or {}).values():
            for method, op in (item or {}).items():
                if isinstance(op, dict) and op.get("operationId"):
                    security = op.get("security", default)
                    secured = bool(security) and any(req for req in security)   # [] or [{}] = public
                    result[op["operationId"]] = ("secured",) if secured else None
        return result

    @staticmethod
    def _asyncapi(path):
        doc = yaml.safe_load(_read(path)) or {}
        result = {}
        for key, message in ((doc.get("components") or {}).get("messages") or {}).items():
            result[key] = None                                     # e.g. notificationCreated
            result[(message or {}).get("name") or key] = None      # e.g. notification.created
        return result

    @staticmethod
    def _proto(path):
        text = _strip_comments(_read(path))
        result = {}
        for service, body in re.findall(r"\bservice\s+(\w+)\s*\{((?:[^{}]|\{[^{}]*\})*)\}", text):
            for rpc in re.findall(r"\brpc\s+(\w+)\s*\(", body):
                result[f"{service}/{rpc}"] = None
        return result

    @staticmethod
    def _graphql(path):
        text = _strip_comments(_read(path))
        text = re.sub(r'"""(?:.|\n)*?"""', "", text)          # block descriptions
        text = re.sub(r'"(?:[^"\\\n]|\\.)*"', '""', text)      # line descriptions and strings
        result = {}
        for kind, body in re.findall(r"\b(?:extend\s+)?type\s+(Query|Mutation|Subscription)\b[^{]*\{([^}]*)\}", text):
            # A field starts at depth 0 with "name(" or "name:"; its directives follow until the next field.
            for name, rest in _graphql_fields(body):
                auth = re.search(r"@auth\s*\(\s*roles\s*:\s*\[([^\]]*)\]", rest)
                result[f"{kind}.{name}"] = ("roles", re.findall(r"\w+", auth.group(1))) if auth else None
        return result

    def _graphql_role_enum(self):
        for path in glob.glob(os.path.join(self.root, "graphql", "*.graphqls")):
            match = re.search(r"\benum\s+Role\s*\{([^}]*)\}", _strip_comments(_read(path)))
            if match:
                return re.findall(r"\b[A-Z][A-Z0-9_]*\b", re.sub(r'"[^"]*"', "", match.group(1)))
        return []


def _read(path):
    with open(path, encoding="utf-8") as file:
        return file.read()


def _strip_comments(text):
    return re.sub(r"(?m)(^|\s)(#|//).*$", r"\1", text)


def _graphql_fields(body):
    """[(name, text up to the next field)] of the fields in a type body; arguments may span lines."""
    starts = []
    for match in re.finditer(r"^\s*(\w+)\s*[(:]", body, re.M):
        before = body[:match.start()]
        if before.count("(") == before.count(")"):          # not inside another field's arguments
            starts.append((match.group(1), match.end(1)))
    return [(name, body[begin:starts[i + 1][1] if i + 1 < len(starts) else len(body)])
            for i, (name, begin) in enumerate(starts)]


# ── Specs ────────────────────────────────────────────────────────────────────────────────────────────────────────

def done_ids(root):
    path = os.path.join(root, "status", "specs-done.txt")
    if not os.path.isfile(path):
        return set()
    return {line.strip() for line in _read(path).splitlines() if line.strip() and not line.startswith("#")}


def service_specs(root, service):
    """[(id, file, spec)] of sparta-spec/backend/NN-<service>/*.yml."""
    result = []
    for path in sorted(glob.glob(os.path.join(root, "sparta-spec", "backend", "*-" + service, "*.yml"))):
        spec = yaml.safe_load(_read(path)) or {}
        if isinstance(spec, dict) and spec.get("id"):
            result.append((spec["id"], os.path.relpath(path, root).replace(os.sep, "/"), spec))
    return result


def spec_operations(spec):
    """[(contract, id)] the spec builds. Entries that aren't {contract, ...} maps (notes) are skipped."""
    api = spec.get("api") or {}
    messaging = spec.get("messaging") or {}
    found = []
    for entry, field in [(e, "operation") for e in api.get("external") or []] \
            + [(e, "method") for e in api.get("grpc_serves") or []] \
            + [(e, "message") for e in api.get("realtime") or []]:
        if isinstance(entry, dict) and entry.get(field) and str(entry.get("contract", "")).split("/")[0] in (
                "openapi", "graphql", "proto", "asyncapi"):
            found += [(entry["contract"], op) for op in _split(str(entry[field]))]
    for entry in (messaging.get("produces") or []) + (messaging.get("consumes") or []):
        if isinstance(entry, dict) and entry.get("event"):
            found += [(entry.get("contract", "asyncapi/events.yaml"), op) for op in _split(str(entry["event"]))]
    return found


def access_by(spec):
    """{id: spec id} for the operations whose access tests another spec owns: an api.external entry with
    access_by: <spec> (GW-01 routes the operations; their token checks are GW-02's)."""
    owners = {}
    for entry in (spec.get("api") or {}).get("external") or []:
        if isinstance(entry, dict) and entry.get("access_by") and entry.get("operation"):
            for op in _split(str(entry["operation"])):
                owners[op] = str(entry["access_by"])
    return owners


def _split(value):
    """'Svc/A, B' → Svc/A, Svc/B; 'Query.a, b' → Query.a, Query.b; 'a.x / a.y' → a.x, a.y; '(notes)' dropped."""
    while re.search(r"\([^()]*\)", value):
        value = re.sub(r"\s*\([^()]*\)", "", value)
    result, prefix = [], ""
    for part in (p.strip() for p in re.split(r",|;|\s/\s", value)):
        if not part:
            continue
        match = re.match(r"^(\w+/|(?:Query|Mutation|Subscription)\.)", part)
        if match:
            prefix = match.group(1)
        elif prefix and re.fullmatch(r"\w+", part):
            part = prefix + part
        result.append(part)
    return result


def _part_of_an_operation(contract, op):
    """A GraphQL field of an object type (WatchVideo.playedSec) is answered inside a Query or Mutation, which the
    spec or another one lists; it is not an operation of its own."""
    return contract.startswith("graphql/") and re.fullmatch(r"[A-Z]\w*\.\w+", op) is not None \
        and not op.startswith(("Query.", "Mutation.", "Subscription."))


# ── Tests ────────────────────────────────────────────────────────────────────────────────────────────────────────

def annotations(root, service):
    """({api ids}, {access id: {roles}}) from services/<service>/src/test/**/*.java."""
    api, access = set(), {}
    for path in glob.glob(os.path.join(root, "services", service, "src", "test", "**", "*.java"), recursive=True):
        text = re.sub(r"(?s)/\*.*?\*/|//[^\n]*", "", _read(path))
        for args in re.findall(r"@ApiTest\s*\(([^)]*)\)", text):
            api.update(re.findall(r'"([^"]+)"', args))
        for args in re.findall(r"@AccessTest\s*\(([^)]*)\)", text):
            role = re.search(r'role\s*=\s*(?:"([^"]+)"|(?:AccessTest\.)?NO_TOKEN)', args)
            op = re.search(r'"([^"]+)"', args[:role.start()] + args[role.end():]) if role else None
            if op and role:
                access.setdefault(op.group(1), set()).add(role.group(1) or NO_TOKEN)
    return api, access


# ── Check ────────────────────────────────────────────────────────────────────────────────────────────────────────

def check(root, service, all_specs=False):
    """(rows, problems). rows: [(spec, id, api ok, access text)]; problems: [str]."""
    contracts = Contracts(root)
    done = done_ids(root)
    api, access = annotations(root, service)
    rows, problems, seen = [], [], set()
    for spec_id, file, spec in service_specs(root, service):
        if not all_specs and spec_id not in done:
            continue
        owners = access_by(spec)
        for contract, op in spec_operations(spec):
            if _part_of_an_operation(contract, op):
                continue
            known = contracts.operations(contract)
            if known is None:
                problems.append(f"{spec_id}: contract {contract} does not exist ({file})")
                continue
            if op not in known and op in contracts.parts(contract):
                continue   # a security scheme or a channel: it exists, and the operations using it are tested
            if op not in known:
                problems.append(f"{spec_id}: `{op}` is not in contracts/{contract} ({file})")
                continue
            if op in seen:
                continue
            seen.add(op)
            has_api = op in api
            if not has_api:
                problems.append(f"{spec_id}: `{op}` has no @ApiTest")
            access_text = "–"
            missing = _missing_access(known[op], access.get(op, set()), contracts.graphql_roles)
            if known[op] is not None and op in owners:
                access_text, missing = f"in {owners[op]}", []   # that spec's own tests check the access
                seen.discard(op)   # so the owner's own listing still asks for its access tests
            elif known[op] is not None:
                access_text = "ok" if not missing else "missing " + ", ".join(missing)
            for need in missing:
                problems.append(f"{spec_id}: `{op}` has no @AccessTest for {need}")
            rows.append((spec_id, op, has_api, access_text))
    return rows, problems


def _missing_access(need, have, all_roles):
    if need is None:
        return []
    missing = [] if NO_TOKEN in have else [f"role {NO_TOKEN} (no token)"]
    real = have - {NO_TOKEN}
    if need[0] == "secured":
        if not real:
            missing.append("an allowed role")
        return missing
    allowed = need[1]
    missing += [f"role {role}" for role in allowed if role not in have]
    others = [role for role in all_roles if role not in allowed]
    if others and not (real & set(others)):
        missing.append("a role that is not allowed (" + " or ".join(others) + ")")
    return missing


def report(service, rows, problems, all_specs):
    lines = [f"### API and access-test coverage: {service}", ""]
    if not rows and not problems:
        scope = "its specs" if all_specs else "its specs in status/specs-done.txt"
        lines += [f"No contract operations in {scope}.", ""]
        return "\n".join(lines)
    if rows:
        lines += ["| Spec | Operation | @ApiTest | @AccessTest |", "|---|---|:---:|---|"]
        lines += [f"| {s} | `{op}` | {'✅' if ok else '❌'} | {acc} |" for s, op, ok, acc in rows]
        lines.append("")
    if problems:
        lines += [f"**{len(problems)} missing**", ""] + [f"- {p}" for p in problems] + [""]
    return "\n".join(lines)


def main(argv):
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    parser.add_argument("service")
    parser.add_argument("--all-specs", action="store_true", help="every spec of the service, done or not")
    parser.add_argument("--summary", help="also append the Markdown report to this file")
    parser.add_argument("--root", default=os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__)))))
    args = parser.parse_args(argv)
    sys.stdout.reconfigure(encoding="utf-8")
    rows, problems = check(args.root, args.service, args.all_specs)
    text = report(args.service, rows, problems, args.all_specs)
    print(text)
    if args.summary:
        with open(args.summary, "a", encoding="utf-8") as out:
            out.write(text + "\n")
    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
