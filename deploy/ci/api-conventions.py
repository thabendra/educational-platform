#!/usr/bin/env python3
"""Checks the contracts against the API conventions (CON-04 AC-10, NFR-CO-08).

    python3 deploy/ci/api-conventions.py [--contracts contracts]

Reads contracts/openapi/*.yaml, contracts/graphql/*.graphqls and contracts/proto/**/*.proto and refuses:

  names     JSON and GraphQL fields and arguments camelCase; proto fields snake_case; enum values UPPER_SNAKE (media
            types such as video/mp4 are the web's own words and stay as they are)
  paths     REST paths /v1/..., lower-case segments, {camelCase} parameters, a collection before a {parameter} is plural
  times     a field named ...At / ..._at (or at) is a date-time / DateTime / google.protobuf.Timestamp; a written
            time is 2026-11-22T10:15:30.123Z; durations are whole seconds named ...Sec; sizes are bytes named ...Bytes
  paging    first/after or last/before (cursor) or page/pageSize (page numbers), never limit/offset/cursor; first and
            last at most 50, pageSize at most 100; a GraphQL ...Connection has edges and pageInfo: PageInfo!
  creates   every create takes a client-made key: a REST POST answering 201 has the Idempotency-Key header, a GraphQL
            create... mutation has idempotencyKey: UUID! in its input, a gRPC Create... request has idempotency_key

Every finding is an error. The few accepted ones are in EXCEPTIONS, each with its reason; an exception that no longer
matches anything is an error too, so the list stays true. Exits 1 when anything is found.
"""
import argparse
import glob
import os
import re
import sys

import yaml

MAX_FIRST = 50
MAX_PAGE_SIZE = 100

CAMEL = re.compile(r"^[a-z][a-zA-Z0-9]*$")
SNAKE = re.compile(r"^[a-z][a-z0-9]*(_[a-z0-9]+)*$")
UPPER_SNAKE = re.compile(r"^[A-Z][A-Z0-9]*(_[A-Z0-9]+)*$")
SEGMENT = re.compile(r"^[a-z][a-z0-9]*(-[a-z0-9]+)*$")
PARAMETER = re.compile(r"^\{([^}]*)\}$")
WRITTEN_TIME = re.compile(r"\b\d{4}-\d\d-\d\dT\d\d:\d\d[0-9:.]*(?:Z|[+-]\d\d:?\d\d)?")
GOOD_TIME = re.compile(r"^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d\.\d{3}Z$")
# Names that mean a duration or a size in another unit than whole seconds or bytes.
OTHER_DURATION = re.compile(r"(Seconds|Secs|Ms|Millis|Milliseconds|Minutes|Mins|Hours|Days|Duration)$")
OTHER_SIZE = re.compile(r"(Kb|Mb|Gb|KB|MB|GB|Kib|Mib|Gib|Size)$")
NOT_A_SIZE = {"pageSize"}                       # how many items, not bytes
TIME_NAME = re.compile(r"(^at$|At$|_at$)")
PAGING_WORDS = {"limit", "offset", "cursor", "page_token", "pageToken"}
GRAPHQL_INTEGERS = {"Int"}
PROTO_INTEGERS = {"int32", "int64", "uint32", "uint64", "sint32", "sint64", "fixed32", "fixed64"}
TIMESTAMP = "google.protobuf.Timestamp"

# (rule, subject) -> why the finding is accepted. Keep this short: a new entry needs a reason a reviewer agrees with.
EXCEPTIONS = {
    ("creates", "openapi POST /v1/signups/{signupId}/verify"):
        "creates the account and returns login tokens: replies with tokens are never stored (CON-04 edge case); "
        "a retry after success is 404 SIGNUP_NOT_FOUND",
    ("paths", "openapi /.well-known/jwks.json"):
        "the JWKS location is fixed by RFC 8615 / OIDC, not by our version scheme",
    ("paging", "proto NewestOpenDoubtsRequest.limit"):
        "not paging: a fixed top-N (the 5 newest, CHT-18, BFF-04); renaming a proto field is breaking (buf FILE)",
}


class Findings:
    """Collects findings; drops the accepted ones and remembers which exceptions were used."""

    def __init__(self, exceptions):
        self.exceptions = exceptions
        self.used = set()
        self.found = []

    def add(self, where, rule, subject, message):
        key = (rule, subject)
        if key in self.exceptions:
            self.used.add(key)
            return
        self.found.append(f"{where}  [{rule}] {message}")

    def unused(self):
        return [f"EXCEPTIONS  [{rule}] '{subject}' matches nothing any more: remove it"
                for rule, subject in self.exceptions if (rule, subject) not in self.used]


# ---------- shared name rules ----------

def check_unit_names(f, where, rule_subject, name, type_name, integers):
    """...At is a time, ...Sec / ...Bytes are integers, other units are refused."""
    camel = to_camel(name)
    if camel.endswith("Sec") and type_name not in integers:
        f.add(where, "times", rule_subject, f"{name}: a duration in seconds is an integer, not {type_name}")
    elif OTHER_DURATION.search(camel):
        f.add(where, "times", rule_subject, f"{name}: durations are whole seconds named ...Sec")
    if camel.endswith("Bytes") and type_name not in integers:
        f.add(where, "times", rule_subject, f"{name}: a size in bytes is an integer, not {type_name}")
    elif OTHER_SIZE.search(camel) and camel not in NOT_A_SIZE:
        f.add(where, "times", rule_subject, f"{name}: sizes are bytes named ...Bytes")


def to_camel(name):
    head, *rest = name.split("_")
    return head + "".join(part[:1].upper() + part[1:] for part in rest)


def check_written_times(f, where, text):
    for line_no, line in enumerate(text.splitlines(), 1):
        for match in WRITTEN_TIME.finditer(line):
            if not GOOD_TIME.match(match.group(0)):
                f.add(f"{where}:{line_no}", "times", f"{where}:{match.group(0)}",
                      f"{match.group(0)}: times are written in UTC with milliseconds and Z, e.g. "
                      "2026-11-22T10:15:30.123Z")


# ---------- OpenAPI ----------

def check_openapi(f, path):
    name = os.path.basename(path)
    with open(path, encoding="utf-8") as text:
        raw = text.read()
    check_written_times(f, name, raw)
    doc = yaml.safe_load(raw) or {}
    components = doc.get("components") or {}
    for path_name, item in (doc.get("paths") or {}).items():
        check_rest_path(f, name, path_name)
        for method, op in (item or {}).items():
            if method not in ("get", "put", "post", "patch", "delete") or not isinstance(op, dict):
                continue
            label = f"{name} {method.upper()} {path_name}"
            params = [resolve(p, components) for p in (item.get("parameters") or []) + (op.get("parameters") or [])]
            for p in params:
                check_parameter(f, label, p)
            if method == "post" and "201" in {str(code) for code in (op.get("responses") or {})}:
                has_key = any(p.get("_ref", "").endswith("/IdempotencyKey")
                              or (p.get("in") == "header" and p.get("name") == "Idempotency-Key") for p in params)
                if not has_key:
                    f.add(label, "creates", f"openapi POST {path_name}",
                          "creates something (201) but takes no Idempotency-Key header")
            body = ((op.get("requestBody") or {}).get("content") or {})
            for media in body.values():
                walk_schema(f, f"{label} request", (media or {}).get("schema"))
            for code, reply in (op.get("responses") or {}).items():
                for media in ((reply or {}).get("content") or {}).values():
                    walk_schema(f, f"{label} {code}", (media or {}).get("schema"))
    for schema_name, schema in (components.get("schemas") or {}).items():
        walk_schema(f, f"{name} {schema_name}", schema)


def check_rest_path(f, name, path_name):
    subject = f"openapi {path_name}"
    segments = path_name.strip("/").split("/")
    if segments[0] != "v1":
        f.add(f"{name} {path_name}", "paths", subject, "REST paths start with /v1/")
    for i, segment in enumerate(segments):
        parameter = PARAMETER.match(segment)
        if parameter:
            if not CAMEL.match(parameter.group(1)):
                f.add(f"{name} {path_name}", "paths", subject, f"{segment}: path parameters are camelCase")
            if i > 0 and not PARAMETER.match(segments[i - 1]) and not segments[i - 1].endswith("s"):
                f.add(f"{name} {path_name}", "paths", subject,
                      f"{segments[i - 1]}: the collection before {segment} is a plural noun")
        elif segment != "v1" and not SEGMENT.match(segment) and not segment.startswith("."):
            f.add(f"{name} {path_name}", "paths", subject, f"{segment}: path segments are lower-case")


def resolve(param, components):
    """A parameter with its $ref resolved (local or ./common.yaml); _ref keeps the reference."""
    ref = param.get("$ref")
    if not ref:
        return param
    found = dict(components.get("parameters", {}).get(ref.rsplit("/", 1)[-1], {})) if ref.startswith("#") else {}
    found["_ref"] = ref
    return found


def check_parameter(f, label, p):
    if p.get("in") not in ("query", "path"):
        return    # headers keep HTTP's own spelling (Idempotency-Key, X-Request-Id)
    name = p.get("name", "")
    if not CAMEL.match(name):
        f.add(label, "names", f"{label} {name}", f"parameter {name}: names are camelCase")
    if name in PAGING_WORDS:
        f.add(label, "paging", f"{label} {name}", f"parameter {name}: paging is first/after or page/pageSize")
    maximum = (p.get("schema") or {}).get("maximum")
    if name == "first" and (maximum is None or maximum > MAX_FIRST):
        f.add(label, "paging", f"{label} {name}", f"first needs a maximum of at most {MAX_FIRST}")
    if name == "pageSize" and (maximum is None or maximum > MAX_PAGE_SIZE):
        f.add(label, "paging", f"{label} {name}", f"pageSize needs a maximum of at most {MAX_PAGE_SIZE}")


def walk_schema(f, label, schema):
    if not isinstance(schema, dict) or "$ref" in schema:
        return
    enum = schema.get("enum")
    if enum and schema.get("type", "string") == "string":
        for value in enum:
            if isinstance(value, str) and "/" not in value and not UPPER_SNAKE.match(value):
                f.add(label, "names", f"{label} enum {value}", f"enum value {value}: enum values are UPPER_SNAKE")
    for prop, sub in (schema.get("properties") or {}).items():
        where = f"{label}.{prop}"
        if not CAMEL.match(prop):
            f.add(where, "names", where, f"{prop}: JSON fields are camelCase")
        sub = sub if isinstance(sub, dict) else {}
        types = sub.get("type") if isinstance(sub.get("type"), list) else [sub.get("type")]
        types = [t for t in types if t != "null"]    # OpenAPI 3.1: [string, "null"] is a nullable string
        main_type = types[0] if len(types) == 1 else None
        if TIME_NAME.search(prop) and "$ref" not in sub and not (main_type == "string"
                                                                  and sub.get("format") == "date-time"):
            f.add(where, "times", where, f"{prop}: a time is a string with format date-time")
        if "$ref" not in sub:
            check_unit_names(f, where, where, prop, main_type, {"integer"})
        walk_schema(f, where, sub)
    for key in ("items", "additionalProperties"):
        walk_schema(f, f"{label}[]", schema.get(key))
    for key in ("allOf", "oneOf", "anyOf"):
        for part in schema.get(key) or []:
            walk_schema(f, label, part)


# ---------- GraphQL ----------

GQL_TOKEN = re.compile(r'"""(?:.|\n)*?"""|"(?:\\.|[^"\\\n])*"|#[^\n]*|-?\d+(?:\.\d+)?|[A-Za-z_][A-Za-z0-9_]*'
                       r'|\.\.\.|[{}()\[\]:!=@,|&$]|\s+|.')


def gql_tokens(text):
    tokens, line = [], 1
    for match in GQL_TOKEN.finditer(text):
        value = match.group(0)
        if not value.isspace() and not value.startswith("#") and value != ",":
            kind = "string" if value.startswith('"') else "token"
            tokens.append((kind, value, line))
        line += value.count("\n")
    return tokens


class GqlParser:
    """Just enough GraphQL SDL: types, inputs, interfaces and enums with their fields, arguments and values."""

    def __init__(self, text):
        self.t = gql_tokens(text)
        self.i = 0

    def peek(self, ahead=0):
        j = self.i + ahead
        return self.t[j][1] if j < len(self.t) else None

    def take(self):
        token = self.t[self.i]
        self.i += 1
        return token

    def skip_strings(self):
        while self.i < len(self.t) and self.t[self.i][0] == "string":
            self.i += 1

    def skip_balanced(self, open_, close):
        depth = 0
        while self.i < len(self.t):
            value = self.take()[1]
            depth += value == open_
            depth -= value == close
            if depth == 0:
                return

    def skip_directives(self):
        while self.peek() == "@":
            self.i += 2
            if self.peek() == "(":
                self.skip_balanced("(", ")")

    def type_ref(self):
        if self.peek() == "[":
            self.take()
            inner, _ = self.type_ref()
            self.take()   # ]
            required = self.peek() == "!"
            if required:
                self.take()
            return inner, True
        name = self.take()[1]
        if self.peek() == "!":
            self.take()
        return name, False

    def value(self):
        if self.peek() in ("[", "{"):
            start = self.i
            self.skip_balanced(self.peek(), "]" if self.peek() == "[" else "}")
            return " ".join(v for _, v, _ in self.t[start:self.i])
        return self.take()[1]

    def definitions(self):
        found = []
        while self.i < len(self.t):
            self.skip_strings()
            if self.i >= len(self.t):
                break
            word = self.take()[1]
            if word == "extend":
                continue
            if word in ("type", "input", "interface", "enum"):
                kind, (_, name, line) = word, self.take()
                while self.peek() not in ("{", None) and self.peek() not in ("type", "input", "enum", "extend"):
                    if self.peek() == "@":
                        self.skip_directives()
                    else:
                        self.take()
                if self.peek() != "{":
                    continue
                self.take()
                members = self.enum_body() if kind == "enum" else self.fields()
                found.append({"kind": kind, "name": name, "line": line, "members": members})
            elif word == "directive":
                self.take()   # @
                self.take()   # name
                if self.peek() == "(":
                    self.skip_balanced("(", ")")
            elif word == "schema" and self.peek() == "{":
                self.skip_balanced("{", "}")
        return found

    def enum_body(self):
        values = []
        while self.peek() != "}":
            self.skip_strings()
            if self.peek() == "}":
                break
            _, name, line = self.take()
            values.append({"name": name, "line": line})
            self.skip_directives()
        self.take()
        return values

    def fields(self):
        fields = []
        while self.peek() != "}":
            self.skip_strings()
            if self.peek() == "}":
                break
            _, name, line = self.take()
            args = []
            if self.peek() == "(":
                self.take()
                while self.peek() != ")":
                    self.skip_strings()
                    _, arg, arg_line = self.take()
                    self.take()   # :
                    arg_type, _ = self.type_ref()
                    default = None
                    if self.peek() == "=":
                        self.take()
                        default = self.value()
                    self.skip_directives()
                    args.append({"name": arg, "type": arg_type, "default": default, "line": arg_line})
                self.take()
            self.take()   # :
            type_name, is_list = self.type_ref()
            required = self.t[self.i - 1][1] == "!"
            if self.peek() == "=":
                self.take()
                self.value()
            self.skip_directives()
            fields.append({"name": name, "line": line, "args": args, "type": type_name, "list": is_list,
                           "required": required})
        self.take()
        return fields


def check_graphql(f, paths):
    definitions = []
    for path in paths:
        name = os.path.basename(path)
        with open(path, encoding="utf-8") as text:
            raw = text.read()
        check_written_times(f, name, raw)
        for d in GqlParser(raw).definitions():
            d["file"] = name
            definitions.append(d)
    by_name = {}
    for d in definitions:
        by_name.setdefault(d["name"], []).append(d)
    for d in definitions:
        if d["kind"] == "enum":
            for v in d["members"]:
                if not UPPER_SNAKE.match(v["name"]):
                    f.add(f"{d['file']}:{v['line']}", "names", f"graphql {d['name']}.{v['name']}",
                          f"{d['name']}.{v['name']}: enum values are UPPER_SNAKE")
            continue
        for field in d["members"]:
            check_graphql_field(f, d, field, by_name)


def gql_fields(by_name, type_name):
    return {field["name"]: field for d in by_name.get(type_name, []) if d["kind"] != "enum" for field in d["members"]}


def check_graphql_field(f, d, field, by_name):
    where = f"{d['file']}:{field['line']}"
    label = f"{d['name']}.{field['name']}"
    subject = f"graphql {label}"
    if not CAMEL.match(field["name"]):
        f.add(where, "names", subject, f"{label}: GraphQL fields are camelCase")
    if TIME_NAME.search(field["name"]) and field["type"] != "DateTime":
        f.add(where, "times", subject, f"{label}: a time is a DateTime")
    if not field["list"]:
        check_unit_names(f, where, subject, field["name"], field["type"], GRAPHQL_INTEGERS)
    args = {a["name"]: a for a in field["args"]}
    for a in field["args"]:
        arg_where = f"{d['file']}:{a['line']}"
        if not CAMEL.match(a["name"]):
            f.add(arg_where, "names", f"{subject}({a['name']})", f"{label}({a['name']}): arguments are camelCase")
        if a["name"] in PAGING_WORDS:
            f.add(arg_where, "paging", f"{subject}({a['name']})",
                  f"{label}({a['name']}): paging is first/after or page/pageSize")
    for cursor, size in (("after", "first"), ("before", "last")):
        if cursor in args and size not in args:
            f.add(where, "paging", subject, f"{label}: {cursor} goes with {size}")
        if size in args and over(args[size]["default"], MAX_FIRST):
            f.add(where, "paging", subject, f"{label}: {size}'s default is at most {MAX_FIRST}")
    if "page" in args and "pageSize" not in args:
        f.add(where, "paging", subject, f"{label}: page goes with pageSize")
    if "pageSize" in args and over(args["pageSize"]["default"], MAX_PAGE_SIZE):
        f.add(where, "paging", subject, f"{label}: pageSize's default is at most {MAX_PAGE_SIZE}")
    if d["name"] == "Mutation" and field["name"].startswith("create"):
        input_type = args.get("input", {}).get("type")
        key = gql_fields(by_name, input_type).get("idempotencyKey") if input_type else None
        if key is None:
            f.add(where, "creates", subject, f"{label}: a create takes idempotencyKey: UUID! in its input")
    if d["kind"] == "input" and field["name"] == "idempotencyKey" and not (field["type"] == "UUID"
                                                                         and field["required"]):
        f.add(where, "creates", subject, f"{label}: idempotencyKey is UUID!")


def check_connections(f, paths):
    """Every ...Connection type has edges and pageInfo: PageInfo! (separate so the parse above stays one pass)."""
    for path in paths:
        name = os.path.basename(path)
        with open(path, encoding="utf-8") as text:
            for d in GqlParser(text.read()).definitions():
                if d["kind"] != "type" or not d["name"].endswith("Connection"):
                    continue
                fields = {field["name"]: field for field in d["members"]}
                info = fields.get("pageInfo")
                if "edges" not in fields or not info or info["type"] != "PageInfo" or not info["required"]:
                    f.add(f"{name}:{d['line']}", "paging", f"graphql {d['name']}",
                          f"{d['name']}: a connection has edges and pageInfo: PageInfo!")


def over(default, limit):
    try:
        return default is not None and int(default) > limit
    except ValueError:
        return False


# ---------- proto ----------

PROTO_TOKEN = re.compile(r'//[^\n]*|/\*(?:.|\n)*?\*/|"(?:\\.|[^"\\\n])*"|\'(?:\\.|[^\'\\\n])*\''
                         r'|[A-Za-z_][A-Za-z0-9_.]*|-?\d+|[{}()\[\]<>;=,]|\s+|.')


def proto_tokens(text):
    tokens, line = [], 1
    for match in PROTO_TOKEN.finditer(text):
        value = match.group(0)
        if not value.isspace() and not value.startswith("//") and not value.startswith("/*"):
            tokens.append((value, line))
        line += value.count("\n")
    return tokens


def parse_proto(text):
    """{'messages': {name: [fields]}, 'enums': [(enum, value, line)], 'rpcs': [(name, request, line)]}."""
    t, i = proto_tokens(text), 0
    messages, enums, rpcs = {}, [], []

    def skip_statement(j):
        depth = 0
        while j < len(t):
            depth += t[j][0] in "{[("
            depth -= t[j][0] in "}])"
            if t[j][0] == ";" and depth == 0:
                return j + 1
            if t[j][0] == "}" and depth == 0:
                return j + 1
            j += 1
        return j

    def block(j, owner, kind):
        """j points after '{'; returns the index after the matching '}'."""
        while j < len(t) and t[j][0] != "}":
            word = t[j][0]
            if word in ("message", "enum"):
                name = t[j + 1][0]
                if word == "message":
                    messages.setdefault(name, [])
                j = block(j + 3, name, word)
            elif word == "oneof":
                j = block(j + 3, owner, "message")
            elif word in ("option", "reserved", "extensions"):
                j = skip_statement(j)
            elif kind == "enum":
                enums.append((owner, word, t[j][1]))
                j = skip_statement(j)
            else:
                start = j
                if word in ("repeated", "optional"):
                    j += 1
                if t[j][0] == "map":
                    while t[j][0] != ">":
                        j += 1
                    field_type = "map"
                else:
                    field_type = t[j][0]
                j += 1
                messages.setdefault(owner, []).append({"name": t[j][0], "type": field_type, "line": t[j][1],
                                                       "repeated": t[start][0] == "repeated"})
                j = skip_statement(j)
        return j + 1

    while i < len(t):
        word = t[i][0]
        if word in ("message", "enum"):
            name = t[i + 1][0]
            messages.setdefault(name, []) if word == "message" else None
            i = block(i + 3, name, word)
        elif word == "service":
            i += 3
            while t[i][0] != "}":
                if t[i][0] == "rpc":
                    name, line = t[i + 1]
                    j = i + 3
                    if t[j][0] == "stream":
                        j += 1
                    rpcs.append((name, t[j][0].rsplit(".", 1)[-1], line))
                    i = skip_statement(i)
                else:
                    i = skip_statement(i)
            i += 1
        else:
            i = skip_statement(i)
    return {"messages": messages, "enums": enums, "rpcs": rpcs}


def check_proto(f, paths, root):
    parsed = {}
    for path in paths:
        name = os.path.relpath(path, root).replace(os.sep, "/")
        with open(path, encoding="utf-8") as text:
            raw = text.read()
        check_written_times(f, name, raw)
        parsed[name] = parse_proto(raw)
    all_messages = {}
    for name, p in parsed.items():
        for message, fields in p["messages"].items():
            all_messages.setdefault(message, fields)
    for name, p in parsed.items():
        for message, fields in p["messages"].items():
            for field in fields:
                where = f"{name}:{field['line']}"
                subject = f"proto {message}.{field['name']}"
                label = f"{message}.{field['name']}"
                if not SNAKE.match(field["name"]):
                    f.add(where, "names", subject, f"{label}: proto fields are snake_case")
                if field["name"] in PAGING_WORDS:
                    f.add(where, "paging", subject, f"{label}: paging is PageRequest or OffsetPageRequest")
                if TIME_NAME.search(field["name"]) and field["type"] != TIMESTAMP:
                    f.add(where, "times", subject, f"{label}: a time is a {TIMESTAMP}")
                if not field["repeated"]:
                    check_unit_names(f, where, subject, field["name"], field["type"], PROTO_INTEGERS)
        for enum, value, line in p["enums"]:
            if not UPPER_SNAKE.match(value):
                f.add(f"{name}:{line}", "names", f"proto {enum}.{value}", f"{enum}.{value}: enum values are UPPER_SNAKE")
        for rpc, request, line in p["rpcs"]:
            if rpc.startswith("Create"):
                fields = {field["name"]: field for field in p["messages"].get(request) or all_messages.get(request, [])}
                key = fields.get("idempotency_key")
                if not key or key["type"] != "string":
                    f.add(f"{name}:{line}", "creates", f"proto {rpc}",
                          f"{rpc}: a create takes string idempotency_key in {request}")


# ---------- main ----------

def lint(contracts, exceptions=None):
    """All findings for a contracts folder, accepted ones left out; unused exceptions are findings too."""
    f = Findings(EXCEPTIONS if exceptions is None else exceptions)
    for path in sorted(glob.glob(os.path.join(contracts, "openapi", "*.yaml"))):
        check_openapi(f, path)
    graphql = sorted(glob.glob(os.path.join(contracts, "graphql", "*.graphqls")))
    check_graphql(f, graphql)
    check_connections(f, graphql)
    proto_root = os.path.join(contracts, "proto")
    check_proto(f, sorted(glob.glob(os.path.join(proto_root, "**", "*.proto"), recursive=True)), proto_root)
    return f.found + f.unused()


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--contracts", default=os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "..",
                                                            "contracts"))
    args = parser.parse_args(argv)
    if not os.path.isdir(os.path.join(args.contracts, "openapi")):
        print(f"No contracts in {args.contracts}.", file=sys.stderr)
        return 1
    found = lint(args.contracts)
    for line in found:
        print(line)
    if found:
        print(f"{len(found)} API convention finding(s); see sparta-spec CON-04 business rules.", file=sys.stderr)
        return 1
    print("No API convention finding.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
