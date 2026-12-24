#!/usr/bin/env python3
"""Turn a checkout of QuixBugs into quixbugs/cases.jsonl.

    git clone https://github.com/jkoppel/QuixBugs
    python quixbugs/build.py QuixBugs

Each case is one program in two versions that differ only in the bug. The package name and the
comments are replaced, because "correct_java_programs" would give the answer away. The task text
comes from the Python version of the program and is the same for both.
"""
import argparse
import difflib
import json
import re
from pathlib import Path

COMMENT = re.compile(r'"(?:\\.|[^"\\\n])*"|\'(?:\\.|[^\'\\\n])+\'|//[^\n]*|/\*.*?\*/', re.S)
HELPERS = ("Node", "WeightedEdge")
# Every fourth program is for development. The rest was not looked at before the final run.
DEV_EVERY = 4


def clean(source, description):
    source = COMMENT.sub(lambda m: "" if m[0].startswith("/") else m[0], source)
    source = re.sub(r"\bpackage\s+\w+\s*;", "", source)
    source = re.sub(r"\b(?:correct_)?java_programs\.", "", source)
    lines = [line.rstrip() for line in source.splitlines() if line.strip()]
    imports = [
        line for line in lines
        if line.startswith("import") and line[7:].rstrip(";") not in HELPERS
    ]
    body = [line for line in lines if not line.startswith("import")]
    doc = [f" * {line.replace('*/', '* /')}".rstrip() for line in description]
    if doc:
        doc = ["/**", *doc, " */"]
    return "\n".join(["package com.example;", "", *imports, "", *doc, *body]) + "\n"


def describe(python_file):
    if not python_file.exists():
        return []
    match = re.search(r'"""(.*?)"""', python_file.read_text(encoding="utf-8"), re.S)
    return [line.rstrip() for line in match[1].strip().splitlines()] if match else []


def bug_lines(buggy, fixed):
    """Lines of the buggy file that the fix changes, or the line where it inserts something."""
    lines = set()
    matcher = difflib.SequenceMatcher(None, buggy.splitlines(), fixed.splitlines(), False)
    for tag, start, end, _, _ in matcher.get_opcodes():
        if tag != "equal":
            lines.update(range(start + 1, max(end, start + 1) + 1))
    return sorted(lines)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("checkout", type=Path)
    args = parser.parse_args()
    root = args.checkout
    helpers = {
        name: clean((root / f"java_programs/{name}.java").read_text(), []) for name in HELPERS
    }
    cases = []
    for fixed_file in sorted((root / "correct_java_programs").glob("*.java")):
        name = fixed_file.stem
        if name in HELPERS:
            continue
        description = describe(root / f"python_programs/{name.lower()}.py")
        buggy = clean((root / f"java_programs/{name}.java").read_text(), description)
        fixed = clean(fixed_file.read_text(), description)
        cases.append({
            "id": name.lower(),
            "split": "dev" if len(cases) % DEV_EVERY == 0 else "test",
            "path": f"src/main/java/com/example/{name}.java",
            "buggy": buggy,
            "fixed": fixed,
            "bug_lines": bug_lines(buggy, fixed),
            "helpers": {
                f"src/main/java/com/example/{helper}.java": source
                for helper, source in helpers.items()
                if re.search(rf"\b{helper}\b", buggy + fixed)
            },
        })
    out = Path(__file__).with_name("cases.jsonl")
    out.write_text("".join(json.dumps(case) + "\n" for case in cases), encoding="utf-8")
    print(f"{len(cases)} cases, {sum(c['split'] == 'dev' for c in cases)} for development -> {out}")


if __name__ == "__main__":
    main()
