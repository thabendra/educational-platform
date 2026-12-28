#!/usr/bin/env python3
"""Is Account's signing key due for rotation? (ACC-01, §8.5: every account.jwt.key-rotation-days, 90.)

  python3 deploy/ci/jwt-rotation-reminder.py docs/ops/jwt-rotation-log.md [--today YYYY-MM-DD]

Reads the rotation log that scripts/ops/rotate-jwt-key.sh aws writes (a row per init, step 2 and emergency: each
starts a new CURRENT key) and prints due=true|false and reason=... for $GITHUB_OUTPUT. The reminder runs monthly
(.github/workflows/jwt-rotation-reminder.yml), so a key is due when it turns 90 days old before the next run: older
than 90 - 31 days. No row yet means no key set on AWS yet: nothing is due.
"""
import argparse
import datetime
import re
import sys

ROTATION_DAYS = 90      # account.jwt.key-rotation-days (deploy/ci/test_jwt_rotation_reminder.py checks it)
MONTH_DAYS = 31         # the longest gap between two monthly runs
ROW = re.compile(r"^\|\s*(\d{4}-\d{2}-\d{2})T[^|]*\|\s*(init|step 2|emergency)\s*\|\s*([0-9a-f-]+)\s*\|")


def last_new_key(lines):
    """(date, kid) of the newest row that started a CURRENT key, or None."""
    rows = [(datetime.date.fromisoformat(m.group(1)), m.group(3)) for m in map(ROW.match, lines) if m]
    return max(rows) if rows else None


def due(lines, today):
    last = last_new_key(lines)
    if last is None:
        return False, "no rotation logged yet (no key set on AWS)"
    age = (today - last[0]).days
    if age > ROTATION_DAYS - MONTH_DAYS:
        return True, f"CURRENT key {last[1]} is {age} days old (rotation every {ROTATION_DAYS} days)"
    return False, f"CURRENT key {last[1]} is {age} days old"


def main(argv):
    parser = argparse.ArgumentParser()
    parser.add_argument("log")
    parser.add_argument("--today", type=datetime.date.fromisoformat, default=datetime.date.today())
    args = parser.parse_args(argv)
    try:
        with open(args.log, encoding="utf-8") as f:
            lines = f.read().splitlines()
    except FileNotFoundError:
        lines = []
    is_due, reason = due(lines, args.today)
    print(f"due={'true' if is_due else 'false'}")
    print(f"reason={reason}")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
