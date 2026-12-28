"""Tests of test-coverage.py (PLT-09). Run: python3 -m unittest discover -s deploy/ci -p "test_*.py" """
import importlib.util
import os
import tempfile
import textwrap
import unittest

_spec = importlib.util.spec_from_file_location(
    "test_coverage", os.path.join(os.path.dirname(os.path.abspath(__file__)), "test-coverage.py"))
tc = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(tc)

CONTRACTS = {
    "graphql/common.graphqls": """
        directive @auth(roles: [Role!]!) on FIELD_DEFINITION
        enum Role {
          CUSTOMER
          VENDOR
          SUPER_ADMIN
        }
        type Query {
          "Health of the schema."
          ping: String
        }
        """,
    "graphql/video.graphqls": """
        # Fields answered by the Video service.
        type WatchVideo { playedSec: Int }
        extend type Query {
          "One video."
          video(id: ID!): WatchVideo @auth(roles: [CUSTOMER, VENDOR])
        }
        extend type Mutation {
          startUpload(
            "Its title."
            title: String!
          ): String
            @auth(roles: [VENDOR])
          deleteVideo(id: ID!): Boolean @auth(roles: [VENDOR])
        }
        """,
    "openapi/video-api.yaml": """
        openapi: 3.1.0
        paths:
          /v1/uploads:
            post:
              operationId: createUpload
              security: [bearerAuth: []]
          /v1/health:
            get:
              operationId: getHealth
        """,
    "proto/sparta/video/v1/video.proto": """
        syntax = "proto3";
        // service Old { rpc Gone(A) returns (B); }
        service VideoService {
          rpc GetWatchVideo(A) returns (B);
          rpc ListLatest(A) returns (B) { option idempotency_level = NO_SIDE_EFFECTS; }
        }
        """,
    "asyncapi/events.yaml": """
        asyncapi: 3.0.0
        components:
          messages:
            video_published: {name: video.published}
            account_created: {name: account.created}
        """,
}

SPEC = """
    id: VID-99
    api:
      external:
        - {contract: graphql/video.graphqls, operation: "Mutation.startUpload, deleteVideo"}
        - {contract: graphql/video.graphqls, operation: "Query.video (WatchVideo)"}
        - {contract: graphql/video.graphqls, operation: WatchVideo.playedSec}
        - {contract: openapi/video-api.yaml, operation: createUpload}
      grpc_serves:
        - {contract: proto/sparta/video/v1/video.proto, method: "VideoService/GetWatchVideo, ListLatest"}
        - {contract: "grpc.health.v1 (standard)", method: Health/Check}
      realtime: []
    messaging:
      produces:
        - {event: video.published, contract: asyncapi/events.yaml}
      consumes:
        - "notes only"
"""

ALL_TESTS = """
    class VideoApiTest {
        @ApiTest("Mutation.startUpload") @AccessTest(value = "Mutation.startUpload", role = "VENDOR")
        @AccessTest(role = "CUSTOMER", value = "Mutation.startUpload")
        @AccessTest(value = "Mutation.startUpload", role = AccessTest.NO_TOKEN)
        void a() {}
        @ApiTest("Mutation.deleteVideo")
        @AccessTest(value = "Mutation.deleteVideo", role = "VENDOR")
        @AccessTest(value = "Mutation.deleteVideo", role = "SUPER_ADMIN")
        @AccessTest(value = "Mutation.deleteVideo", role = "NONE")
        void b() {}
        @ApiTest("Query.video")
        @AccessTest(value = "Query.video", role = "CUSTOMER") @AccessTest(value = "Query.video", role = "VENDOR")
        @AccessTest(value = "Query.video", role = "SUPER_ADMIN") @AccessTest(value = "Query.video", role = "NONE")
        void c() {}
        @ApiTest("createUpload") @AccessTest(value = "createUpload", role = "VENDOR")
        @AccessTest(value = "createUpload", role = "NONE")
        void d() {}
        @ApiTest("VideoService/GetWatchVideo") @ApiTest("VideoService/ListLatest") @ApiTest("video.published")
        void e() {}
    }
"""


class TestCoverageTest(unittest.TestCase):

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = self.tmp.name
        for path, text in CONTRACTS.items():
            self.write("contracts/" + path, text)
        self.write("sparta-spec/backend/04-video/VID-99-sample.yml", SPEC)
        self.write("status/specs-done.txt", "# done\nPLT-01\nVID-99\n")

    def tearDown(self):
        self.tmp.cleanup()

    def write(self, path, text):
        full = os.path.join(self.root, path)
        os.makedirs(os.path.dirname(full), exist_ok=True)
        with open(full, "w", encoding="utf-8") as out:
            out.write(textwrap.dedent(text))

    def given_tests(self, text):
        self.write("services/video/src/test/java/com/sparta/video/VideoApiTest.java", text)

    def problems(self, all_specs=False):
        return tc.check(self.root, "video", all_specs)[1]

    def test_every_operation_tested_passes(self):
        self.given_tests(ALL_TESTS)
        rows, problems = tc.check(self.root, "video")
        self.assertEqual([], problems)
        self.assertEqual({"Mutation.startUpload", "Mutation.deleteVideo", "Query.video", "createUpload",
                          "VideoService/GetWatchVideo", "VideoService/ListLatest", "video.published"},
                         {row[1] for row in rows})

    def test_a_mutation_without_api_test_is_named(self):  # AC-4
        self.given_tests(ALL_TESTS.replace('@ApiTest("Mutation.deleteVideo")', ""))
        self.assertEqual(["VID-99: `Mutation.deleteVideo` has no @ApiTest"], self.problems())
        self.assertEqual(1, tc.main(["video", "--root", self.root]))

    def test_graphql_access_needs_every_allowed_role_another_role_and_no_token(self):
        self.given_tests(ALL_TESTS
                   .replace('@AccessTest(role = "CUSTOMER", value = "Mutation.startUpload")', "")
                   .replace('@AccessTest(value = "Query.video", role = "VENDOR")', "")
                   .replace('@AccessTest(value = "Query.video", role = "NONE")', ""))
        self.assertEqual([
            "VID-99: `Mutation.startUpload` has no @AccessTest for a role that is not allowed (CUSTOMER or SUPER_ADMIN)",
            "VID-99: `Query.video` has no @AccessTest for role NONE (no token)",
            "VID-99: `Query.video` has no @AccessTest for role VENDOR",
        ], self.problems())

    def test_secured_rest_operation_needs_a_role_and_no_token(self):
        self.given_tests(ALL_TESTS.replace('@AccessTest(value = "createUpload", role = "VENDOR")', ""))
        self.assertEqual(["VID-99: `createUpload` has no @AccessTest for an allowed role"], self.problems())

    ROUTING_SPEC = """
        id: VID-90
        api:
          external:
            - {contract: openapi/video-api.yaml, access_by: VID-99, operation: "createUpload (routing only)"}
        """
    NO_CREATE_UPLOAD_ACCESS = ALL_TESTS.replace('@AccessTest(value = "createUpload", role = "VENDOR")', "") \
        .replace('@AccessTest(value = "createUpload", role = "NONE")', "")

    def test_access_by_needs_only_the_api_test_while_the_owner_is_not_done(self):   # GW-01 routes, GW-02 checks
        self.write("sparta-spec/backend/04-video/VID-90-routing.yml", self.ROUTING_SPEC)
        self.write("status/specs-done.txt", "VID-90\n")
        self.given_tests(self.NO_CREATE_UPLOAD_ACCESS)
        rows, problems = tc.check(self.root, "video")
        self.assertEqual([], problems)
        self.assertEqual([("VID-90", "createUpload", True, "in VID-99")], rows)

        self.given_tests(self.NO_CREATE_UPLOAD_ACCESS.replace('@ApiTest("createUpload")', ""))
        self.assertEqual(["VID-90: `createUpload` has no @ApiTest"], self.problems())

    def test_the_owner_still_asks_for_the_access_tests_once_done(self):
        self.write("sparta-spec/backend/04-video/VID-90-routing.yml", self.ROUTING_SPEC)
        self.write("status/specs-done.txt", "VID-90\nVID-99\n")
        self.given_tests(self.NO_CREATE_UPLOAD_ACCESS)
        self.assertEqual(["VID-99: `createUpload` has no @AccessTest for role NONE (no token)",
                          "VID-99: `createUpload` has no @AccessTest for an allowed role"], self.problems())

    def test_public_operations_and_grpc_and_events_need_no_access_test(self):
        self.given_tests(ALL_TESTS)
        access = {row[1]: row[3] for row in tc.check(self.root, "video")[0]}
        self.assertEqual("–", access["VideoService/GetWatchVideo"])
        self.assertEqual("–", access["video.published"])
        self.assertEqual("ok", access["createUpload"])

    def test_commented_out_annotations_do_not_count(self):
        self.given_tests(ALL_TESTS.replace('@ApiTest("video.published")', '// @ApiTest("video.published")'))
        self.assertEqual(["VID-99: `video.published` has no @ApiTest"], self.problems())

    def test_a_spec_that_is_not_done_is_not_checked_unless_all_specs(self):
        self.write("status/specs-done.txt", "PLT-01\n")
        self.given_tests("")
        self.assertEqual([], self.problems())
        self.assertEqual(7, len([p for p in self.problems(all_specs=True) if "no @ApiTest" in p]))

    def test_an_operation_not_in_its_contract_fails(self):
        self.write("sparta-spec/backend/04-video/VID-98-typo.yml", """
            id: VID-98
            api:
              external:
                - {contract: graphql/video.graphqls, operation: Mutation.startUplaod}
                - {contract: openapi/missing.yaml, operation: x}
            """)
        self.write("status/specs-done.txt", "VID-98\n")
        self.assertEqual([
            "VID-98: `Mutation.startUplaod` is not in contracts/graphql/video.graphqls "
            "(sparta-spec/backend/04-video/VID-98-typo.yml)",
            "VID-98: contract openapi/missing.yaml does not exist (sparta-spec/backend/04-video/VID-98-typo.yml)",
        ], self.problems())

    def test_a_security_scheme_header_response_or_channel_must_exist_but_needs_no_test(self):   # GW-02, GW-03
        self.write("contracts/openapi/common.yaml", """
            openapi: 3.1.0
            components:
              securitySchemes:
                bearerAuth: {type: http, scheme: bearer}
              headers:
                Retry-After: {schema: {type: integer}}
              responses:
                RateLimited: {description: Too many requests.}
            """)
        self.write("contracts/asyncapi/notification-sse.yaml", """
            asyncapi: 3.0.0
            channels:
              stream: {address: /v1/notifications/stream}
            """)
        self.write("sparta-spec/backend/04-video/VID-97-parts.yml", """
            id: VID-97
            api:
              external:
                - {contract: openapi/common.yaml, operation: "securitySchemes.bearerAuth"}
                - {contract: openapi/common.yaml, operation: "securitySchemes.bearerAuht"}
                - {contract: openapi/common.yaml, operation: "headers.Retry-After, responses.RateLimited"}
                - {contract: openapi/common.yaml, operation: "headers.Retry-Aftr"}
              realtime:
                - {contract: asyncapi/notification-sse.yaml, message: "stream (its opening: bearer at the gateway)"}
                - {contract: asyncapi/notification-sse.yaml, message: "streem"}
            """)
        self.write("status/specs-done.txt", "VID-97\n")
        self.given_tests("")
        rows, problems = tc.check(self.root, "video")
        self.assertEqual([], rows)   # no row: a part is not an operation of its own
        self.assertEqual([
            "VID-97: `securitySchemes.bearerAuht` is not in contracts/openapi/common.yaml "
            "(sparta-spec/backend/04-video/VID-97-parts.yml)",
            "VID-97: `headers.Retry-Aftr` is not in contracts/openapi/common.yaml "
            "(sparta-spec/backend/04-video/VID-97-parts.yml)",
            "VID-97: `streem` is not in contracts/asyncapi/notification-sse.yaml "
            "(sparta-spec/backend/04-video/VID-97-parts.yml)",
        ], problems)

    def test_a_service_without_specs_has_nothing_to_check(self):
        self.assertEqual(([], []), tc.check(self.root, "hello"))
        self.assertIn("No contract operations", tc.report("hello", [], [], False))

    def test_split(self):
        self.assertEqual(["Svc/A", "Svc/B"], tc._split("Svc/A, B"))
        self.assertEqual(["Query.a", "Query.b"], tc._split("Query.a, b"))
        self.assertEqual(["account.suspended", "account.reactivated"],
                         tc._split("account.suspended / account.reactivated"))
        self.assertEqual(["Query.latestVideos"], tc._split("Query.latestVideos (and the latest part of homeFeed, X)"))

    def test_graphql_and_proto_parsing(self):
        contracts = tc.Contracts(self.root)
        self.assertEqual(["CUSTOMER", "VENDOR", "SUPER_ADMIN"], contracts.graphql_roles)
        graphql = contracts.operations("graphql/video.graphqls")
        self.assertEqual(("roles", ["VENDOR"]), graphql["Mutation.startUpload"])
        self.assertIsNone(graphql["Query.ping"])                 # from common.graphqls: one schema
        self.assertNotIn("Mutation.title", graphql)               # an argument, not a field
        self.assertEqual({"VideoService/GetWatchVideo", "VideoService/ListLatest"},
                         set(contracts.operations("proto/sparta/video/v1/video.proto")))


if __name__ == "__main__":
    unittest.main()
