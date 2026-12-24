# Contributing

## Prerequisites

- Java 21 (Temurin) and Maven 3.9+
- Docker (for Testcontainers integration tests and the validation gate)
- Python 3.12 for the evaluation harness
- `git` for workspace checkout in the validation gate

## Building and testing the service

```sh
cd service
mvn spotless:apply     # format the code (AOSP style, enforced in CI)
mvn verify             # unit + integration tests, Spotless check, JaCoCo 75% line gate
```

`mvn verify` runs Testcontainers-based tests (PostgreSQL 16, MongoDB 7, WireMock for the
Anthropic API) and the validation gate, which executes generated tests inside a real
Docker container. No API key is required.

## Python evaluation harness

```sh
cd eval
python3.12 -m venv .venv
.venv/bin/pip install -e ".[dev]" ruff
.venv/bin/ruff check .    # lint
.venv/bin/pytest -q       # scoring tests on recorded responses, no API key needed
```

### Measure with a real model

`quixbugs/run.py` sends programs with known bugs to a running service and runs every generated test against the buggy and the fixed
version. It needs Docker. With an Anthropic key, start the service as usual. To use an open model in vLLM, put the bridge in between:

```sh
vllm serve Qwen/Qwen2.5-Coder-7B-Instruct --port 8000 --max-model-len 16384
.venv/bin/python anthropic_bridge.py --upstream http://127.0.0.1:8000 --port 8099
# start the service with ANTHROPIC_BASE_URL=http://127.0.0.1:8099 and RATE_LIMIT_CAPACITY=100000, then:
.venv/bin/python quixbugs/run.py --setup v2 --split test
k6 run --vus 5 --duration 180s ../perf/k6-review.js
```

Use `--split dev` while you change prompts, and keep the test split for the final run. `--fail-rate 0.2` makes the bridge refuse a fifth of the calls.

`mock_anthropic.py` is a stub for checking the plumbing without a model (`python3 mock_anthropic.py 8099`, then `run_eval.py`). Its answers are
written by hand, so its scores say nothing about a model.

## Pull request checklist

- [ ] `mvn spotless:apply` and `mvn verify` pass in `service/`.
- [ ] `ruff check .` and `pytest` pass in `eval/`.
- [ ] New endpoints are covered by MockMvc contract tests in `ApiContractTest`.
- [ ] Changes to the LLM client have WireMock tests (no API key).
- [ ] Changes to the prompt library update `prompts/prompts.yaml` (id, version, purpose,
      changelog) and are reflected in `eval/prompts/`.
- [ ] Anything that could merge or commit AI output goes through the validation gate;
      there is intentionally no code path that does otherwise.

## Governance rules (non-negotiable)

- Unvalidated AI output is never returned as accepted and never merged.
- Blocker-class secrets in a diff abort the run unless `allowRedactedSend=true`.
- Every prompt and response is persisted (redacted) in the audit store.
- Human verdicts (`ACCEPT`/`REJECT`) drive the override metrics; they are the only way
  a review comment is ever dismissed.

## Architecture decisions

See `docs/adr/` for the record of significant decisions.
