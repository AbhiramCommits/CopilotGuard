# CopilotGuard

A Java service that reviews a code change with a language model and does not take the model's word for it. Every generated
test is compiled and run in a locked-down Docker container before it is accepted. Secrets are removed before the code is sent,
and every prompt and answer is kept for audit.

**Measured on:** Qwen2.5-Coder 7B in vLLM on an NVIDIA A40; service and Docker on an 8-core MacBook.

## Results

The test set is [QuixBugs](https://github.com/jkoppel/QuixBugs): small Java programs, each with one real bug and its fix. 10 programs
were used for development. The other 30 were run once per setup, buggy and fixed. A test is *right* if it passes on the fixed program.

| Setup | Tests | Did not compile | Accepted | Accepted and right | Bugs shown by a failing test | False alarms on fixed programs |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Diff only, old prompt | 78 | 72 | 1 | 1 | 0 of 29 | 1 of 29 |
| Changed files, old prompt | 83 | 44 | 16 | 16 | 7 of 30 | 8 of 30 |
| Changed files, few-shot prompt | 70 | 38 | 12 | 12 | 7 of 30 | 6 of 30 |
| Changed files, rubric prompt | 72 | 46 | 13 | 12 | 10 of 30 | 3 of 30 |
| Changed files, new prompt (default) | 61 | 21 | 19 | 19 | 8 of 30 | 6 of 30 |

- **The gate works.** It accepted 61 of 364 tests, and 60 of those were right. The wrong one expects the next palindrome
  after 999 to be 10001, as the buggy program does. The answer is 1001.
- **The model needs the changed files, not only the diff.** Without them there is nothing to compile against. The old gate would
  also have accepted 4 tests that never check the changed code.
- **Failing tests are returned, but never accepted,** because some of them show a bug. The prompts are too close to rank on 30 programs.
- **Review comments are not reliable with this model.** It commented on 30 of 30 buggy programs and on 30 of 30 correct ones.
  Only 4 buggy programs got a comment that describes the real bug ([verdicts](eval/quixbugs/results/v2-test-comment-review.json)).
  The service cannot check a comment, so each one waits for a person.

### Under load

Five users at once for 3 minutes, all sending the same change:

| Model API | Reviews | Failed | Median | p95 |
| --- | ---: | ---: | ---: | ---: |
| Healthy | 40 | 0 | 25.4 s | 26.4 s |
| Refuses 20% of calls (429) | 40 | 0 | 25.1 s | 26.6 s |

The model takes about 20 of the 25 seconds. Retries hid the refused calls. With the rate limit set to 10, a burst of 30 requests let 10 through.

## What was checked and what was not

| Checked | Not checked |
| --- | --- |
| The full service with a real open model | The real Anthropic API: I had no key. A bridge translates its format for vLLM and refuses what the API documentation says is refused |
| Generated tests against known bugs | Large changes, and code that needs libraries: the container has only the JDK and JUnit |
| 110 Java tests, 93.7% line coverage | The Azure and OpenShift deployments, and the self-review workflow |

## Run it

You need Docker and an Anthropic API key. The service container gets the Docker socket, so read [SECURITY.md](SECURITY.md) first.

```sh
cp .env.example .env            # set ANTHROPIC_API_KEY
docker compose up --build
```

Send a diff together with the changed files:

```sh
F=src/main/java/com/example/Report.java
jq -n --arg diff "$(git diff HEAD~1 -- $F)" --arg path $F --rawfile text $F \
  '{diff: $diff, sourceFiles: {($path): $text}}' |
  curl -sS localhost:8080/api/v1/reviews -H 'Content-Type: application/json' -d @- | jq
```

Or send `{"owner": ..., "repo": ..., "prNumber": ...}` for a GitHub pull request. The API is described at `/swagger-ui`, and
[CONTRIBUTING.md](CONTRIBUTING.md) explains the tests and how to repeat the measurements.

## How it works

1. **Redact.** Keys, tokens, card numbers and similar text are replaced. A serious secret stops the review.
2. **Ask.** The model gets the change and the changed files, and answers through a tool call with a fixed schema.
3. **Test.** Each test is compiled and run twice without network. To be accepted it must pass both times, assert something and
   run a changed class. A test that does not compile goes back to the model once.
4. **Check comments.** Comments on files outside the change are dropped.
5. **Record.** Verdicts go to PostgreSQL, redacted prompts and answers to MongoDB. Nothing is ever merged.

Design decisions are in [`docs/adr/`](docs/adr/).

## Limitations

- 30 short, single-file programs is a small and easy test. The model may also have seen these public bugs in training.
- An accepted test can still expect the wrong value, so a person has to read it.

## What I learned

- **A stub only confirms what you wrote into it.** My earlier recall figures, 0.50 to 1.00, came from answers written by hand in the stub.
- **Code that never met the real API did not work.** The default model had been retired, the tool schema was invalid, and current
  models refuse a forced tool call. Every test passed anyway.
- **"Compiles and passes" is a weak check.** Pasted diffs were compiled in an empty folder, so only a test that checks nothing could pass.
- **Read the comments, not only the counts.** 10 buggy programs had a comment near the right line, but only 4 had one that was right.
- **Load finds other bugs.** Six reviews at once exposed a YAML object shared between threads and an unhandled half-finished answer.
  They cost 2 reviews in the first setup and are fixed.
