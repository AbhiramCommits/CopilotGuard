#!/usr/bin/env python3
"""Count what a run produced. `python quixbugs/summarize.py results/v2-test.jsonl` prints it."""
import json
import sys
from collections import Counter
from pathlib import Path

LINE_TOLERANCE = 2


def points_at_bug(comment, case):
    line = comment.get("line")
    return line is not None and any(abs(line - b) <= LINE_TOLERANCE for b in case["bug_lines"])


def summarize(rows, cases):
    done = [row for row in rows if not row["error"]]
    buggy = [row for row in done if row["version"] == "buggy"]
    fixed = [row for row in done if row["version"] == "fixed"]
    tests = [(row["version"], test) for row in done for test in row["tests"]]
    accepted = [(version, test) for version, test in tests if test["accepted"]]
    # Right means: passes on the fixed program.
    right = sum(
        version == "fixed" or test.get("other") == "pass" for version, test in accepted)
    failing = [(v, t) for v, t in tests if t["validationStatus"] == "TEST_FAIL"]

    def found_bug(row):
        return any(t["validationStatus"] == "TEST_FAIL" and t.get("other") == "pass"
                   for t in row["tests"])

    def commented_and_failing(row):
        return any(comment.get("changeHasFailingTest") for comment in row["comments"])

    return {
        "reviews": len(rows),
        "errors": len(rows) - len(done),
        "partial": sum(row["status"] == "PARTIAL" for row in done),
        "tests": len(tests),
        "status": dict(Counter(test["validationStatus"] for _, test in tests)),
        "accepted": len(accepted),
        "accepted_and_right": right,
        "accepted_but_locks_in_the_bug": len(accepted) - right,
        "failing_tests": len(failing),
        "buggy_programs": len(buggy),
        "buggy_with_a_failing_test_that_is_right": sum(map(found_bug, buggy)),
        "fixed_with_a_wrong_failing_test": sum(
            any(t["validationStatus"] == "TEST_FAIL" for t in row["tests"]) for row in fixed),
        "buggy_with_a_comment": sum(bool(row["comments"]) for row in buggy),
        "buggy_with_a_comment_near_the_bug": sum(
            any(points_at_bug(c, cases[row["case"]]) for c in row["comments"]) for row in buggy),
        "fixed_programs": len(fixed),
        "fixed_with_a_comment": sum(bool(row["comments"]) for row in fixed),
        "buggy_with_a_comment_and_a_failing_test": sum(map(commented_and_failing, buggy)),
        "fixed_with_a_comment_and_a_failing_test": sum(map(commented_and_failing, fixed)),
        "discarded_comments": sum(len(row["discarded"]) for row in done),
        "median_latency_ms": sorted(row["latency_ms"] for row in done)[len(done) // 2]
        if done else None,
    }


if __name__ == "__main__":
    all_cases = (Path(__file__).with_name("cases.jsonl")).read_text().splitlines()
    by_id = {case["id"]: case for case in map(json.loads, all_cases)}
    for file in sys.argv[1:]:
        run = [json.loads(line) for line in Path(file).read_text().splitlines()]
        print(file, json.dumps(summarize(run, by_id), indent=1))
