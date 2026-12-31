# Nebula Theme Studio — contributor guide

Xposed reshaper for NebulaAIOS (星云Studio). Baseline: Nubia NX733J, Android 16. Reads icon sources; no theme export; requires Vector/LSPosed.

## Read on demand

Do **not** preload or bulk-read `docs/*.md` at session start. Open only the file or row needed for the current task:

- Local Ollama delegation → [docs/OLLAMA_ORCHESTRATOR.md](docs/OLLAMA_ORCHESTRATOR.md) (summary in [GEMINI.md](GEMINI.md))
- Task status / pending checks → [docs/MERGE_PLAN.md](docs/MERGE_PLAN.md) (relevant row only)
- NX733J install / runtime debug → [docs/HANDOFF.md](docs/HANDOFF.md)
- SystemUI / launcher flicker → [docs/FLICKER_PLAYBOOK.md](docs/FLICKER_PLAYBOOK.md)
- Rendering / backdrops / host classes → [docs/LIQUID_GLASS_PORT.md](docs/LIQUID_GLASS_PORT.md), [docs/APK_STATIC_ANALYSIS.md](docs/APK_STATIC_ANALYSIS.md)
- `.zmtp` format / icon naming → [docs/NEBULA_THEME_FORMAT.md](docs/NEBULA_THEME_FORMAT.md)
- History / logs → [docs/seenbugs.md](docs/seenbugs.md), `docs/release-notes/`, `docs/log/`

## Module boundaries & invariants

- **Modules:** `:app` (Compose UI, previews, `SettingsStore`, `LayoutProvider`, Xposed metadata); `:core-porter` (parsers, `ZteSystemApps`, `IconSetWriter`); `:core-glass` (framework rendering, settings, icon composition); `:xposed-hooks` (host hooks, `NebulaModule`, libxposed API 102 shim).
- `:core-glass` and `:xposed-hooks`: no AndroidX, Compose, coroutines, APK Parser, `:core-porter`, or module `R.*` in host rendering.
- `:app` and `:core-porter`: no Xposed API/shim (`:app` may use libxposed service). Without Xposed, Studio must still install, launch, show inactive status, edit/backup settings, and import icons.
- **Hooks:** guard every callback with `try/catch (Throwable)`, log, and fall back to stock (RescueParty risk). Preserve cast drawable instances by identity. Check host layout/state writes before reapplying.
- **Release/R8:** keep minification and resource shrinking on; keep the `java_init.list` entry class and `dev.nebula.glass.hook.**`; adapt the entry list. Verify `META-INF/xposed/{java_init.list,module.prop,scope.list}` in the release APK.
- **Icons/net/privacy:** keep `IconSetWriter` (`files/iconsets/<id>/index.json` + PNGs, keyed by `package/activity`) in sync with read-only `LayoutProvider`; `ZteSystemApps` maps one source icon per assigned system app. `INTERNET` is only for tap-only `UpdateCheck`. Never unignore, stage, or commit personal captures, decompiled APKs, or signing keys.

## Workflow, verification & doc caps

- Start with `git status --short --branch` and `git log -n 5 --oneline`; preserve unrelated changes.
- JDK 21 + `./gradlew testDebugUnitTest assembleDebug` (`.\gradlew.bat` on Windows). Run targeted checks first; for release/packaging, also run `assembleRelease lintVitalRelease` and inspect the APK. SDK: app min 31/target 36/compile 37, libs 36. AGSL needs API 33+; keep stock fallback.
- Parallel agents use separate worktrees and disjoint paths; only one agent installs/restarts hosts on NX733J at a time. Integrate one worktree at a time and rerun the debug gate.
- Delegate eligible subtasks per [GEMINI.md](GEMINI.md); escalate after two failed attempts with exact evidence. Update `MERGE_PLAN.md` / `HANDOFF.md` when status or hook behavior changes. Keep scratch out of Git.
- **Markdown word caps (`wc -w`):** Tier 1 ≤ 500 w (startup rules, playbooks, release notes); Tier 2 ≤ 1,000 w (`README.md`, `MERGE_PLAN.md`, `HANDOFF.md`, `seenbugs.md`, `docs/log/*.md`); Tier 3 ≤ 2,000 w (deep references `LIQUID_GLASS_PORT.md`, `NEBULA_THEME_FORMAT.md`). Archive details to `docs/log/` instead of exceeding caps.
