#!/usr/bin/env python3
"""Review every QuixBugs program twice, with its bug and without, through the running service.

    python quixbugs/run.py --setup v2 --split test

The change under review adds the program as a new file. Afterwards every test the service returned
runs against the *other* version of the program, in Docker without a network. That shows what
"passes" alone cannot: whether a test is right, and whether it can find the bug.
"""
import argparse
import json
import subprocess
import tempfile
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

from summarize import summarize

import sys

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
from harness.service_client import ServiceClient  # noqa: E402

HERE = Path(__file__).resolve().parent
SETUPS = {
    # name: (test prompt, review prompt, send the source files)
    "v1-diff-only": ("generate_tests:v1", "review_diff:v1", False),
    "v1": ("generate_tests:v1", "review_diff:v1", True),
    "v1-few-shot": ("generate_tests_few_shot:v1", "review_diff_few_shot:v1", True),
    "v1-rubric": ("generate_tests_cot:v1", "review_diff_cot:v1", True),
    "v2": ("generate_tests:v2", "review_diff:v2", True),
}
IMAGE = "eclipse-temurin:21-jdk"
CONVENTIONS = 'naming:\n  testClassNamePattern: ".*Test$"\nbannedApis: []\nmaxMethodLength: 100\n'
# Compile the program with one test, then run that test. Prints "<job> <exit code>".
CHECK = r"""
job=$1; out=/tmp/$job; mkdir -p $out
timeout 60 javac -nowarn -d $out -cp /junit.jar $(find /jobs/$job -name '*.java') 2>/dev/null \
  || { echo "$job compile"; exit 0; }
timeout -k 2 30 java -Xmx256m -jar /junit.jar execute --class-path $out \
  --select-class "$(cat /jobs/$job/class)" --disable-banner >/dev/null 2>&1
echo "$job $?"
"""


def as_new_file(path, source):
    lines = source.splitlines()
    return "\n".join([
        f"diff --git a/{path} b/{path}", "new file mode 100644", "--- /dev/null", f"+++ b/{path}",
        f"@@ -0,0 +1,{len(lines)} @@", *("+" + line for line in lines),
    ]) + "\n"


def junit_jar():
    found = sorted(Path.home().glob(
        ".m2/repository/org/junit/platform/junit-platform-console-standalone/*/*[0-9].jar"))
    if not found:
        raise SystemExit("run `mvn package` in service/ first: the JUnit console jar is missing")
    return found[-1]


def run_against_other_version(rows, cases):
    """Fill test["other"] with pass, fail or compile for each returned test."""
    jobs = {}
    with tempfile.TemporaryDirectory(dir=Path.home()) as folder:
        for r, row in enumerate(rows):
            case = cases[row["case"]]
            other = "fixed" if row["version"] == "buggy" else "buggy"
            for t, test in enumerate(row["tests"]):
                if not test["content"]:
                    continue
                job = Path(folder) / f"{r}-{t}"
                job.mkdir()
                name = Path(test["filePath"]).stem
                package = "com.example." if "package com.example;" in test["content"] else ""
                (job / "class").write_text(package + name)
                (job / f"{name}.java").write_text(test["content"])
                for path, source in {case["path"]: case[other], **case["helpers"]}.items():
                    (job / Path(path).name).write_text(source)
                jobs[job.name] = test
        if not jobs:
            return
        output = subprocess.run(
            ["docker", "run", "--rm", "-i", "--network", "none", "--read-only", "--tmpfs",
             "/tmp:exec", "--memory", "2g", "--cpus", "4", "-v", f"{folder}:/jobs:ro", "-v",
             f"{junit_jar()}:/junit.jar:ro", IMAGE, "sh", "-c",
             'ls /jobs | xargs -P 4 -I{} sh -c "$0" sh {}', CHECK],
            capture_output=True, text=True, check=True).stdout
        for line in output.splitlines():
            job, result = line.split()
            jobs[job]["other"] = {"0": "pass", "compile": "compile"}.get(result, "fail")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base-url", default="http://localhost:8080")
    parser.add_argument("--setup", choices=SETUPS, nargs="+", default=["v2"])
    parser.add_argument("--split", choices=["dev", "test", "all"], default="dev")
    parser.add_argument("--workers", type=int, default=3)
    parser.add_argument("--out", type=Path, default=HERE / "results")
    args = parser.parse_args()
    cases = [json.loads(line) for line in (HERE / "cases.jsonl").read_text().splitlines()]
    cases = {c["id"]: c for c in cases if args.split in ("all", c["split"])}
    client = ServiceClient(args.base_url, timeout=900)
    args.out.mkdir(parents=True, exist_ok=True)

    for setup in args.setup:
        test_prompt, review_prompt, with_sources = SETUPS[setup]

        def review(job, with_sources=with_sources, prompts=(test_prompt, review_prompt)):
            case, version = job
            sources = {case["path"]: case[version], **case["helpers"]} if with_sources else {}
            response, latency = client.create_review(
                as_new_file(case["path"], case[version]), CONVENTIONS, *prompts, sources)
            return {
                "case": case["id"], "split": case["split"], "version": version,
                "status": response.get("status"), "problems": response.get("degradations", []),
                "error": response.get("error") or response.get("detail"),
                "latency_ms": latency and round(latency),
                "tokens_in": response.get("tokenInput", 0),
                "tokens_out": response.get("tokenOutput", 0),
                "tests": response.get("generatedTests") or [],
                "comments": [c for c in response.get("comments") or []
                             if c["category"] != "CONVENTIONS"],
                "discarded": response.get("discardedComments") or [],
            }

        jobs = [(case, version) for case in cases.values() for version in ("buggy", "fixed")]
        with ThreadPoolExecutor(args.workers) as pool:
            rows = list(pool.map(review, jobs))
        run_against_other_version(rows, cases)
        path = args.out / f"{setup}-{args.split}.jsonl"
        path.write_text("".join(json.dumps(row) + "\n" for row in rows), encoding="utf-8")
        print(setup, json.dumps(summarize(rows, cases), indent=1), flush=True)


if __name__ == "__main__":
    main()
