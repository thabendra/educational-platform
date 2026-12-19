"""Tests of asyncapi-breaking.py (PLT-09). Run: python3 -m unittest discover -s deploy/ci -p "test_*.py" """
import importlib.util
import os
import shutil
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
_spec = importlib.util.spec_from_file_location("asyncapi_breaking", os.path.join(HERE, "asyncapi-breaking.py"))
ab = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(ab)
REAL = os.path.join(HERE, "..", "..", "contracts", "asyncapi")

# The shape of contracts/asyncapi/events.yaml: an Envelope by $ref, then the message's own object (allOf).
BASE = """
asyncapi: 3.0.0
components:
  schemas:
    Envelope:
      type: object
      required: [eventId, type, schemaVersion]
      properties:
        eventId: {type: string, format: uuid}
        type: {type: string}
        schemaVersion: {type: integer}
  messages:
    account_created:
      name: account.created
      payload:
        allOf:
          - $ref: '#/components/schemas/Envelope'
          - type: object
            properties:
              type: {const: account.created}
              schemaVersion: {const: 1}
              payload:
                type: object
                required: [userId, role]
                properties:
                  userId: {type: string, format: uuid}
                  role: {type: string, enum: [CUSTOMER, VENDOR]}
                  bio: {type: string}
                  tags: {type: array, items: {type: object, required: [name], properties: {name: {type: string}}}}
    account_renamed:
      name: account.renamed
      payload: {type: object, properties: {name: {type: string}}}
"""


class AsyncApiBreakingTest(unittest.TestCase):

    def setUp(self):
        self.tmp = tempfile.mkdtemp()
        self.base, self.head = os.path.join(self.tmp, "base"), os.path.join(self.tmp, "head")
        os.makedirs(self.base)
        os.makedirs(self.head)
        self.write(self.base, BASE)

    def tearDown(self):
        shutil.rmtree(self.tmp)

    @staticmethod
    def write(folder, text, name="events.yaml"):
        with open(os.path.join(folder, name), "w", encoding="utf-8") as out:
            out.write(text)

    def breaking(self, head_text):
        self.write(self.head, head_text)
        return [change for _, message, changes, _ in ab.compare(self.base, self.head) for change in
                (f"{message}: {c}" for c in changes)]

    def test_envelope_ref_and_all_of_are_read(self):
        found = ab.messages(os.path.join(self.base, "events.yaml"))["account.created"]
        self.assertTrue(found["eventId"]["required"])
        self.assertEqual("uuid", found["payload.userId"]["format"])
        self.assertEqual(1, found["schemaVersion"]["const"])
        self.assertFalse(found["payload.bio"]["required"])
        self.assertTrue(found["payload.userId"]["required"])          # its own required list, inside optional payload
        self.assertTrue(found["payload.tags[].name"]["required"])     # promised in every item of the list

    def test_unchanged_is_not_breaking(self):
        self.assertEqual([], self.breaking(BASE))

    def test_a_removed_message_is_breaking(self):
        head = BASE[:BASE.index("    account_renamed:")]
        self.assertEqual(["account.renamed: message removed"], self.breaking(head))

    def test_a_removed_payload_field_is_breaking(self):
        self.assertEqual(["account.created: field `payload.bio` removed"],
                         self.breaking(BASE.replace("                  bio: {type: string}\n", "")))

    def test_a_changed_type_or_const_is_breaking(self):
        head = BASE.replace("userId: {type: string, format: uuid}", "userId: {type: integer}") \
            .replace("schemaVersion: {const: 1}", "schemaVersion: {const: 2}")
        self.assertEqual([
            "account.created: field `payload.userId`: type 'string' → 'integer'",
            "account.created: field `payload.userId`: format 'uuid' → None",
            "account.created: field `schemaVersion`: const 1 → 2",
        ], self.breaking(head))

    def test_required_changes_are_breaking_both_ways(self):
        head = BASE.replace("required: [userId, role]", "required: [userId, bio]")
        self.assertEqual(["account.created: field `payload.bio` became required",
                          "account.created: field `payload.role` is no longer required"], self.breaking(head))

    def test_a_new_required_field_is_breaking_and_a_new_optional_one_is_not(self):
        head = BASE.replace("required: [userId, role]", "required: [userId, role, plan]") \
            .replace("                  bio: {type: string}\n",
                     "                  bio: {type: string}\n                  plan: {type: string}\n"
                     "                  locale: {type: string}\n")
        self.assertEqual(["account.created: new field `payload.plan` is required"], self.breaking(head))
        notes = [n for _, _, _, ns in ab.compare(self.base, self.head) for n in ns]
        self.assertIn("new optional field `payload.locale`", notes)

    def test_a_removed_enum_value_is_breaking_and_a_new_one_is_not(self):
        self.assertEqual(["account.created: field `payload.role`: enum value(s) removed: VENDOR"],
                         self.breaking(BASE.replace("enum: [CUSTOMER, VENDOR]", "enum: [CUSTOMER, ADMIN]")))

    def test_a_removed_file_is_breaking(self):
        self.write(self.base, BASE, "chat.yaml")
        self.assertEqual(["(whole file): file removed"], self.breaking(BASE))

    def test_main_exit_code_and_summary(self):
        self.write(self.head, BASE.replace("                  bio: {type: string}\n", ""))
        summary = os.path.join(self.tmp, "summary.md")
        self.assertEqual(1, ab.main(["--base", self.base, "--head", self.head, "--summary", summary]))
        with open(summary, encoding="utf-8") as text:
            self.assertIn("| events.yaml | `account.created` | field `payload.bio` removed | – |", text.read())

    def test_the_real_contracts_against_themselves(self):
        self.assertEqual([], ab.compare(REAL, REAL))
        found = ab.messages(os.path.join(REAL, "events.yaml"))
        self.assertGreaterEqual(len(found), 30)
        self.assertTrue(all(len(f) > 3 for f in found.values()), "every event has the envelope and a payload")


if __name__ == "__main__":
    unittest.main()
