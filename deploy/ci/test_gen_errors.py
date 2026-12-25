"""Unit tests of deploy/ci/gen-errors.py (CON-03 AC-1, AC-3): python -m unittest deploy/ci/test_gen_errors.py"""
import contextlib
import importlib.util
import io
import os
import shutil
import tempfile
import unittest
import unittest.mock

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
_spec = importlib.util.spec_from_file_location("gen_errors", os.path.join(ROOT, "deploy", "ci", "gen-errors.py"))
gen = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(gen)

OK = (400, "INVALID_ARGUMENT", "Check this field.", "NO", "")


def problems(codes, uses=None, aliases=None):
    """The problems of these rows; every code is used somewhere unless uses says otherwise."""
    return gen.problems(codes, uses if uses is not None else {c: {"REST GET /x"} for c in codes}, aliases or {})


class Rows(unittest.TestCase):

    def test_good_rows_have_no_problems(self):
        self.assertEqual([], problems({"FIELD_INVALID": OK, "NOT_FOUND": (404, "NOT_FOUND", "Gone.", "NO", "")}))

    def test_a_used_code_without_a_row_fails_naming_where_it_is_used(self):
        found = problems({}, {"USERNAME_TAKEN": {"GraphQL signUp"}})
        self.assertEqual(1, len(found))
        self.assertIn("USERNAME_TAKEN is used (GraphQL signUp) but has no row", found[0])

    def test_a_row_used_nowhere_fails_unless_it_is_retired(self):
        self.assertIn("OLD_CODE is used nowhere", problems({"OLD_CODE": OK}, {})[0])
        retired = (400, "INVALID_ARGUMENT", "Old.", "NO", "retired 2026-12-25 (VID-04 dropped it)")
        self.assertEqual([], problems({"OLD_CODE": retired}, {}))

    def test_unknown_http_grpc_or_retry_values_fail(self):
        found = problems({"X": (418, "TEAPOT", "Hm.", "MAYBE", "")})
        self.assertEqual(3, len(found))
        self.assertTrue(any("http 418" in p for p in found))
        self.assertTrue(any("grpc TEAPOT" in p for p in found))
        self.assertTrue(any("retry MAYBE" in p for p in found))

    def test_a_code_is_upper_snake_case(self):
        self.assertIn("UPPER_SNAKE_CASE", problems({"notFound": OK})[0])


class Messages(unittest.TestCase):   # AC-3

    def test_a_message_is_at_most_120_characters(self):
        self.assertEqual([], problems({"X": (400, "INVALID_ARGUMENT", "a" * 120, "NO", "")}))
        found = problems({"X": (400, "INVALID_ARGUMENT", "a" * 121, "NO", "")})
        self.assertEqual(["X: the message has 121 characters, at most 120"], found)

    def test_a_message_has_no_internal_words(self):
        for text in ["Database error.", "NullPointer exception.", "SQL failed.", "The gRPC call broke.", "It was null."]:
            with self.subTest(text=text):
                found = problems({"X": (500, "INTERNAL", text, "LATER", "")})
                self.assertEqual(1, len(found))
                self.assertIn("internal word", found[0])

    def test_a_word_containing_an_internal_word_is_fine(self):   # whole words only
        self.assertEqual([], problems({"X": (400, "INVALID_ARGUMENT", "Annulled by the sqlite-free stacks.", "NO", "")}))

    def test_a_placeholder_must_be_a_details_key_named_in_the_notes(self):
        named = (429, "RESOURCE_EXHAUSTED", "Try again in {retryAfterSec} seconds.", "LATER", "details.retryAfterSec")
        self.assertEqual([], problems({"RATE_LIMITED": named}))
        unnamed = (429, "RESOURCE_EXHAUSTED", "Try again in {retryAfterSec} seconds.", "LATER", "Retry-After header")
        self.assertIn("placeholder {retryAfterSec} is not a details key", problems({"RATE_LIMITED": unnamed})[0])

    def test_ids_never_go_in_a_message_except_the_request_id_of_internal_error(self):
        found = problems({"X": (409, "ALREADY_EXISTS", "Already public as {doubtId}.", "NO", "details.doubtId")})
        self.assertIn("ids never go in messages", found[0])
        internal = (500, "INTERNAL", "Something went wrong. Quote {requestId}.", "LATER", "")
        self.assertEqual([], problems({"INTERNAL_ERROR": internal}))

    def test_an_empty_message_fails(self):
        self.assertIn("the message is empty", problems({"X": (400, "INVALID_ARGUMENT", " ", "NO", "")})[0])


class SameMeaning(unittest.TestCase):

    TWINS = {"VIDEO_NOT_AVAILABLE": (404, "NOT_FOUND", "This video isn't available.", "NO", ""),
             "VIDEO_UNAVAILABLE": (404, "NOT_FOUND", "This video isn't available.", "NO", "")}

    def test_two_codes_with_the_same_message_http_and_grpc_fail(self):
        found = problems(self.TWINS)
        self.assertEqual(1, len(found))
        self.assertIn("VIDEO_UNAVAILABLE means the same as VIDEO_NOT_AVAILABLE", found[0])

    def test_an_alias_with_a_reason_allows_them(self):
        aliases = {"VIDEO_UNAVAILABLE": ("VIDEO_NOT_AVAILABLE", "the old app reads it")}
        self.assertEqual([], problems(self.TWINS, aliases=aliases))

    def test_the_same_message_with_another_status_is_another_meaning(self):
        rows = dict(self.TWINS)
        rows["VIDEO_UNAVAILABLE"] = (409, "FAILED_PRECONDITION", "This video isn't available.", "NO", "")
        self.assertEqual([], problems(rows))

    def test_a_stale_or_unexplained_alias_fails(self):
        rows = {"A": OK, "B": (409, "ABORTED", "Other.", "NO", "")}
        self.assertIn("no longer mean the same", problems(rows, aliases={"B": ("A", "why")})[0])
        self.assertIn("both codes must exist", problems({"A": OK}, aliases={"B": ("A", "why")})[0])
        twins = {"A": OK, "B": OK}
        self.assertTrue(any("needs a reason" in p for p in problems(twins, aliases={"B": ("A", " ")})))

    def test_the_real_aliases_still_hold(self):
        for code, (other, why) in gen.ALIASES.items():
            with self.subTest(code=code):
                self.assertEqual(gen.meaning(gen.E[code]), gen.meaning(gen.E[other]))
                self.assertTrue(why.strip())


class Uses(unittest.TestCase):

    def setUp(self):
        self.dir = tempfile.mkdtemp()
        os.makedirs(os.path.join(self.dir, "openapi"))
        os.makedirs(os.path.join(self.dir, "graphql"))
        os.makedirs(os.path.join(self.dir, "asyncapi"))
        self.write("openapi/account.yaml", """
paths:
  /v1/auth/login:
    post:
      x-error-codes:
        "401": [INVALID_CREDENTIALS]
        "429": [ACCOUNT_LOCKED, RATE_LIMITED]
""")
        self.write("graphql/schema.graphqls", 'type Mutation {\n  signUp(input: SignUpInput!): SignUpResult!\n'
                   '    @errors(codes: ["USERNAME_TAKEN", "FIELD_INVALID"])\n}\n')
        self.write("asyncapi/chat-websocket.yaml", " ".join(gen.WEBSOCKET_CODES))

    def tearDown(self):
        shutil.rmtree(self.dir)

    def write(self, name, text):
        with io.open(os.path.join(self.dir, name), "w", encoding="utf-8") as f:
            f.write(text)

    def test_codes_are_found_in_rest_graphql_sockets_streams_and_the_platform(self):
        uses = gen.collect_uses(self.dir)
        self.assertEqual({"REST POST /v1/auth/login", "WebSocket", "SSE"}, uses["RATE_LIMITED"])
        self.assertEqual({"GraphQL signUp"}, uses["USERNAME_TAKEN"])
        self.assertEqual({"REST POST /v1/auth/login"}, uses["INVALID_CREDENTIALS"])
        self.assertIn("all REST (PLT-01)", uses["METHOD_NOT_ALLOWED"])

    def test_a_socket_code_missing_from_its_contract_is_a_problem(self):
        self.write("asyncapi/chat-websocket.yaml", "AUTH_REQUIRED only")
        uses = gen.collect_uses(self.dir)
        found = gen.problems({c: OK for c in uses}, uses, {})
        self.assertTrue(any("READ_ONLY: WebSocket (missing from chat-websocket.yaml)" in p for p in found))


class ContractsCopy(unittest.TestCase):
    """A copy of the real contracts folder to change, and gen-errors.py --check on it. No tests of its own."""

    def setUp(self):
        self.dir = tempfile.mkdtemp()
        self.contracts = os.path.join(self.dir, "contracts")
        shutil.copytree(os.path.join(ROOT, "contracts"), self.contracts)

    def tearDown(self):
        shutil.rmtree(self.dir)

    def check(self):
        err = io.StringIO()
        with contextlib.redirect_stderr(err), contextlib.redirect_stdout(io.StringIO()):
            status = gen.main(["--check", "--contracts", self.contracts])
        return status, err.getvalue()


class Check(ContractsCopy):   # AC-1

    def test_todays_contracts_pass_and_the_committed_catalogue_is_up_to_date(self):
        self.assertEqual((0, ""), self.check())

    def test_a_hand_edited_catalogue_fails(self):
        path = os.path.join(self.contracts, "errors", "error-catalogue.yaml")
        text = gen.read(path).replace("Your account is suspended.", "Suspended!", 1)
        with io.open(path, "w", encoding="utf-8", newline="\n") as f:
            f.write(text)

        status, err = self.check()

        self.assertEqual(1, status)
        self.assertIn("is not what deploy/ci/gen-errors.py makes", err)

    def test_a_code_used_in_a_contract_without_a_row_fails(self):
        path = os.path.join(self.contracts, "openapi", "extra.yaml")
        with io.open(path, "w", encoding="utf-8") as f:
            f.write('paths:\n  /v1/x:\n    get:\n      x-error-codes:\n        "409": [BRAND_NEW_CODE]\n')

        status, err = self.check()

        self.assertEqual(1, status)
        self.assertIn("BRAND_NEW_CODE is used (REST GET /v1/x) but has no row", err)


_bspec = importlib.util.spec_from_file_location(
    "error_catalogue_breaking", os.path.join(ROOT, "deploy", "ci", "error-catalogue-breaking.py"))
breaking = importlib.util.module_from_spec(_bspec)
_bspec.loader.exec_module(breaking)


class RemovingACode(ContractsCopy):   # AC-2: a pull request that removes USERNAME_TAKEN, on the real contracts

    CODE = "USERNAME_TAKEN"

    def setUp(self):
        super().setUp()
        self.main_catalogue = os.path.join(ROOT, "contracts", "errors", "error-catalogue.yaml")   # what main has

    def edit(self, name, old, new):
        path = os.path.join(self.contracts, name)
        text = gen.read(path)
        self.assertIn(old, text)
        with io.open(path, "w", encoding="utf-8", newline="") as f:
            f.write(text.replace(old, new))

    def stop_using_it_in_the_contracts(self):
        self.edit("graphql/account.graphqls", '@errors(codes: ["FIELD_INVALID", "USERNAME_TAKEN"])',
                  '@errors(codes: ["FIELD_INVALID"])')
        self.edit("openapi/account-api.yaml", '"409": [EMAIL_ALREADY_REGISTERED, USERNAME_TAKEN]',
                  '"409": [EMAIL_ALREADY_REGISTERED]')
        self.edit("openapi/account-api.yaml", '        "409": [USERNAME_TAKEN]\n', "")

    def regenerate(self):
        with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
            return gen.main(["--contracts", self.contracts])

    def breaking_check(self):
        summary = os.path.join(self.dir, "summary.md")
        with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
            status = breaking.main(["--base", self.main_catalogue, "--summary", summary,
                                    "--head", os.path.join(self.contracts, "errors", "error-catalogue.yaml")])
        return status, gen.read(summary)

    def test_deleting_only_the_row_fails_the_rules_check(self):
        rows = {c: r for c, r in gen.E.items() if c != self.CODE}
        with unittest.mock.patch.dict(gen.E, rows, clear=True):
            status, err = self.check()

        self.assertEqual(1, status)
        self.assertIn("USERNAME_TAKEN is used (GraphQL updateProfile, REST POST /v1/signups", err)

    def test_deleting_it_everywhere_passes_the_rules_but_the_breaking_check_fails(self):
        self.stop_using_it_in_the_contracts()
        rows = {c: r for c, r in gen.E.items() if c != self.CODE}
        with unittest.mock.patch.dict(gen.E, rows, clear=True):
            self.assertEqual(0, self.regenerate())
            self.assertEqual((0, ""), self.check())   # nothing uses it, nothing misses it

        status, summary = self.breaking_check()

        self.assertEqual(1, status)   # only this check stands between the pull request and main
        self.assertIn("`USERNAME_TAKEN`", summary)

    def test_retiring_it_instead_passes_both(self):
        self.stop_using_it_in_the_contracts()
        http, grpc, msg, retry, notes = gen.E[self.CODE]
        retired = (http, grpc, msg, retry, (notes + "; " if notes else "") + "retired 2026-12-25 (no longer used)")
        with unittest.mock.patch.dict(gen.E, {self.CODE: retired}):
            self.assertEqual(0, self.regenerate())
            self.assertEqual((0, ""), self.check())

        self.assertEqual(0, self.breaking_check()[0])   # old clients still find the code


if __name__ == "__main__":
    unittest.main()
