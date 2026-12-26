"""Tests of gen-gateway-routes.py (GW-01 AC-11). Run: python3 -m unittest discover -s deploy/ci -p "test_*.py" """
import importlib.util
import io
import os
import tempfile
import textwrap
import unittest
from contextlib import redirect_stderr, redirect_stdout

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
      x-rate-limit: {perUser: "10 per hour"}
  /v1/uploads/{uploadId}:
    get: {operationId: getUpload, security: [{uploadCredential: []}]}
    delete: {operationId: cancelUpload, security: [{uploadCredential: []}]}
  /v1/uploads/{uploadId}/complete:
    post: {operationId: completeUpload, security: [{uploadCredential: []}], x-timeout-ms: 30000}
  /v1/videos/{videoId}/stream-access:
    post: {operationId: getStreamAccess, security: [{bearerAuth: []}]}
"""
CHAT = """
channels:
  chat: {address: /v1/chat/ws, bindings: {ws: {method: GET}}}
"""
SSE = """
channels:
  stream: {address: /v1/notifications/stream, bindings: {http: {method: GET}}}
"""


class GatewayRoutesTest(unittest.TestCase):

    def contracts(self, root, video=VIDEO, chat=CHAT, sse=SSE, extra=None):
        files = {"openapi/common.yaml": COMMON, "openapi/video-api.yaml": video, "asyncapi/chat-websocket.yaml": chat,
                 "asyncapi/notification-sse.yaml": sse, **(extra or {})}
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
            "target": "video", "timeoutMs": 10000, "auth": "bearer", "rateLimit": {"perUser": "10 per hour"}})
        self.assertEqual(r["video.getUpload"]["auth"], "upload")
        self.assertEqual(r["video.cancelUpload"]["methods"], ["DELETE"])
        self.assertNotIn("rateLimit", r["video.getUpload"])

    def test_an_operations_timeout_wins_over_the_transport_policy(self):   # complete upload: 30 s (AC-5)
        self.assertEqual(self.routes()["video.completeUpload"]["timeoutMs"], 30000)

    def test_no_security_means_a_public_route(self):
        video = VIDEO.replace("security: [{uploadCredential: []}], x-timeout-ms", "x-timeout-ms")
        self.assertEqual(self.routes(video=video)["video.completeUpload"]["auth"], "none")

    def test_the_realtime_routes_have_no_timeout_and_their_own_auth(self):
        r = self.routes()

        self.assertEqual(r["chat.socket"], {"id": "chat.socket", "kind": "websocket", "path": "/v1/chat/ws",
                                            "methods": ["GET"], "target": "chat", "timeoutMs": None, "auth": "none"})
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

    def test_the_committed_file_is_what_todays_contracts_make(self):   # AC-11
        with redirect_stdout(io.StringIO()):
            self.assertEqual(gr.main(["--check"]), 0)

    def test_todays_contracts_route_every_operation(self):
        with open(gr.OUT, encoding="utf-8") as f:
            routes = {r["id"]: r for r in yaml.safe_load(f)["routes"]}
        self.assertEqual(routes["graphql.graphql"]["path"], "/v1/graphql")
        self.assertEqual(routes["video.completeUpload"]["timeoutMs"], 30000)
        self.assertEqual(routes["account.getJwks"]["auth"], "none")
        self.assertEqual({r["target"] for r in routes.values()},
                         {"account", "video", "graphql", "chat", "notification"})
        self.assertTrue(routes["video.getStreamAccess"]["corsCredentials"])


if __name__ == "__main__":
    unittest.main()
