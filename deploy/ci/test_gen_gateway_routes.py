"""Tests of gen-gateway-routes.py (GW-01 AC-11). Run: python3 -m unittest discover -s deploy/ci -p "test_*.py" """
import importlib.util
import io
import os
import tempfile
import textwrap
import unittest
from contextlib import redirect_stderr, redirect_stdout
from unittest import mock

import yaml

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.join(HERE, "..", "..")
_spec = importlib.util.spec_from_file_location("gen_gateway_routes", os.path.join(HERE, "gen-gateway-routes.py"))
gr = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(gr)

COMMON = """
components:
  x-transport-policy:
    timeoutMs: 10000
    cors:
      allowedOrigins: [https://app.example]
      allowedMethods: [GET, POST, DELETE]
      allowedHeaders: [Authorization, Content-Type]
      exposedHeaders: [X-Request-Id]
      allowCredentials: false
      maxAgeSec: 600
"""
VIDEO = """
paths:
  /v1/uploads:
    post:
      operationId: startUpload
      security: [{bearerAuth: []}]
      x-rate-limit: {perUser: "10 per minute", perEmail: "Account's, not the gateway's"}
  /v1/uploads/{uploadId}:
    get: {operationId: getUpload, security: [{uploadCredential: []}]}
    delete: {operationId: cancelUpload, security: [{uploadCredential: []}]}
  /v1/uploads/{uploadId}/complete:
    post: {operationId: completeUpload, security: [{uploadCredential: []}], x-timeout-ms: 30000}
  /v1/videos/{videoId}/stream-access:
    post:
      operationId: getStreamAccess
      security: [{bearerAuth: []}]
      x-rate-limit: {perUser: "10 per minute per video"}
  /v1/uploads/{uploadId}/part-urls:
    post: {operationId: getPartUrls, security: [{uploadCredential: []}], x-rate-limit: {perUpload: "60 per minute"}}
  /.well-known/jwks.json:
    get: {operationId: getJwks}
"""
CATALOGUE = """
settings:
  gateway:
    rate-limit.per-user-per-min: {default: 100}
    rate-limit.per-ip-public-per-min: {default: 60}
    rate-limit.vendor-action-per-user-per-min: {default: 10}
    rate-limit.part-urls-per-upload-per-min: {default: 60}
  video:
    stream.per-user-per-min: {default: 10}
"""
# The mapping for the test contracts above (today's contracts use the generator's own RATE_LIMITS).
LIMITS = {
    "video.startUpload": {"perUser": ("user", "gateway.rate-limit.vendor-action-per-user-per-min")},
    "video.getStreamAccess": {"perUser": ("user:{videoId}", "video.stream.per-user-per-min")},
    "video.getPartUrls": {"perUpload": ("{uploadId}", "gateway.rate-limit.part-urls-per-upload-per-min")},
}
NOT_COUNTED = {"account.getJwks": "the test's JWKS"}
CHAT = """
channels:
  chat: {address: /v1/chat/ws, bindings: {ws: {method: GET}}}
"""
SSE = """
channels:
  stream: {address: /v1/notifications/stream, bindings: {http: {method: GET}}}
"""


class GatewayRoutesTest(unittest.TestCase):

    def setUp(self):   # the test contracts' own mapping; the two tests of today's contracts restore the real one
        for name, table in (("RATE_LIMITS", LIMITS), ("NOT_COUNTED", NOT_COUNTED)):
            patch = mock.patch.object(gr, name, table)
            patch.start()
            self.addCleanup(patch.stop)

    def real_tables(self):
        mock.patch.stopall()

    def contracts(self, root, video=VIDEO, chat=CHAT, sse=SSE, catalogue=CATALOGUE, extra=None):
        files = {"openapi/common.yaml": COMMON, "openapi/video-api.yaml": video, "asyncapi/chat-websocket.yaml": chat,
                 "asyncapi/notification-sse.yaml": sse, "config/config-catalogue.yaml": catalogue, **(extra or {})}
        for rel, text in files.items():
            path = os.path.join(root, rel)
            os.makedirs(os.path.dirname(path), exist_ok=True)
            with open(path, "w", encoding="utf-8") as f:
                f.write(textwrap.dedent(text))
        return root

    def routes(self, **kw):
        with tempfile.TemporaryDirectory() as root:
            return {r["id"]: r for r in gr.route_table(self.contracts(root, **kw))}

    def problems(self, **kw):
        with tempfile.TemporaryDirectory() as root:
            with self.assertRaises(gr.ContractError) as e:
                gr.route_table(self.contracts(root, **kw))
            return str(e.exception)

    def test_one_route_per_operation_with_its_target_auth_and_timeout(self):
        r = self.routes()

        self.assertEqual(r["video.startUpload"], {
            "id": "video.startUpload", "kind": "http", "path": "/v1/uploads", "methods": ["POST"],
            "target": "video", "timeoutMs": 10000, "auth": "bearer",
            "limits": [{"bucket": "user", "setting": "gateway.rate-limit.per-user-per-min"},
                       {"bucket": "op", "subject": "user", "setting": "gateway.rate-limit.vendor-action-per-user-per-min"}]})
        self.assertEqual(r["video.getUpload"]["auth"], "upload")
        self.assertEqual(r["video.cancelUpload"]["methods"], ["DELETE"])

    def test_an_operations_timeout_wins_over_the_transport_policy(self):   # complete upload: 30 s (AC-5)
        self.assertEqual(self.routes()["video.completeUpload"]["timeoutMs"], 30000)

    def test_no_security_means_a_public_route(self):
        video = VIDEO.replace("security: [{uploadCredential: []}], x-timeout-ms", "x-timeout-ms")
        self.assertEqual(self.routes(video=video)["video.completeUpload"]["auth"], "none")

    def test_the_realtime_routes_have_no_timeout_and_their_own_auth(self):
        r = self.routes()

        self.assertEqual(r["chat.socket"], {"id": "chat.socket", "kind": "websocket", "path": "/v1/chat/ws",
                                            "methods": ["GET"], "target": "chat", "timeoutMs": None, "auth": "none",
                                            "limits": [{"bucket": "ip",
                                                        "setting": "gateway.rate-limit.per-ip-public-per-min"}]})
        self.assertEqual((r["notification.stream"]["kind"], r["notification.stream"]["auth"],
                          r["notification.stream"]["timeoutMs"]), ("sse", "bearer", None))

    def test_the_table_is_sorted_by_path_then_method(self):
        with tempfile.TemporaryDirectory() as root:
            keys = [(r["path"], r["methods"][0]) for r in gr.route_table(self.contracts(root))]
        self.assertEqual(keys, sorted(keys))

    def test_a_prefix_matches_only_whole_segments(self):
        self.assertEqual(gr.target_of("/v1/uploads/x/complete"), "video")
        self.assertEqual(gr.target_of("/v1/uploads"), "video")
        self.assertIsNone(gr.target_of("/v1/uploadsfoo"))
        self.assertIsNone(gr.target_of("/v1/nothing"))

    def test_a_path_of_no_known_service_fails(self):
        extra = {"openapi/other-api.yaml": "paths:\n  /v1/billing:\n    get: {operationId: bill}\n"}
        self.assertIn("/v1/billing: no service", self.problems(extra=extra))

    def test_an_unknown_security_scheme_fails(self):
        self.assertIn("is not one of", self.problems(video=VIDEO.replace("bearerAuth", "apiKey")))

    def test_two_routes_for_one_path_and_method_fail(self):
        extra = {"openapi/again-api.yaml": "paths:\n  /v1/uploads:\n    post: {operationId: startAgain}\n"}
        self.assertIn("POST /v1/uploads: two routes", self.problems(extra=extra))

    def test_an_operation_without_operation_id_fails(self):
        self.assertIn("no operationId", self.problems(video=VIDEO.replace("get: {operationId: getUpload, ", "get: {")))

    def test_only_the_stream_access_route_answers_cors_with_credentials(self):
        r = self.routes()

        self.assertTrue(r["video.getStreamAccess"]["corsCredentials"])
        self.assertEqual([i for i, route in r.items() if route.get("corsCredentials")], ["video.getStreamAccess"])

    def test_a_credentials_route_that_no_contract_has_fails(self):
        video = VIDEO.replace("operationId: getStreamAccess", "operationId: streamAccess")
        self.assertIn("CORS_CREDENTIALS names video.getStreamAccess", self.problems(video=video))

    def test_the_cors_rules_come_from_the_transport_policy_without_origins(self):
        with tempfile.TemporaryDirectory() as root:
            cors = gr.cors_policy(self.contracts(root))
        self.assertEqual(cors, {"methods": ["GET", "POST", "DELETE"], "allowedHeaders": ["Authorization", "Content-Type"],
                                "exposedHeaders": ["X-Request-Id"], "maxAgeSec": 600})

    def test_a_missing_cors_rule_fails(self):
        with tempfile.TemporaryDirectory() as root:
            contracts = self.contracts(root)
            with open(os.path.join(contracts, "openapi", "common.yaml"), "w", encoding="utf-8") as f:
                f.write("components:\n  x-transport-policy: {timeoutMs: 10000, cors: {allowedMethods: [GET]}}\n")
            with self.assertRaises(gr.ContractError) as e:
                gr.cors_policy(contracts)
        self.assertIn("allowedHeaders", str(e.exception))

    # ── rate limits (GW-03) ──────────────────────────────────────────────────────────────────────────────────

    def test_the_general_bucket_follows_the_auth(self):   # NFR-SE-06: per user on bearer, per IP on public routes
        r = self.routes()

        self.assertEqual(r["notification.stream"]["limits"],
                         [{"bucket": "user", "setting": "gateway.rate-limit.per-user-per-min"}])
        self.assertEqual(r["chat.socket"]["limits"][0]["bucket"], "ip")

    def test_route_buckets_name_their_subject_from_the_path(self):   # AC-7, AC-8
        r = self.routes()

        self.assertEqual(r["video.getStreamAccess"]["limits"][1],
                         {"bucket": "op", "subject": "user:{videoId}", "setting": "video.stream.per-user-per-min"})
        self.assertEqual(r["video.getPartUrls"]["limits"],
                         [{"bucket": "op", "subject": "{uploadId}",
                           "setting": "gateway.rate-limit.part-urls-per-upload-per-min"}])

    def test_upload_routes_have_no_general_bucket_and_the_jwks_none(self):   # decision D2; "not counted"
        r = self.routes()

        self.assertNotIn("limits", r["video.getUpload"])
        self.assertEqual([l["bucket"] for l in r["video.getPartUrls"]["limits"]], ["op"])
        self.assertNotIn("limits", r["account.getJwks"])

    def test_no_x_rate_limit_text_reaches_the_route_file(self):
        r = self.routes()

        self.assertFalse([i for i, route in r.items() if "x-rate-limit" in route or "rateLimit" in route])

    def test_a_key_the_gateway_doesnt_know_fails(self):
        video = VIDEO.replace('perEmail: "Account\'s, not the gateway\'s"', 'perDevice: "5 per minute"')
        self.assertIn("video.startUpload x-rate-limit perDevice: the gateway has no bucket", self.problems(video=video))

    def test_a_mapped_operation_that_no_contract_has_fails(self):
        video = VIDEO.replace("operationId: getPartUrls", "operationId: partUrls")
        self.assertIn("RATE_LIMITS names video.getPartUrls, which no contract has", self.problems(video=video))

    def test_a_contract_number_other_than_the_settings_default_fails(self):
        video = VIDEO.replace('perUpload: "60 per minute"', 'perUpload: "50 per minute"')
        self.assertIn("the contract says 50, gateway.rate-limit.part-urls-per-upload-per-min defaults to 60",
                      self.problems(video=video))

    def test_a_limit_that_is_not_per_minute_fails(self):
        video = VIDEO.replace('perUpload: "60 per minute"', 'perUpload: "60 per hour"')
        self.assertIn("'60 per hour' is not '<n> per minute'", self.problems(video=video))

    def test_a_setting_missing_from_the_catalogue_fails(self):
        catalogue = CATALOGUE.replace("    stream.per-user-per-min: {default: 10}\n", "    other: {default: 1}\n")
        self.assertIn("setting video.stream.per-user-per-min is not in", self.problems(catalogue=catalogue))

    def test_a_subject_whose_parameter_the_path_lacks_fails(self):
        with mock.patch.dict(LIMITS, {"video.getPartUrls": {"perUpload": ("{partId}", LIMITS["video.getPartUrls"]
                                                                          ["perUpload"][1])}}):
            self.assertIn("subject {partId} needs {partId}", self.problems())

    def test_a_user_subject_on_a_route_without_a_user_fails(self):
        with mock.patch.dict(LIMITS, {"video.getPartUrls": {"perUpload": ("user", LIMITS["video.getPartUrls"]
                                                                          ["perUpload"][1])}}):
            self.assertIn("subject user needs a user, but the route's auth is upload", self.problems())

    def test_check_passes_on_the_written_file_and_fails_on_an_edited_one(self):
        with tempfile.TemporaryDirectory() as root:
            contracts = self.contracts(os.path.join(root, "c"))
            out = os.path.join(root, "routes.yaml")
            with redirect_stdout(io.StringIO()):
                self.assertEqual(gr.main(["--contracts", contracts, "--out", out]), 0)
                self.assertEqual(gr.main(["--contracts", contracts, "--out", out, "--check"]), 0)
            with open(out, "a", encoding="utf-8") as f:
                f.write("# edited by hand\n")
            printed = io.StringIO()
            with redirect_stdout(printed):
                self.assertEqual(gr.main(["--contracts", contracts, "--out", out, "--check"]), 1)
            self.assertIn("out of date", printed.getvalue())

    def test_broken_contracts_exit_1_with_every_problem(self):
        with tempfile.TemporaryDirectory() as root:
            contracts = self.contracts(root, video=VIDEO.replace("bearerAuth", "apiKey"),
                                       extra={"openapi/x-api.yaml": "paths:\n  /v1/billing:\n    get: {operationId: b}\n"})
            err = io.StringIO()
            with redirect_stderr(err):
                self.assertEqual(gr.main(["--contracts", contracts, "--out", os.path.join(root, "r.yaml")]), 1)
        self.assertIn("/v1/billing", err.getvalue())
        self.assertIn("apiKey", err.getvalue())

    def test_the_committed_file_is_what_todays_contracts_make(self):   # AC-11, and every x-rate-limit maps (GW-03)
        self.real_tables()
        with redirect_stdout(io.StringIO()):
            self.assertEqual(gr.main(["--check"]), 0)

    def test_todays_contracts_route_every_operation(self):
        self.real_tables()
        with open(gr.OUT, encoding="utf-8") as f:
            routes = {r["id"]: r for r in yaml.safe_load(f)["routes"]}
        self.assertEqual(routes["graphql.graphql"]["path"], "/v1/graphql")
        self.assertEqual(routes["video.completeUpload"]["timeoutMs"], 30000)
        self.assertEqual(routes["account.getJwks"]["auth"], "none")
        self.assertEqual({r["target"] for r in routes.values()},
                         {"account", "video", "graphql", "chat", "notification"})
        self.assertTrue(routes["video.getStreamAccess"]["corsCredentials"])
        self.assertEqual(routes["account.startSignup"]["limits"][1],   # GW-03 AC-2
                         {"bucket": "op", "subject": "ip", "setting": "account.signup.per-ip-per-min"})
        self.assertNotIn("limits", routes["account.getJwks"])


if __name__ == "__main__":
    unittest.main()
