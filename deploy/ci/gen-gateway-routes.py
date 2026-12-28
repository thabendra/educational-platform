#!/usr/bin/env python3
"""The gateway's route table (GW-01): contracts -> deploy/gateway/routes.generated.yaml.

    python deploy/ci/gen-gateway-routes.py [--contracts contracts] [--out routes.generated.yaml] [--check]

Routes come only from the contracts (GW-01, AC-11): every REST operation of contracts/openapi/*.yaml (POST
/v1/graphql included, bff-api.yaml), the chat WebSocket (asyncapi/chat-websocket.yaml) and the notification stream
(asyncapi/notification-sse.yaml). A path or method that is not here never reaches a service.

One route per operation, sorted by path, then method:
  id         <target>.<operationId>; chat.socket and notification.stream for the two realtime routes
  kind       http, websocket or sse
  path       as in the contract, {name} for a path parameter
  methods    the operation's method
  target     the service, from the path's prefix (TARGETS, the table of GW-01's business rules)
  timeoutMs  the operation's x-timeout-ms, else common.yaml's x-transport-policy timeoutMs; null for the realtime
             routes (no timeout, GW-04)
  auth       the operation's security: bearer (bearerAuth), upload (uploadCredential) or none
  limits     the request's rate-limit buckets (GW-03), each {bucket, subject, setting}: first the general one (user
             on bearer routes, ip on public ones; none on upload routes and JWKS), then the route's own from its
             x-rate-limit (bucket op). subject is ip, user, user:{param} or {param}; setting names the number in
             contracts/config/config-catalogue.yaml, so the file holds no numbers (NFR-MA-09). No limits: no key.
  corsCredentials  true on the routes of CORS_CREDENTIALS only

Before the routes, cors: the CORS rules of common.yaml's x-transport-policy (methods, allowed and exposed headers,
preflight cache), so the gateway keeps no copy. The allowed origins are not here: they are a setting
(gateway.cors.allowed-origins, contracts/config/config-catalogue.yaml), different locally.

The two AsyncAPI files say how they authenticate only in prose, so REALTIME says it here, with its source.
Fails (exit 1, every problem listed) on a path no prefix of TARGETS covers, a security scheme the gateway doesn't know,
two routes for one path and method, an operation without operationId, a CORS_CREDENTIALS route that does not exist,
a CORS rule missing from x-transport-policy, or a rate limit the gateway can't enforce: an x-rate-limit key that
RATE_LIMITS doesn't map and NOT_GATEWAY doesn't skip, a RATE_LIMITS operation no contract has, a setting the catalogue
lacks, a subject's {param} the path lacks, a user subject on a route without a user, or a contract number that differs
from the setting's default. With --check it writes nothing and fails when the committed file differs from what the
contracts make.
"""
import argparse
import difflib
import glob
import os
import re
import sys

try:
    import yaml
except ImportError:
    sys.exit("gen-gateway-routes.py needs PyYAML: python3 -m pip install pyyaml")

ROOT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "..")
CONTRACTS = os.path.join(ROOT, "contracts")
OUT = os.path.join(ROOT, "deploy", "gateway", "routes.generated.yaml")
METHODS = ("get", "put", "post", "patch", "delete")

# The path prefix of each service (GW-01 business rules). A path matches a prefix when it is the prefix or goes on
# after a "/". A new prefix is a new line here, on purpose: nothing is routed by accident.
TARGETS = [
    ("/.well-known/jwks.json", "account"),
    ("/v1/signups", "account"),
    ("/v1/auth", "account"),
    ("/v1/password-resets", "account"),
    ("/v1/invites", "account"),
    ("/v1/uploads", "video"),
    ("/v1/videos", "video"),
    ("/v1/graphql", "graphql"),
    ("/v1/chat/ws", "chat"),
    ("/v1/notifications/stream", "notification"),
]

# OpenAPI security scheme -> the gateway's check (GW-02).
AUTH = {"bearerAuth": "bearer", "uploadCredential": "upload"}

# The realtime contracts: what they say only in prose (GW-01 decision, option A).
REALTIME = {
    "chat-websocket.yaml": {"id": "chat.socket", "kind": "websocket", "auth": "none",
                            "why": "Chat checks the JWT itself, in the socket's first message (§5.4)"},
    "notification-sse.yaml": {"id": "notification.stream", "kind": "sse", "auth": "bearer",
                              "why": "opened with Authorization: Bearer <access JWT> (A-14)"},
}

# The routes that answer CORS with Access-Control-Allow-Credentials: true (GW-01 CORS rule): the browser sends the
# stream cookie there (A-35, VID-10). Every other route: no credentials (x-transport-policy allowCredentials false).
CORS_CREDENTIALS = {"video.getStreamAccess": "A-35, VID-10: the stream-access cookie"}

# The general limits (NFR-SE-06, common.yaml x-transport-policy.generalRateLimits) by the route's auth. Upload routes
# have none: one vendor's uploads would share the per-IP bucket, and AC-7 says another upload is not affected; their
# per-upload bucket limits them (GW-03 decision D2).
GENERAL = {"bearer": ("user", "gateway.rate-limit.per-user-per-min"),
           "none": ("ip", "gateway.rate-limit.per-ip-public-per-min")}
# Routes with no bucket at all (GW-03 business rules: "Not counted").
NOT_COUNTED = {"account.getJwks": "the JWKS: the gateway and Chat fetch it"}
# The x-rate-limit keys the gateway enforces: route -> {key: (subject, setting)}. subject None: the key restates the
# general limit (only its number is checked). The numbers live in the catalogue, the contract's text must match.
RATE_LIMITS = {
    "account.startSignup": {"perIp": ("ip", "account.signup.per-ip-per-min")},
    "account.verifySignup": {"perIp": ("ip", "account.signup.per-ip-per-min")},
    "account.login": {"perIp": ("ip", "account.login.per-ip-per-min")},
    "account.startPasswordReset": {"perIp": ("ip", "gateway.rate-limit.public-form-per-ip-per-min")},
    "account.verifyPasswordReset": {"perIp": ("ip", "gateway.rate-limit.public-form-per-ip-per-min")},
    "account.inspectInvite": {"perIp": ("ip", "gateway.rate-limit.public-form-per-ip-per-min")},
    "account.acceptInvite": {"perIp": ("ip", "gateway.rate-limit.public-form-per-ip-per-min")},
    "video.startUpload": {"perUser": ("user", "gateway.rate-limit.vendor-action-per-user-per-min")},
    "video.deleteVideo": {"perUser": ("user", "gateway.rate-limit.vendor-action-per-user-per-min")},
    "video.getStreamAccess": {"perUser": ("user:{videoId}", "video.stream.per-user-per-min")},
    "video.getPartUrls": {"perUpload": ("{uploadId}", "gateway.rate-limit.part-urls-per-upload-per-min")},
    "graphql.graphql": {"perUser": (None, "gateway.rate-limit.per-user-per-min")},
}
# x-rate-limit keys enforced elsewhere (GW-03 "Not here"): Account's Redis Lua and BFF-01's @rateLimit.
NOT_GATEWAY = {"perEmail", "perAccount", "perSignup", "perReset", "perField"}
CATALOGUE = os.path.join("config", "config-catalogue.yaml")

# x-transport-policy.cors key -> the route file's cors key
CORS_RULES = {"allowedMethods": "methods", "allowedHeaders": "allowedHeaders", "exposedHeaders": "exposedHeaders",
              "maxAgeSec": "maxAgeSec"}

HEADER = """# The gateway's routes (GW-01). Generated by deploy/ci/gen-gateway-routes.py from contracts/; never edit by hand.
# Change a contract, then: python deploy/ci/gen-gateway-routes.py  (CI fails when this file is out of date, AC-11)
"""


class ContractError(Exception):
    pass


def load_yaml(path):
    with open(path, encoding="utf-8") as f:
        return yaml.safe_load(f) or {}


def target_of(path):
    for prefix, service in TARGETS:
        if path == prefix or path.startswith(prefix + "/"):
            return service
    return None


def auth_of(security, where, problems):
    schemes = {name for requirement in (security or []) for name in requirement}
    if not schemes:
        return "none"
    if len(schemes) > 1 or not schemes <= AUTH.keys():
        problems.append(f"{where}: security {sorted(schemes)} is not one of {sorted(AUTH)}")
        return None
    return AUTH[schemes.pop()]


def rest_routes(contracts, problems):
    common = load_yaml(os.path.join(contracts, "openapi", "common.yaml"))
    default_timeout = ((common.get("components") or {}).get("x-transport-policy") or {}).get("timeoutMs")
    if not isinstance(default_timeout, int):
        problems.append("openapi/common.yaml: components.x-transport-policy.timeoutMs is missing")
    routes = []
    for file in sorted(glob.glob(os.path.join(contracts, "openapi", "*.yaml"))):
        name = os.path.basename(file)
        doc = load_yaml(file)
        for path, item in (doc.get("paths") or {}).items():
            for method, op in (item or {}).items():
                if method not in METHODS or not isinstance(op, dict):
                    continue
                where = f"openapi/{name} {method.upper()} {path}"
                target = target_of(path)
                if target is None:
                    problems.append(f"{where}: no service for this path (add its prefix to TARGETS)")
                    continue
                if not op.get("operationId"):
                    problems.append(f"{where}: no operationId")
                    continue
                auth = auth_of(op.get("security", doc.get("security")), where, problems)
                route = {"id": f"{target}.{op['operationId']}", "kind": "http", "path": path,
                         "methods": [method.upper()], "target": target,
                         "timeoutMs": op.get("x-timeout-ms", default_timeout), "auth": auth}
                if op.get("x-rate-limit"):
                    route["x-rate-limit"] = op["x-rate-limit"]   # read by add_limits, never written out
                routes.append(route)
    return routes


def realtime_routes(contracts, problems):
    routes = []
    for name, known in REALTIME.items():
        file = os.path.join(contracts, "asyncapi", name)
        if not os.path.exists(file):
            problems.append(f"asyncapi/{name}: missing")
            continue
        for channel, body in (load_yaml(file).get("channels") or {}).items():
            path = (body or {}).get("address")
            bindings = (body or {}).get("bindings") or {}
            method = ((bindings.get("ws") or bindings.get("http") or {}).get("method") or "GET").upper()
            where = f"asyncapi/{name} channel {channel}"
            target = target_of(path or "")
            if target is None:
                problems.append(f"{where}: no service for {path} (add its prefix to TARGETS)")
                continue
            routes.append({"id": known["id"], "kind": known["kind"], "path": path, "methods": [method],
                           "target": target, "timeoutMs": None, "auth": known["auth"]})
    return routes


def settings_of(contracts, problems):
    """The catalogue's settings as {"<section>.<key>": default}."""
    path = os.path.join(contracts, CATALOGUE)
    if not os.path.exists(path):
        problems.append(f"{CATALOGUE}: missing (the rate limits' numbers live there)")
        return {}
    sections = load_yaml(path).get("settings") or {}
    return {f"{section}.{key}": (body or {}).get("default")
            for section, keys in sections.items() for key, body in (keys or {}).items()}


def per_minute(text):
    """10 from "10 per minute" or "10 per minute per video"; None when the text is not a number per minute."""
    m = re.match(r"\s*(\d+) per minute\b", str(text))
    return int(m.group(1)) if m else None


def add_limits(routes, settings, problems):
    """Each route's limits (see the module text) from GENERAL, NOT_COUNTED and RATE_LIMITS."""
    rate_limits = RATE_LIMITS
    ids = {r["id"] for r in routes}
    for route_id in sorted(set(rate_limits) - ids):
        problems.append(f"RATE_LIMITS names {route_id}, which no contract has")
    for route_id in sorted(set(NOT_COUNTED) - ids):
        problems.append(f"NOT_COUNTED names {route_id}, which no contract has")

    def setting(name, where):
        if name not in settings:
            problems.append(f"{where}: setting {name} is not in {CATALOGUE}")
        return name

    for r in routes:
        declared = r.pop("x-rate-limit", None) or {}
        if r["id"] in NOT_COUNTED:
            continue
        limits = []
        if r["auth"] in GENERAL:
            bucket, name = GENERAL[r["auth"]]
            limits.append({"bucket": bucket, "setting": setting(name, r["id"])})
        mapped = rate_limits.get(r["id"], {})
        for key, text in declared.items():
            where = f"{r['id']} x-rate-limit {key}"
            if key in NOT_GATEWAY:
                continue
            if key not in mapped:
                problems.append(f"{where}: the gateway has no bucket for it (add it to RATE_LIMITS or NOT_GATEWAY)")
                continue
            subject, name = mapped[key]
            setting(name, where)
            number = per_minute(text)
            if number is None:
                problems.append(f"{where}: '{text}' is not '<n> per minute' (the gateway's window is a minute)")
            elif name in settings and settings[name] != number:
                problems.append(f"{where}: the contract says {number}, {name} defaults to {settings[name]}")
            if subject is None:
                continue
            if subject.startswith("user") and r["auth"] != "bearer":
                problems.append(f"{where}: subject {subject} needs a user, but the route's auth is {r['auth']}")
            for param in re.findall(r"\{([^}]+)}", subject):
                if "{" + param + "}" not in r["path"]:
                    problems.append(f"{where}: subject {subject} needs {{{param}}}, which {r['path']} lacks")
            limits.append({"bucket": "op", "subject": subject, "setting": name})
        for key in sorted(set(mapped) - set(declared)):
            problems.append(f"{r['id']}: RATE_LIMITS maps {key}, which its x-rate-limit lacks")
        if limits:
            r["limits"] = limits


def route_table(contracts):
    """The sorted routes; ContractError lists every problem."""
    problems = []
    routes = rest_routes(contracts, problems) + realtime_routes(contracts, problems)
    seen, ids = {}, set()
    for r in routes:
        key = (r["path"], r["methods"][0])
        if key in seen:
            problems.append(f"{r['methods'][0]} {r['path']}: two routes ({seen[key]}, {r['id']})")
        seen[key] = r["id"]
        if r["id"] in ids:
            problems.append(f"{r['id']}: two routes with this id")
        ids.add(r["id"])
    for route_id in CORS_CREDENTIALS:
        if route_id not in ids:
            problems.append(f"CORS_CREDENTIALS names {route_id}, which no contract has")
    for r in routes:
        if r["id"] in CORS_CREDENTIALS:
            r["corsCredentials"] = True
    add_limits(routes, settings_of(contracts, problems), problems)
    if problems:
        raise ContractError("\n".join(f"  - {p}" for p in problems))
    return sorted(routes, key=lambda r: (r["path"], r["methods"][0]))


def cors_policy(contracts):
    """The CORS rules of common.yaml's x-transport-policy; ContractError when one is missing."""
    common = load_yaml(os.path.join(contracts, "openapi", "common.yaml"))
    policy = (((common.get("components") or {}).get("x-transport-policy") or {}).get("cors")) or {}
    missing = [key for key in CORS_RULES if policy.get(key) in (None, [], "")]
    if missing:
        raise ContractError(f"  - openapi/common.yaml: x-transport-policy.cors has no {', '.join(missing)}")
    return {out: policy[key] for key, out in CORS_RULES.items()}


def render(routes, cors):
    return HEADER + yaml.safe_dump({"cors": cors, "routes": routes}, sort_keys=False, allow_unicode=True, width=120)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    parser.add_argument("--contracts", default=CONTRACTS, help="the contracts folder (default: this repo's)")
    parser.add_argument("--out", default=OUT, help="the route file (default: deploy/gateway/routes.generated.yaml)")
    parser.add_argument("--check", action="store_true", help="write nothing; fail when --out differs")
    args = parser.parse_args(argv)
    try:
        text = render(route_table(args.contracts), cors_policy(args.contracts))
    except ContractError as e:
        sys.stderr.write(f"gen-gateway-routes.py: the contracts can't be turned into routes:\n{e}\n")
        return 1
    count = text.count("\n- id: ")
    if args.check:
        committed = open(args.out, encoding="utf-8").read() if os.path.exists(args.out) else ""
        if committed != text:
            diff = difflib.unified_diff(committed.splitlines(), text.splitlines(), "committed", "from the contracts",
                                        lineterm="")
            print(f"{args.out} is out of date: run python deploy/ci/gen-gateway-routes.py and commit it.")
            print("\n".join(list(diff)[:60]))
            return 1
        print(f"{count} routes; the committed route file is what the contracts make.")
        return 0
    os.makedirs(os.path.dirname(os.path.abspath(args.out)), exist_ok=True)
    with open(args.out, "w", encoding="utf-8", newline="\n") as out:
        out.write(text)
    print(f"{count} routes -> {os.path.relpath(args.out)}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
