# Resume bullets

Each claim is backed by a file in this repository. The model was Qwen2.5-Coder 7B, not a Claude model.

1. **Built a Java 21 / Spring Boot service that checks AI-generated JUnit tests in a Docker sandbox**, accepting only tests that
   compile, pass twice, assert something and run the changed code. On 30 held-out bugs from the public QuixBugs set, 60 of 61
   accepted tests were right (`eval/quixbugs/results/summary.json`).

2. **Measured the reviewer against programs with known bugs and fixes**, which showed that sending the changed files with the diff
   raised accepted tests from 1 to 16 over 60 reviews with the same prompt, and that the model's review comments are unreliable: 4 of 30 described the real bug
   (`eval/quixbugs/results/`).

3. **Load-tested the full pipeline with a real model**: p95 26.4 s with 5 users, and no failed reviews when 20% of model calls were
   refused (`perf/results/`).

4. **110 Java tests with 93.7% line coverage**, including Testcontainers and WireMock, with a 75% gate in CI
   (`docs/coverage-report.md`).

Do not use the earlier claim that recall rose from 0.50 to 1.00 across prompts. Those numbers were written by hand in the stub.
