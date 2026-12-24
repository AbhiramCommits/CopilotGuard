# ADR 0001: Validate generated tests in an ephemeral Docker container

- Status: Accepted
- Date: 2026-09-16

## Context

The LLM generates unit and integration tests for the changed code. Model output is
probabilistic: generated tests can fail to compile, assert the wrong behavior, or be
nondeterministic. If unvalidated tests were merged or returned to callers, they would
silently erode trust in the pipeline and could be checked into real repositories.

We considered three validation strategies:

1. Static linting of the generated source only.
2. Trusting the model's own claim that tests pass.
3. Actually compiling and running the tests in an isolated environment.

## Decision

We run every generated test file in an ephemeral Docker container with the checked-out
repository:

- **COMPILE**: `javac` compiles the repository sources plus the generated test against
  the JUnit platform console launcher.
- **RUN**: the compiled tests are executed twice via the JUnit console launcher and the
  Surefire-style XML reports are parsed.
- Classification: `COMPILE_FAIL`, `TEST_FAIL`, `FLAKY` (differing result across the two
  runs), `VACUOUS` (passes, but asserts nothing or never runs a changed class) or `PASSING`.
- A test that does not compile goes back to the model once with the compiler output.

Only `PASSING` tests are returned as accepted output. Rejected tests are persisted with
their failure reason and surfaced to the caller. The container is sandboxed: no network,
read-only root filesystem, CPU/memory limits, and a wall-clock timeout that kills it.

## Consequences

- The pipeline can guarantee that a test compiles, passes, asserts something and runs the changed
  code. It cannot guarantee that the expected value is right: a test can lock in a bug.
- Every review pays the cost of container startup plus compile/run time (~2-10s).
- Validation requires Docker on the service host and a checkout of the target repo
  (cloned at the PR head SHA). For a raw diff the caller sends the changed files in `sourceFiles`;
  without them no test can be accepted.
- FLAKY classification catches nondeterministic tests before they reach developers.
