"""The error catalogue (CON-03): the rows below are the source; contracts/errors/error-catalogue.yaml is generated.

    python deploy/ci/gen-errors.py            write the catalogue (after adding or changing a row)
    python deploy/ci/gen-errors.py --check    write nothing; fail on a broken rule or a stale file (CI's contracts job)

A new code: use it in its contract (x-error-codes, @errors, ...), add its row here, run this, commit both. Rules: every
used code has a row and every row is used (or retired); a message is at most 120 characters, has no internal words and
only {placeholders} that are details keys named in its notes; two codes never mean the same unless listed in ALIASES.
"""
import argparse, re, glob, io, yaml, collections, os, sys

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))   # deploy/ci/ -> the repository

# code: (http, grpc, message, retry, details)
# retry: NO = fix the input / do something else first · LATER = try again after a wait · REFRESH = refresh the token and repeat
E = {
 # general
 "FIELD_INVALID": (400, "INVALID_ARGUMENT", "Check this field.", "NO", "field names the input; message says the rule, e.g. \"Username must be 3–30 letters, digits or _.\""),
 "TEXT_LENGTH": (400, "INVALID_ARGUMENT", "Write between 1 and 1,000 characters.", "NO", ""),
 "METHOD_NOT_ALLOWED": (405, "UNIMPLEMENTED", "This action isn't allowed here.", "NO", "wrong HTTP method on a known path; reply has an Allow header (PLT-01)"),
 "PAYLOAD_TOO_LARGE": (413, "INVALID_ARGUMENT", "The request is too large.", "NO", "REST and GraphQL bodies up to 1 MB"),
 "UNAUTHENTICATED": (401, "UNAUTHENTICATED", "Please log in again.", "REFRESH", "The web app refreshes once, then sends to login"),
 "FORBIDDEN": (403, "PERMISSION_DENIED", "You don't have access to that.", "NO", "Role not allowed (FR-LI-09)"),
 "NOT_FOUND": (404, "NOT_FOUND", "This item doesn't exist or is no longer available.", "NO", "Also for items that aren't yours (NFR-PR-03)"),
 "INVALID_STATE": (409, "FAILED_PRECONDITION", "This can't be done right now.", "NO", "details.currentStatus"),
 "INVALID_CURSOR": (400, "INVALID_ARGUMENT", "The list changed. Reload it.", "NO", "Reload from the top (§5.11)"),
 "RATE_LIMITED": (429, "RESOURCE_EXHAUSTED", "Too many requests. Try again in a moment.", "LATER", "Retry-After header; details.retryAfterSec"),
 "SERVICE_UNAVAILABLE": (503, "UNAVAILABLE", "This part is unavailable right now. Try again in a moment.", "LATER", "Used in partial GraphQL results"),
 "GATEWAY_TIMEOUT": (504, "DEADLINE_EXCEEDED", "That took too long. Try again.", "LATER", ""),
 "EDIT_CONFLICT": (409, "ABORTED", "Someone else changed this just now. Reload and try again.", "NO", "optimistic locking: the row changed since it was read (PLT-03, §8.3)"),
 "JOB_RUNNING": (409, "ABORTED", "This job is already running.", "LATER", "management endpoint only (PLT-07)"),
 "IDEMPOTENCY_KEY_REUSED": (409, "ALREADY_EXISTS", "This request was already sent with different details. Please try again.", "NO", "same Idempotency-Key, different body (CON-04)"),
 "REQUEST_IN_PROGRESS": (409, "ABORTED", "Your previous request is still being processed. Try again in a moment.", "LATER", "same Idempotency-Key while the first request runs (CON-04)"),
 "UNSUPPORTED_MEDIA_TYPE": (415, "INVALID_ARGUMENT", "The request format isn't supported.", "NO", "body not application/json (CON-04)"),
 "INTERNAL_ERROR": (500, "INTERNAL", "Something went wrong. Try again; if it keeps happening, quote this code.", "LATER", "message shows the requestId"),
 # graphql transport
 "GRAPHQL_PARSE_FAILED": (400, "INVALID_ARGUMENT", "The request couldn't be read.", "NO", "A frontend bug"),
 "GRAPHQL_VALIDATION_FAILED": (400, "INVALID_ARGUMENT", "The request asks for something that doesn't exist.", "NO", "A frontend bug"),
 "QUERY_TOO_DEEP": (400, "INVALID_ARGUMENT", "The request is too complex.", "NO", "Depth above 8"),
 "QUERY_TOO_COSTLY": (400, "INVALID_ARGUMENT", "The request is too complex.", "NO", "Cost above 1,000"),
 "QUERY_TOO_LARGE": (400, "INVALID_ARGUMENT", "The request is too large.", "NO", "Query text above 10 KB"),
 "OPERATION_NAME_REQUIRED": (400, "INVALID_ARGUMENT", "The request has no operation name.", "NO", "A frontend bug"),
 # sockets and streams
 "AUTH_REQUIRED": (401, "UNAUTHENTICATED", "Please log in again.", "REFRESH", "WebSocket: first message wasn't auth"),
 "INVALID_MESSAGE": (400, "INVALID_ARGUMENT", "The message couldn't be read.", "NO", "WebSocket envelope invalid; close 4400"),
 "TOO_MANY_SUBSCRIPTIONS": (429, "RESOURCE_EXHAUSTED", "Too many open conversations in this tab.", "NO", "More than 50 topics on one socket"),
 "TOO_MANY_STREAMS": (429, "RESOURCE_EXHAUSTED", "Too many open tabs. Close one and try again.", "NO", "More than 5 SSE streams per user"),
 # sign-up and codes
 "EMAIL_ALREADY_REGISTERED": (409, "ALREADY_EXISTS", "This email is already registered.", "NO", "Show a link to Log in (FR-SU-03); accepted risk NFR-SE-08"),
 "USERNAME_TAKEN": (409, "ALREADY_EXISTS", "This username is already taken.", "NO", ""),
 "PASSWORD_MISMATCH": (400, "INVALID_ARGUMENT", "The passwords don't match.", "NO", "field = the confirmation field"),
 "CODE_INVALID": (400, "INVALID_ARGUMENT", "That code isn't right.", "NO", "details.triesLeft"),
 "CODE_EXPIRED": (400, "INVALID_ARGUMENT", "This code has expired. Request a new one.", "NO", "Also after 5 wrong codes"),
 "CODE_REPLACED": (410, "FAILED_PRECONDITION", "This code is no longer valid. Use the latest one.", "NO", "FR-FP-04"),
 "CODE_ALREADY_USED": (409, "FAILED_PRECONDITION", "This code has already been used.", "NO", "FR-FP-11"),
 "CODE_LIMIT": (429, "RESOURCE_EXHAUSTED", "Too many codes requested. Try again in an hour.", "LATER", "5 codes per email per hour; details.retryAfterSec"),
 "RESEND_TOO_SOON": (429, "RESOURCE_EXHAUSTED", "You can request a new code in {retryAfterSec} seconds.", "LATER", "details.retryAfterSec"),
 "SIGNUP_NOT_FOUND": (404, "NOT_FOUND", "This sign-up has expired. Please start again.", "NO", "FR-SU-10"),
 "SIGNUP_REPLACED": (410, "FAILED_PRECONDITION", "A newer sign-up was started for this email.", "NO", "FR-SU-12"),
 "EMAIL_UNAVAILABLE": (503, "UNAVAILABLE", "We couldn't send the email. Try again in a few minutes.", "LATER", "No code limit used up (NFR-RE-06)"),
 # login and sessions
 "INVALID_CREDENTIALS": (401, "UNAUTHENTICATED", "Invalid email or password", "NO", "Same for a wrong email, a wrong password and a removed account (FR-LI-02, FR-LI-05)"),
 "ACCOUNT_SUSPENDED": (403, "PERMISSION_DENIED", "Your account is suspended.", "NO", "FR-LI-05"),
 "ACCOUNT_LOCKED": (429, "RESOURCE_EXHAUSTED", "Too many attempts, try again in 15 minutes", "LATER", "details.retryAfterSec (FR-LI-03)"),
 "SESSION_EXPIRED": (401, "UNAUTHENTICATED", "Your session has ended. Please log in again.", "NO", "Keep the page address for after login (FR-LI-08)"),
 "REFRESH_TOKEN_REUSED": (401, "UNAUTHENTICATED", "For your security you've been logged out everywhere. Please log in again.", "NO", "All sessions ended (NFR-SE-17); one repeat within 30 s is allowed (CR-17)"),
 "UPLOAD_IN_PROGRESS": (409, "FAILED_PRECONDITION", "Not possible while a video is uploading.", "LATER", "Logout, password change, a second upload (FR-UP-20, FR-UP-21)"),
 "INVALID_CURRENT_PASSWORD": (400, "INVALID_ARGUMENT", "Your current password isn't right.", "NO", "Counts towards the lockout (FR-PF-04)"),
 "PASSWORD_SAME_AS_CURRENT": (400, "INVALID_ARGUMENT", "Choose a password different from your current one.", "NO", "FR-FP-05"),
 # password reset and invites
 "RESET_NOT_FOUND": (404, "NOT_FOUND", "This reset has expired. Please start again.", "NO", ""),
 "RESET_TOKEN_INVALID": (401, "UNAUTHENTICATED", "Please start again.", "NO", "Expired after 10 minutes or already used (FR-FP-12)"),
 "INVITE_NOT_FOUND": (404, "NOT_FOUND", "This link isn't valid.", "NO", ""),
 "INVITE_USED": (409, "FAILED_PRECONDITION", "This link has already been used. Log in instead.", "NO", ""),
 "INVITE_EXPIRED": (410, "FAILED_PRECONDITION", "This invitation has expired.", "NO", "Vendor link (48 h): ask the Super Admin to resend. Group invite (7 days)."),
 # admin
 "VENDOR_NAME_TAKEN": (409, "ALREADY_EXISTS", "A channel with this name already exists.", "NO", "Includes removed vendors' names (CR-12)"),
 "NAME_CONFIRMATION_MISMATCH": (400, "INVALID_ARGUMENT", "Type the vendor's name exactly to confirm.", "NO", "FR-VM-07"),
 "FEEDBACK_LIMIT": (429, "RESOURCE_EXHAUSTED", "You can send 5 feedback items a day. Try again tomorrow.", "LATER", "FR-FB-03"),
 # upload
 "CONTENT_RIGHTS_NOT_ACCEPTED": (403, "PERMISSION_DENIED", "Accept the content-rights statement before uploading.", "NO", "FR-VM-11"),
 "FILE_TYPE_NOT_ALLOWED": (400, "INVALID_ARGUMENT", "Only MP4 videos can be uploaded.", "NO", "FR-UP-06"),
 "FILE_TOO_LARGE": (400, "INVALID_ARGUMENT", "Videos can be at most 4 GB.", "NO", "FR-UP-06"),
 "RESOLUTION_NOT_ALLOWED": (400, "INVALID_ARGUMENT", "This resolution isn't supported. Use a landscape video in an accepted resolution.", "NO", "BR-PR-02, BR-PR-03"),
 "THUMBNAIL_INVALID": (400, "INVALID_ARGUMENT", "The thumbnail must be a JPG or PNG of at most 2 MB.", "NO", "CR-14"),
 "DUPLICATE_TITLE": (409, "ALREADY_EXISTS", "Your channel already has a video with this title.", "NO", "details.videoId, details.title (FR-UP-07)"),
 "DUPLICATE_DESCRIPTION": (409, "ALREADY_EXISTS", "Your channel already has a video with this description.", "NO", "details.videoId, details.title"),
 "UPLOAD_CREDENTIAL_INVALID": (401, "UNAUTHENTICATED", "This upload has expired. Start it again.", "NO", "Missing, expired or for another upload"),
 "UPLOAD_NOT_FOUND": (404, "NOT_FOUND", "This upload no longer exists.", "NO", ""),
 "UPLOAD_NOT_ACTIVE": (409, "FAILED_PRECONDITION", "Resume the upload first.", "NO", "Paused or being cancelled"),
 "UPLOAD_ENDED": (410, "FAILED_PRECONDITION", "This upload was stopped. Start it again.", "NO", "Cancelled or auto-deleted (FR-UP-11, FR-UP-12)"),
 "PART_NUMBER_INVALID": (400, "INVALID_ARGUMENT", "The upload went wrong. Start it again.", "NO", "A web app bug: part outside 1–10,000"),
 "PART_SIZE_INVALID": (400, "INVALID_ARGUMENT", "The upload went wrong. Start it again.", "NO", "A web app bug: size outside the allowed range"),
 "PARTS_MISMATCH": (400, "INVALID_ARGUMENT", "The uploaded parts don't match the file. Please upload again.", "NO", "Sizes don't add up (NFR-DI-10)"),
 # videos
 "VIDEO_UNAVAILABLE": (410, "FAILED_PRECONDITION", "This video is unavailable.", "NO", "Deleted, not yet published, or rejected (FR-WT-10). Merged with the old VIDEO_NOT_AVAILABLE."),
 "VIDEO_CHECK_UNAVAILABLE": (503, "UNAVAILABLE", "We couldn't check the video. Try again in a moment.", "LATER", "Video down; fail closed (§5.10)"),
 # engagement
 "SUBSCRIPTION_LIMIT": (429, "RESOURCE_EXHAUSTED", "You can follow up to 1,000 channels.", "NO", "FR-SB-06"),
 "NOT_FRIENDS": (409, "FAILED_PRECONDITION", "You can only do this with friends.", "NO", "Invite or share to a non-friend"),
 "PENDING_LIMIT": (429, "RESOURCE_EXHAUSTED", "You have 50 requests waiting. Wait for answers or cancel some.", "NO", "FR-FR-10"),
 "FRIEND_LIMIT": (429, "RESOURCE_EXHAUSTED", "You or they already have 500 friends.", "NO", "FR-FR-10"),
 "DECLINED_RECENTLY": (409, "FAILED_PRECONDITION", "You can send another request to this person after 7 days.", "NO", "FR-FR-09"),
 "ALREADY_HANDLED": (409, "FAILED_PRECONDITION", "Already handled", "NO", "Request or invite already answered or cancelled (FR-NT-05)"),
 "FRIEND_CHECK_UNAVAILABLE": (503, "UNAVAILABLE", "We couldn't check your friends. Try again in a moment.", "LATER", "Engagement down; fail closed (§5.9)"),
 # chat
 "GROUP_FULL": (409, "RESOURCE_EXHAUSTED", "This group is full (20 places, including invitations).", "NO", "CR-03"),
 "ALREADY_MEMBER": (409, "ALREADY_EXISTS", "They're already in this group.", "NO", ""),
 "ALREADY_INVITED": (409, "ALREADY_EXISTS", "They already have an invitation.", "NO", ""),
 "INVITE_NO_LONGER_VALID": (409, "FAILED_PRECONDITION", "This invitation is no longer valid", "NO", "No longer friends (CR-03)"),
 "OWNER_MUST_TRANSFER": (409, "FAILED_PRECONDITION", "Hand the group to another member before you leave.", "NO", "FR-GR-03"),
 "ROOM_FULL": (409, "RESOURCE_EXHAUSTED", "This room already has 20 videos.", "NO", "CR-04"),
 "ALREADY_IN_ROOM": (409, "ALREADY_EXISTS", "Already in this room", "NO", "Harmless repeat (§5.10)"),
 "LAST_VIDEO": (409, "FAILED_PRECONDITION", "A room needs at least one video. Delete the room instead.", "NO", "CR-04"),
 "READ_ONLY": (409, "FAILED_PRECONDITION", "This discussion is read-only.", "NO", "The week after its video was deleted (FR-DL-10)"),
 "ALREADY_PUBLIC": (409, "ALREADY_EXISTS", "This message is already public.", "NO", "details.doubtId (CR-06)"),
 "ALREADY_REPORTED": (409, "ALREADY_EXISTS", "You've already reported this.", "NO", ""),
}

# Codes that mean the same to the user (same message, http and grpc) on purpose: code -> (the other code, why).
# Any other pair with the same meaning fails the check (it happened before: VIDEO_NOT_AVAILABLE and VIDEO_UNAVAILABLE).
ALIASES = {
 "AUTH_REQUIRED": ("UNAUTHENTICATED", "WebSocket only: the first frame was not auth (the socket closes with 4401)"),
 "QUERY_TOO_COSTLY": ("QUERY_TOO_DEEP", "two GraphQL limits (cost 1,000, depth 8): the code tells the frontend which"),
 "PART_SIZE_INVALID": ("PART_NUMBER_INVALID", "two upload part checks (size, number): the code tells the uploader which"),
}

# Words a user must never read in a message (catalogue rules: no internal words).
INTERNAL_WORDS = re.compile(
    r"\b(exception|database|sql|stack ?trace|null|undefined|java|kotlin|spring|grpc|hibernate|jdbc|postgres(ql)?|redis"
    r"|sqs|sns|kafka|traceback|errno)\b", re.I)
MESSAGE_MAX = 120
HTTP = {400, 401, 403, 404, 405, 409, 410, 412, 413, 415, 422, 429, 500, 502, 503, 504}
GRPC = {"INVALID_ARGUMENT", "UNAUTHENTICATED", "PERMISSION_DENIED", "NOT_FOUND", "FAILED_PRECONDITION", "ALREADY_EXISTS",
        "ABORTED", "RESOURCE_EXHAUSTED", "UNAVAILABLE", "DEADLINE_EXCEEDED", "INTERNAL", "UNIMPLEMENTED", "OUT_OF_RANGE",
        "CANCELLED", "DATA_LOSS", "UNKNOWN"}
RETRY = {"NO", "LATER", "REFRESH"}
RETIRED = re.compile(r"\bretired \d{4}-\d{2}-\d{2}\b")

RULES = [
 "The code is stable and machine-readable; clients decide behaviour from it, never from the message.",
 "message is plain English, safe to show to the user; {name} placeholders are filled from details.",
 "The same code is used on every channel: REST error.code, GraphQL errors[].extensions.code, gRPC ErrorInfo.reason, WebSocket error.payload.code, SSE.",
 "http is the REST and GraphQL-transport status; grpc is the status services return to each other and to GraphQL.",
 "retry: NO = change something first · LATER = the same request may succeed after a wait · REFRESH = refresh the access token and repeat once.",
 "Adding a code is fine; renaming or removing one is a breaking change (NFR-CO-08).",
]
HEADER = "# SPARTA error catalogue (CON-03). Generated from every contract's error lists, then given messages.\n"

# Codes every channel can return, declared by the platform rather than by one contract.
FRAMEWORK_USES = {
 "INTERNAL_ERROR": ["all REST and GraphQL"],
 "IDEMPOTENCY_KEY_REUSED": ["every operation with an idempotency key (CON-04)"],
 "REQUEST_IN_PROGRESS": ["every operation with an idempotency key (CON-04)"],
 "UNSUPPORTED_MEDIA_TYPE": ["all REST and GraphQL with a body (CON-04)"],
 "JOB_RUNNING": ["management POST /actuator/jobs/{name}/run (PLT-07)", "management POST /actuator/resync/{table} (PLT-06)"],
 "EDIT_CONFLICT": ["all REST, GraphQL and gRPC writes (PLT-03)"],
 "METHOD_NOT_ALLOWED": ["all REST (PLT-01)"],
 "GATEWAY_TIMEOUT": ["all REST and GraphQL"],
}
WEBSOCKET_CODES = ["AUTH_REQUIRED", "UNAUTHENTICATED", "FORBIDDEN", "NOT_FOUND", "TEXT_LENGTH", "READ_ONLY", "RATE_LIMITED",
                   "INVALID_MESSAGE", "TOO_MANY_SUBSCRIPTIONS"]
SSE_CODES = ["UNAUTHENTICATED", "TOO_MANY_STREAMS", "RATE_LIMITED"]


def read(path):
    with io.open(path, encoding="utf-8", newline="") as f:
        return f.read()


def collect_uses(contracts):
    """Where each code can come from: REST x-error-codes, GraphQL @errors, the socket and stream contracts, the platform."""
    uses = collections.defaultdict(set)
    for f in sorted(glob.glob(os.path.join(contracts, "openapi", "*.yaml"))):
        d = yaml.safe_load(read(f))
        for p, item in (d.get("paths") or {}).items():
            for m, op in item.items():
                if isinstance(op, dict) and "x-error-codes" in op:
                    for st, cs in op["x-error-codes"].items():
                        for c in cs:
                            uses[c].add("REST %s %s" % (m.upper(), p))
    for f in sorted(glob.glob(os.path.join(contracts, "graphql", "*.graphqls"))):
        t = read(f)
        for fld, cs in re.findall(r'\n  (\w+)[^\n]*\n(?:    @[^\n]*\n)*?    @errors\(codes: \[([^\]]*)\]\)', t):
            for c in re.findall(r'"(\w+)"', cs):
                uses[c].add("GraphQL " + fld)
    ws = read(os.path.join(contracts, "asyncapi", "chat-websocket.yaml"))
    for c in WEBSOCKET_CODES:
        if c in ws:
            uses[c].add("WebSocket")
        else:
            uses[c].add("WebSocket (missing from chat-websocket.yaml)")
    for c in SSE_CODES:
        uses[c].add("SSE")
    for c, where in FRAMEWORK_USES.items():
        uses[c].update(where)
    return uses


def problems(codes, uses, aliases=None):
    """Everything wrong with the rows and their uses, one line each; empty when the catalogue may be written."""
    aliases = ALIASES if aliases is None else aliases
    found = []
    for c in sorted(set(uses) - set(codes)):
        found.append("%s is used (%s) but has no row: add it to E in deploy/ci/gen-errors.py" % (c, ", ".join(sorted(uses[c]))))
    for c, where in sorted(uses.items()):
        for w in sorted(where):
            if "missing from" in w:
                found.append("%s: %s" % (c, w))
    for c in sorted(codes):
        http, grpc, msg, retry, notes = codes[c]
        if not re.fullmatch(r"[A-Z][A-Z0-9_]*", c):
            found.append("%s: a code is UPPER_SNAKE_CASE" % c)
        if c not in uses and not RETIRED.search(notes):
            found.append("%s is used nowhere: use it in a contract, or write 'retired <date>' in its notes" % c)
        if http not in HTTP:
            found.append("%s: http %s is not one of %s" % (c, http, sorted(HTTP)))
        if grpc not in GRPC:
            found.append("%s: grpc %s is not a gRPC status" % (c, grpc))
        if retry not in RETRY:
            found.append("%s: retry %s is not NO, LATER or REFRESH" % (c, retry))
        if not msg.strip():
            found.append("%s: the message is empty" % c)
        if len(msg) > MESSAGE_MAX:
            found.append("%s: the message has %d characters, at most %d" % (c, len(msg), MESSAGE_MAX))
        word = INTERNAL_WORDS.search(msg)
        if word:
            found.append("%s: the message has the internal word '%s'" % (c, word.group(0)))
        for ph in re.findall(r"\{([^{}]*)\}", msg):
            if c == "INTERNAL_ERROR" and ph == "requestId":
                continue   # the reply's own requestId, so support can find the logs (not a details key)
            if ph.endswith("Id"):
                found.append("%s: the message shows the id {%s}; ids never go in messages" % (c, ph))
            elif ("details.%s" % ph) not in notes:
                found.append("%s: the placeholder {%s} is not a details key named in its notes (details.%s)" % (c, ph, ph))
    for c, (other, why) in sorted(aliases.items()):
        if c not in codes or other not in codes:
            found.append("alias %s -> %s: both codes must exist" % (c, other))
        elif meaning(codes[c]) != meaning(codes[other]):
            found.append("alias %s -> %s: they no longer mean the same; remove the alias" % (c, other))
        if not why.strip():
            found.append("alias %s -> %s needs a reason" % (c, other))
    same = collections.defaultdict(list)
    for c in sorted(codes):
        same[meaning(codes[c])].append(c)
    for group in same.values():
        first = group[0]
        for c in group[1:]:
            if not (aliases.get(c, (None,))[0] in group or aliases.get(first, (None,))[0] == c):
                found.append("%s means the same as %s (same message, http and grpc): reuse %s, or list it in ALIASES"
                             " with the reason" % (c, first, first))
    return found


def meaning(row):
    http, grpc, msg = row[0], row[1], row[2]
    return (msg, http, grpc)


def build(codes, uses):
    out = collections.OrderedDict()
    out["catalogue"] = "SPARTA error codes"
    out["version"] = 1
    out["rules"] = RULES
    out["codes"] = collections.OrderedDict()
    for c in sorted(codes):
        http, grpc, msg, retry, notes = codes[c]
        e = collections.OrderedDict([("http", http), ("grpc", grpc), ("message", msg), ("retry", retry)])
        if notes:
            e["notes"] = notes
        e["usedBy"] = sorted(uses.get(c, ()))
        out["codes"][c] = e
    return out


class _Dumper(yaml.SafeDumper):
    pass


_Dumper.add_representer(collections.OrderedDict, lambda d, v: d.represent_dict(v.items()))


def render(catalogue):
    return HEADER + yaml.dump(catalogue, Dumper=_Dumper, sort_keys=False, allow_unicode=True, width=160)


def main(argv):
    parser = argparse.ArgumentParser(description="Build contracts/errors/error-catalogue.yaml, or check it (CON-03).")
    parser.add_argument("--check", action="store_true",
                        help="write nothing; fail when the rows break a rule or the committed file is not what they make")
    parser.add_argument("--contracts", default=os.path.join(ROOT, "contracts"), help="the contracts folder")
    args = parser.parse_args(argv)
    uses = collect_uses(args.contracts)
    found = problems(E, uses)
    target = os.path.join(args.contracts, "errors", "error-catalogue.yaml")
    text = render(build(E, uses))
    if args.check:
        committed = read(target) if os.path.exists(target) else ""
        if committed != text:
            found.append("contracts/errors/error-catalogue.yaml is not what deploy/ci/gen-errors.py makes: edit E there,"
                         " run it, and commit both")
    if found:
        print("Error catalogue problems:\n" + "\n".join("- " + p for p in found), file=sys.stderr)
        return 1
    if args.check:
        print("error catalogue: %d codes, every rule holds, the committed file is up to date" % len(E))
        return 0
    os.makedirs(os.path.dirname(target), exist_ok=True)
    with io.open(target, "w", encoding="utf-8", newline="\n") as f:
        f.write(text)
    print("wrote %s: %d codes" % (target, len(E)))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
