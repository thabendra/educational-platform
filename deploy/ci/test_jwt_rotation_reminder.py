"""Tests of deploy/ci/jwt-rotation-reminder.py (ACC-01): when the monthly reminder asks for a key rotation.
Run: python3 -m unittest discover -s deploy/ci -p "test_*.py" """
import datetime
import importlib.util
import io
import os
import re
import unittest
from contextlib import redirect_stdout

_here = os.path.dirname(os.path.abspath(__file__))
_spec = importlib.util.spec_from_file_location("reminder", os.path.join(_here, "jwt-rotation-reminder.py"))
rem = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(rem)

HEADER = ["# JWT signing key rotations (ACC-01)", "", "| Date (UTC) | What | CURRENT kid |", "|---|---|---|"]
D = datetime.date


class ReminderTest(unittest.TestCase):

    def test_no_row_yet_is_not_due(self):
        self.assertEqual((False, "no rotation logged yet (no key set on AWS)"), rem.due(HEADER, D(2027, 6, 1)))
        self.assertEqual((False, "no rotation logged yet (no key set on AWS)"), rem.due([], D(2027, 6, 1)))

    def test_due_when_the_key_turns_90_days_before_the_next_monthly_run(self):
        log = HEADER + ["| 2027-01-01T10:00:00Z | init | 01a2b7c1-0000-7000-8000-000000000001 |"]
        self.assertEqual(False, rem.due(log, D(2027, 3, 1))[0])            # 59 days
        is_due, reason = rem.due(log, D(2027, 3, 2))                         # 60 days: past 90 before next run
        self.assertTrue(is_due)
        self.assertEqual("CURRENT key 01a2b7c1-0000-7000-8000-000000000001 is 60 days old (rotation every 90 days)",
                         reason)

    def test_the_newest_new_key_counts_steps_1_and_3_do_not(self):
        log = HEADER + ["| 2027-01-01T10:00:00Z | init | 0000000a-0000-7000-8000-000000000001 |",
                        "| 2027-03-20T10:00:00Z | step 2 | 0000000b-0000-7000-8000-000000000002 |",
                        "| 2027-04-01T10:00:00Z | step 1 | 0000000c-0000-7000-8000-000000000003 |",
                        "| 2027-04-02T10:00:00Z | emergency | 0000000d-0000-7000-8000-000000000004 |"]
        self.assertEqual((D(2027, 4, 2), "0000000d-0000-7000-8000-000000000004"), rem.last_new_key(log))

    def test_prints_github_outputs_and_a_missing_log_is_no_row(self):
        out = io.StringIO()
        with redirect_stdout(out):
            self.assertEqual(0, rem.main([os.path.join(_here, "no-such-log.md"), "--today", "2027-06-01"]))
        self.assertEqual("due=false\nreason=no rotation logged yet (no key set on AWS)\n", out.getvalue())

    def test_the_log_in_the_repository_parses(self):
        path = os.path.join(_here, "..", "..", "docs", "ops", "jwt-rotation-log.md")
        with open(path, encoding="utf-8") as f:
            lines = f.read().splitlines()
        rows = [line for line in lines if line.startswith("| 2")]
        self.assertEqual(len(rows), len([line for line in rows if rem.ROW.match(line)]), "a row the reminder can't read")

    def test_rotation_days_is_account_jwt_key_rotation_days(self):
        with open(os.path.join(_here, "..", "..", "contracts", "config", "config-catalogue.yaml"), encoding="utf-8") as f:
            text = f.read()
        account = re.search(r"^  account:\n(.*?)(?=^  \S|\Z)", text, re.M | re.S).group(1)
        days = re.search(r"^    jwt\.key-rotation-days:\n(?:      .*\n)*?      default: (\d+)", account, re.M).group(1)
        self.assertEqual(int(days), rem.ROTATION_DAYS)


if __name__ == "__main__":
    unittest.main()
