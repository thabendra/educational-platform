"""Tests of api-conventions.py (CON-04 AC-10). Run: python3 -m unittest discover -s deploy/ci -p "test_*.py" """
import importlib.util
import io
import os
import tempfile
import textwrap
import unittest
from contextlib import redirect_stderr, redirect_stdout

HERE = os.path.dirname(os.path.abspath(__file__))
CONTRACTS = os.path.join(HERE, "..", "..", "contracts")
_spec = importlib.util.spec_from_file_location("api_conventions", os.path.join(HERE, "api-conventions.py"))
ac = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(ac)

GOOD_OPENAPI = """
openapi: 3.1.0
paths:
  /v1/uploads:
    post:
      parameters:
        - $ref: './common.yaml#/components/parameters/IdempotencyKey'
      responses:
        "201":
          content:
            application/json:
              schema: {$ref: '#/components/schemas/Upload'}
  /v1/uploads/{uploadId}/part-urls:
    get:
      parameters:
        - {name: uploadId, in: path, required: true, schema: {type: string}}
        - {name: first, in: query, schema: {type: integer, maximum: 50}}
        - {name: Idempotency-Key, in: header, schema: {type: string}}
      responses:
        "200": {description: ok}
components:
  schemas:
    Upload:
      type: object
      properties:
        uploadId: {type: string}
        state: {type: string, enum: [UPLOADING, PAUSED]}
        contentType: {type: string, enum: [video/mp4]}
        pausedAt: {type: [string, "null"], format: date-time, example: "2026-11-22T10:15:30.123Z"}
        retryAfterSec: {type: integer}
        sizeBytes: {type: integer}
"""

GOOD_GRAPHQL = '''
"A time, e.g. 2026-11-22T04:30:00.000Z."
scalar DateTime
scalar UUID
directive @cost(weight: Int! = 1, multipliers: [String!]) on FIELD_DEFINITION
type PageInfo { endCursor: String hasNextPage: Boolean! }
type Video { id: UUID! createdAt: DateTime! durationSec: Int sizeBytes: Int }
type VideoEdge { cursor: String! node: Video! }
type VideoConnection { edges: [VideoEdge!]! pageInfo: PageInfo! }
enum VideoState { DRAFT PUBLISHED }
type Query {
  "Newest first."
  videos(first: Int = 12, after: String): VideoConnection! @cost(weight: 1, multipliers: ["first"])
  older(before: String, last: Int = 50): VideoConnection!
  admin(page: Int = 1, pageSize: Int = 20): [Video!]!
}
input CreatePlaylistInput { idempotencyKey: UUID! name: String! }
type Mutation { createPlaylist(input: CreatePlaylistInput!): Video! }
'''

GOOD_PROTO = """
syntax = "proto3";
package sparta.test.v1;
import "google/protobuf/timestamp.proto";
enum State { STATE_UNSPECIFIED = 0; DRAFT = 1; }
message CreateThingRequest {
  string idempotency_key = 1;
  string display_name = 2;
  int32 duration_sec = 3;
  google.protobuf.Timestamp created_at = 4;
  map<string, string> labels = 5;
  oneof kind { string a = 6; int64 size_bytes = 7; }
  message Inner { int32 first = 1; }
}
service ThingService {
  rpc CreateThing(CreateThingRequest) returns (CreateThingRequest);
}
"""


class ApiConventionsTest(unittest.TestCase):

    def lint(self, openapi=GOOD_OPENAPI, graphql=GOOD_GRAPHQL, proto=GOOD_PROTO, exceptions=None):
        with tempfile.TemporaryDirectory() as root:
            for rel, text in (("openapi/test-api.yaml", openapi), ("graphql/test.graphqls", graphql),
                              ("proto/sparta/test/v1/test.proto", proto)):
                path = os.path.join(root, rel)
                os.makedirs(os.path.dirname(path), exist_ok=True)
                with open(path, "w", encoding="utf-8") as f:
                    f.write(textwrap.dedent(text))
            return ac.lint(root, exceptions or {})

    def assertFinds(self, findings, *parts):
        self.assertTrue(any(all(p in line for p in parts) for line in findings), f"{parts} not in {findings}")

    def test_good_contracts_have_no_finding(self):
        self.assertEqual(self.lint(), [])

    def test_todays_contracts_pass(self):
        self.assertEqual(ac.lint(CONTRACTS), [])

    # names
    def test_snake_case_json_field(self):
        self.assertFinds(self.lint(openapi=GOOD_OPENAPI.replace("uploadId: {type", "upload_id: {type")),
                         "[names]", "upload_id")

    def test_lower_case_enum_value(self):
        self.assertFinds(self.lint(openapi=GOOD_OPENAPI.replace("PAUSED]", "Paused]")), "[names]", "Paused")
        self.assertFinds(self.lint(graphql=GOOD_GRAPHQL.replace("DRAFT PUBLISHED", "Draft PUBLISHED")),
                         "[names]", "VideoState.Draft")
        self.assertFinds(self.lint(proto=GOOD_PROTO.replace("DRAFT = 1", "Draft = 1")), "[names]", "State.Draft")

    def test_graphql_field_and_argument_names(self):
        self.assertFinds(self.lint(graphql=GOOD_GRAPHQL.replace("createdAt:", "created_at:")),
                         "[names]", "Video.created_at")
        self.assertFinds(self.lint(graphql=GOOD_GRAPHQL.replace("pageSize: Int = 20", "page_size: Int = 20")),
                         "[names]", "admin(page_size)")

    def test_proto_field_names(self):
        self.assertFinds(self.lint(proto=GOOD_PROTO.replace("display_name", "displayName")),
                         "[names]", "displayName")

    # paths
    def test_paths(self):
        self.assertFinds(self.lint(openapi=GOOD_OPENAPI.replace("/v1/uploads:", "/uploads:")), "[paths]", "/v1/")
        self.assertFinds(self.lint(openapi=GOOD_OPENAPI.replace("/part-urls", "/partUrls")), "[paths]", "partUrls")
        self.assertFinds(self.lint(openapi=GOOD_OPENAPI.replace("/v1/uploads/{uploadId}", "/v1/upload/{uploadId}")),
                         "[paths]", "plural")
        self.assertFinds(self.lint(openapi=GOOD_OPENAPI.replace("{uploadId}", "{upload_id}")), "[paths]", "camelCase")

    # times
    def test_a_time_is_typed_as_a_time(self):
        self.assertFinds(self.lint(openapi=GOOD_OPENAPI.replace("format: date-time, ", "")), "[times]", "pausedAt")
        self.assertFinds(self.lint(graphql=GOOD_GRAPHQL.replace("createdAt: DateTime!", "createdAt: String!")),
                         "[times]", "Video.createdAt")
        self.assertFinds(self.lint(proto=GOOD_PROTO.replace("google.protobuf.Timestamp created_at",
                                                            "string created_at")), "[times]", "created_at")

    def test_written_times_have_milliseconds_and_z(self):
        self.assertFinds(self.lint(openapi=GOOD_OPENAPI.replace("10:15:30.123Z", "10:15:30Z")), "[times]",
                         "10:15:30Z")
        self.assertFinds(self.lint(graphql=GOOD_GRAPHQL.replace("04:30:00.000Z", "04:30:00+01:00")), "[times]")

    def test_durations_and_sizes(self):
        self.assertFinds(self.lint(openapi=GOOD_OPENAPI.replace("retryAfterSec", "retryAfterMs")), "[times]",
                         "retryAfterMs")
        self.assertFinds(self.lint(openapi=GOOD_OPENAPI.replace("sizeBytes: {type: integer}",
                                                                "sizeBytes: {type: string}")), "[times]", "sizeBytes")
        self.assertFinds(self.lint(graphql=GOOD_GRAPHQL.replace("sizeBytes: Int", "sizeMb: Int")), "[times]",
                         "sizeMb")
        self.assertFinds(self.lint(proto=GOOD_PROTO.replace("duration_sec", "duration_seconds")), "[times]",
                         "duration_seconds")

    # paging
    def test_paging_words(self):
        self.assertFinds(self.lint(openapi=GOOD_OPENAPI.replace("name: first,", "name: limit,")), "[paging]", "limit")
        self.assertFinds(self.lint(graphql=GOOD_GRAPHQL.replace("after: String)", "offset: Int)")), "[paging]",
                         "offset")
        self.assertFinds(self.lint(proto=GOOD_PROTO.replace("int32 first = 1", "int32 limit = 1")), "[paging]",
                         "Inner.limit")

    def test_paging_limits(self):
        self.assertFinds(self.lint(openapi=GOOD_OPENAPI.replace("maximum: 50", "maximum: 51")), "[paging]", "first")
        self.assertFinds(self.lint(graphql=GOOD_GRAPHQL.replace("first: Int = 12", "first: Int = 51")), "[paging]",
                         "videos")
        self.assertFinds(self.lint(graphql=GOOD_GRAPHQL.replace("pageSize: Int = 20", "pageSize: Int = 101")),
                         "[paging]", "admin")

    def test_cursor_and_size_go_together(self):
        self.assertFinds(self.lint(graphql=GOOD_GRAPHQL.replace("first: Int = 12, after", "after")), "[paging]",
                         "after goes with first")
        self.assertFinds(self.lint(graphql=GOOD_GRAPHQL.replace("page: Int = 1, pageSize: Int = 20", "page: Int")),
                         "[paging]", "page goes with pageSize")

    def test_a_connection_has_page_info(self):
        self.assertFinds(self.lint(graphql=GOOD_GRAPHQL.replace("pageInfo: PageInfo! }", "total: Int }")),
                         "[paging]", "VideoConnection")

    # creates
    def test_a_rest_create_needs_the_idempotency_key(self):
        bad = GOOD_OPENAPI.replace("        - $ref: './common.yaml#/components/parameters/IdempotencyKey'\n", "")
        self.assertFinds(self.lint(openapi=bad), "[creates]", "POST /v1/uploads")

    def test_a_graphql_create_needs_idempotency_key_uuid(self):
        self.assertFinds(self.lint(graphql=GOOD_GRAPHQL.replace("idempotencyKey: UUID! ", "")), "[creates]",
                         "createPlaylist")
        self.assertFinds(self.lint(graphql=GOOD_GRAPHQL.replace("idempotencyKey: UUID!", "idempotencyKey: String")),
                         "[creates]", "UUID!")

    def test_a_grpc_create_needs_idempotency_key(self):
        self.assertFinds(self.lint(proto=GOOD_PROTO.replace("string idempotency_key = 1;", "")), "[creates]",
                         "CreateThing")

    # exceptions
    def test_an_exception_hides_its_finding(self):
        bad = GOOD_OPENAPI.replace("        - $ref: './common.yaml#/components/parameters/IdempotencyKey'\n", "")
        self.assertEqual(self.lint(openapi=bad, exceptions={("creates", "openapi POST /v1/uploads"): "a reason"}), [])

    def test_an_exception_that_matches_nothing_is_a_finding(self):
        self.assertFinds(self.lint(exceptions={("paging", "proto Gone.limit"): "a reason"}), "matches nothing")

    def test_main_exits_1_and_lists_the_findings(self):
        with tempfile.TemporaryDirectory() as root:
            os.makedirs(os.path.join(root, "openapi"))
            with open(os.path.join(root, "openapi", "a.yaml"), "w", encoding="utf-8") as f:
                f.write("paths:\n  /v1/Things: {}\n")
            out, err = io.StringIO(), io.StringIO()
            with redirect_stdout(out), redirect_stderr(err):
                status = ac.main(["--contracts", root])
        self.assertEqual(status, 1)
        self.assertIn("Things", out.getvalue())


if __name__ == "__main__":
    unittest.main()
