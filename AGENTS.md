# Repository Guidelines

## Project Structure & Module Organization

Flink Agentic Streams is a mixed Java and Python project with aligned module concepts across both languages. The core modules are `api/`, `plan/`, and `runtime/`; preserve the `runtime -> plan -> api` dependency direction in both Java and Python, with no reverse dependencies. `integrations/` contains ecosystem integrations. `e2e-test/` and `python/flink_agentic_streams/e2e_tests/` contain end-to-end tests, including cross-language suites. Java code follows `src/main/java` and `src/test/java`; Python code lives under `python/flink_agentic_streams/`.

## Build, Test, and Development Commands

Use repository scripts as entry points, and read the script source or help output before choosing flags, Flink versions, or environment variables.

- `./tools/build.sh`: builds Java artifacts, distribution JARs, Python dependencies, and the wheel.
- `./tools/ut.sh`: runs Java, Python, and end-to-end test suites.
- `./tools/lint.sh`: formats or checks Python with Ruff and Java with Spotless.
- `./tools/check-license.sh`: verifies or fixes Apache license headers.

## Coding Style & Naming Conventions

Consult [API.md](API.md) for compatibility-managed interface scope and
[API stability guidelines](contribution-guides/api-stability-guidelines.md) for declaration
syntax and classification inheritance when adding or changing APIs.

Java targets Java 11 and is formatted by Spotless using google-java-format AOSP style. Use package paths under `org.apache.flink.agenticstreams.*`, `UpperCamelCase` classes, and test classes ending in `Test`. Python requires 3.10 through 3.12, uses Ruff with an 88-character line length, Google-style docstrings, absolute imports, and `snake_case` for modules, functions, and test files. Public API changes must keep Java, Python, and YAML APIs semantically aligned.

## Testing Guidelines

Java tests use JUnit 5 with AssertJ and Mockito. Python tests use pytest; integration tests are marked with `integration` and can require external services such as Ollama, OpenAI, Chroma, or mem0. Before Python-facing tests, including cross-language suites, export `PYTHONPATH=$(python3 -c 'import sysconfig; print(sysconfig.get_paths()["purelib"])')` or the equivalent path from the active Python environment. Prefer focused tests near the changed module, then run `./tools/ut.sh` or the relevant narrowed variant before opening a PR.

- If verification may be using stale generated, built, or installed artifacts, rebuild with `./tools/build.sh` or document an equivalent targeted rebuild before attributing the failure to source changes.

## Commit & Pull Request Guidelines

Use concise subjects with bracketed components, matching existing history, such as `[python] Admit bytes in memory values` or `[api][java] Add event constants`. For nontrivial behavior changes, open or link a GitHub issue before the PR. PR titles should include relevant components like `[api]`, `[runtime]`, `[java]`, `[python]`, or `[hotfix]`; describe the change, test evidence, and any compatibility impact. Answer the PR template's generative-AI question, and when such tooling was used, include a `Generated-by: <tool name and version> (<model name and version>)` line, for example `Generated-by: Claude Code 2.1.226 (Claude Opus 4.6)`, in the commit message so it reaches Git history. Repeat the same line in the PR description for reviewer visibility, per the [ASF generative tooling guidance](https://www.apache.org/legal/generative-tooling.html).

## How to Contribute

Start from `.github/CONTRIBUTING.md` for general contribution guidance, covering bug reports, feature proposals, code contribution, and design discussions. Before opening a pull request whose implementation is largely AI-assisted, also read `contribution-guides/ai-assisted-pr.md`. It defines the Implementation Description such a change owes its reviewer: runtime flow, key decisions, interaction decisions, behavioral contracts, failure behavior, compatibility impact, and a contracts-to-tests table, folded into the sections of `.github/PULL_REQUEST_TEMPLATE.md`. It does not apply to a change whose diff is already prose, such as documentation, comments, or site content.

## Development and Code Review

Before implementing changes or reviewing a PR, read `code_review.md`. Apply its relevant design, API, documentation, compatibility, and testing guidance during development, and consult the linked change-type guides as needed.

Before assessing security issues or changing tool execution, permissions, or trust boundaries, read [SECURITY.md](SECURITY.md) and the Security & Threat Model linked from it.

For GitHub PR reviews, read existing unresolved human review threads and include relevant already-raised issues in the local review conclusion, marked as human-raised. Apply the review passes for runtime call paths, Java/Python parity, cross-language bridges, root-cause removal, and targeted verification.
