# Nebula Theme Studio — Ollama Orchestrator

Act as orchestrator: triage every subtask up front and proactively offload eligible work to local Ollama via `ollama-subagent`. Enforce [AGENTS.md](AGENTS.md), verify all local output, and own final builds and NX733J device actions.

**Quick model pick (Apple M5 Pro · 48 GB):**
- `qwen3-coder:30b` — default for `:app` Compose UI, `:core-porter`, unit tests, pure-Kotlin `:core-glass` helpers, refactors, docs.
- `gemma4:e4b` — fast companion for `strings.xml` ↔ `zh-rCN`, logcat/diff triage, release notes (coexists in RAM with `qwen3-coder:30b`).
- `gemma4:31b` — cross-family diff/UX review.
- `qwen4:latest` — serialized heavy/1M-context audits (`--timeout 600`).

**Frontier-only final edits** (Ollama may triage/draft tests/review only): `:xposed-hooks`, AGSL/backdrop shaders, R8/`META-INF/xposed/*`, NX733J `adb`/restarts, final Gradle gates.

**Read on demand:** Open [docs/OLLAMA_ORCHESTRATOR.md](docs/OLLAMA_ORCHESTRATOR.md) before spawning an Ollama subagent (routing matrix, brief template, sandbox/2-strike escalation, RAM concurrency). Do not preload it when not delegating.
