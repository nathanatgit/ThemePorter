# Ollama Orchestrator Playbook

On-demand playbook for delegating Nebula Theme Studio subtasks to local Ollama models via `~/.gemini/config/skills/ollama-subagent/SKILL.md`. Enforce all [AGENTS.md](../AGENTS.md) invariants, verify every local output, and keep final builds and NX733J device actions on the frontier orchestrator.

## Local Model Tiers (Apple M5 Pro · 48 GB)

- **`qwen3-coder:30b`** (18 GB, 256K ctx, `qwen3moe`, Q4_K_M, non-thinking) — **Default coder.** Fast MoE for `:app` Compose UI, `:core-porter`, JUnit tests, pure-Kotlin `:core-glass` math/curves, refactors, docs.
- **`gemma4:e4b`** (9.5 GB, 128K ctx, `gemma4`, nvfp4, thinking + multimodal) — **Fast companion.** Coexists in RAM with `qwen3-coder:30b` (~27.5 GB). Best for logcat/stacktrace/diff triage, `strings.xml` ↔ `zh-rCN`, release notes, short summaries.
- **`gemma4:31b`** (19 GB, 256K ctx, `gemma4`, nvfp4, thinking + vision) — **Independent reviewer.** Cross-family second-opinion diff/UX/docs review and visual checks without the 35 GB swap cost.
- **`qwen4:latest`** (35 GB, 1M ctx, `qwen4_moe`, nvfp4, thinking default `high`) — **Heavy/long-context.** Large multi-file audits, huge logcats, or decompiled host dumps (`--timeout 600`; serialize).
- Skip `gemma4:e2b` (superseded by `gemma4:e4b`) and `nomic-embed-text:latest` (embeddings only).

## Routing Matrix

**Delegate to Ollama:**
- `:app` Compose UI (`ui/*.kt`, `ui/liquid/*.kt`, `Previews.kt`, `SettingsStore.kt`, ViewModels) → `qwen3-coder:30b` (no Xposed API/shim).
- `:core-porter` (`AppFilterParser`, `MtzParser`, `ZmtpSource`, `IconPackSource`, `ZteSystemApps`, `IconSetWriter`, `Bitmaps`) → `qwen3-coder:30b` (sync with `LayoutProvider`).
- Unit tests (`*/src/test`) and pure-Kotlin `:core-glass` helpers (`GlyphMath`, `GrayscaleCurve`, `IconCurve`, `SmoothCorners`, `StudioPaletteSync`) → `qwen3-coder:30b`.
- `values/strings.xml` ↔ `values-zh-rCN/strings.xml`, release notes, logcat/diff summaries → `gemma4:e4b`.
- Pre-merge independent diff review → `gemma4:31b` (`qwen4:latest` for >100K/multi-file audits).

**Frontier-only final edits** (Ollama may assist with triage, test drafts, or review only):
- `:xposed-hooks` SystemUI/Launcher/Keyguard/IME hooks (RescueParty, classloader/identity, flicker risks).
- `:core-glass` AGSL shaders, `RenderEffect`, backdrop-capture pipelines (`BackdropCapture`, `CompositeBackdrop`, `GlassLensRenderer`, `TextSdf`).
- R8/ProGuard keep rules and `META-INF/xposed/*` release packaging gates.
- Live NX733J `adb` installs, host restarts, and final Gradle verification gates.

## Delegation Protocol (`ollama-subagent`)

1. Spawn `invoke_subagent` with `TypeName: "self"`, `Model: "Gemini Helium (Medium)"` (`Low` for relay, `High` for edit+test), 2–5 word `Role`.
2. Brief must include: exact model tag; exact context files to read and pack (Ollama has no tool/filesystem access); relevant `AGENTS.md` invariants; return-only vs apply+verify with targeted `./gradlew` checks; temp prompt cleanup.
3. Assemble prompt files inside the sandbox. Set `BypassSandbox: true` **only** for `ask_ollama.py` or `ollama list` (`127.0.0.1:11434`).
4. Never blindly overwrite files with unverified output. Review diffs against `AGENTS.md` boundaries and run targeted Gradle checks. After **two failed local attempts** on one subtask, escalate to the frontier orchestrator with exact errors and diffs.

## Memory & Concurrency (48 GB)

- Parallel calls OK for the **same** model tag, or `qwen3-coder:30b` + `gemma4:e4b`.
- **Serialize** `qwen4:latest` and `gemma4:31b`; never pair `qwen4:latest` with another large model or `assembleRelease`.
- If unreachable or missing tag, run `ollama list` once (`BypassSandbox: true`), fall back cleanly, and report instead of looping.
