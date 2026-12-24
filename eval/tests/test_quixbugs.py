import json
from pathlib import Path

from quixbugs.build import bug_lines, clean
from quixbugs.summarize import summarize

CASES = [
    json.loads(line)
    for line in (Path(__file__).parent.parent / "quixbugs/cases.jsonl").read_text().splitlines()
]


def test_cases_do_not_give_the_answer_away():
    assert len(CASES) == 40
    assert sum(case["split"] == "test" for case in CASES) == 30
    for case in CASES:
        assert case["buggy"] != case["fixed"]
        assert case["bug_lines"]
        for text in (case["buggy"], case["fixed"]):
            assert text.startswith("package com.example;")
            assert "java_programs" not in text
            assert "bug" not in text.lower()


def test_clean_keeps_strings_and_drops_comments():
    source = 'package java_programs;\n// note\nclass A { String s = "a//b"; /* x */ }\n'
    assert clean(source, []) == 'package com.example;\n\n\nclass A { String s = "a//b";  }\n'


def test_bug_lines_include_the_line_of_a_missing_statement():
    assert bug_lines("a\nx\nc", "a\nb\nc") == [2]
    assert bug_lines("a\nc", "a\nb\nc") == [2]


def row(version, status, other, accepted=False, comments=()):
    return {
        "case": "p", "version": version, "status": "SUCCEEDED", "error": None, "latency_ms": 10,
        "tests": [{"validationStatus": status, "accepted": accepted, "other": other}],
        "comments": list(comments), "discarded": [],
    }


def test_summary_tells_right_tests_from_tests_that_lock_in_the_bug():
    rows = [
        row("buggy", "PASSING", "fail", accepted=True),  # passes only with the bug
        row("buggy", "TEST_FAIL", "pass", comments=[
            {"line": 5, "changeHasFailingTest": True}]),  # finds the bug
        row("buggy", "TEST_FAIL", "fail"),  # wrong either way
        row("fixed", "PASSING", "fail", accepted=True),
        row("fixed", "TEST_FAIL", "fail", comments=[{"line": 90}]),
    ]
    result = summarize(rows, {"p": {"bug_lines": [4]}})
    assert result["accepted_and_right"] == 1
    assert result["accepted_but_locks_in_the_bug"] == 1
    assert result["buggy_with_a_failing_test_that_is_right"] == 1
    assert result["fixed_with_a_wrong_failing_test"] == 1
    assert result["buggy_with_a_comment_near_the_bug"] == 1
    assert result["buggy_with_a_comment_and_a_failing_test"] == 1
    assert result["fixed_with_a_comment"] == 1
    assert result["fixed_with_a_comment_and_a_failing_test"] == 0
