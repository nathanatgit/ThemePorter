# Nebula Theme Studio — contributor guide

Nebula Theme Studio (星云Studio) reshapes NebulaAIOS with Xposed. Baseline: Nubia NX733J, Android 16. Studio reads icon sources; it does not export themes or apply changes without Vector/LSPosed.

## Read only what you need

Open the references below only when they are relevant to the task.

| Task | Reference |
| --- | --- |
| Assigned work, current status, or pending verification | [Task tracker](docs/MERGE_PLAN.md) — read only the relevant row |
| Installing or debugging hooks on NX733J | [Device handoff](docs/HANDOFF.md) |
| SystemUI or launcher flicker | [Flicker playbook](docs/FLICKER_PLAYBOOK.md) |
| Rendering, backdrop sources, or host classes | [Glass port notes](docs/LIQUID_GLASS_PORT.md), [APK analysis](docs/APK_STATIC_ANALYSIS.md) |
| `.zmtp` parsing and icon naming | [Theme format](docs/NEBULA_THEME_FORMAT.md) |
| Previous reports or releases | [Resolved bugs](docs/seenbugs.md), [Release notes](docs/release-notes/) |

## Module boundaries and invariants

| Module | Owns |
| --- | --- |
| `:app` | Compose settings hub, previews, `SettingsStore`, `LayoutProvider`, Xposed metadata |
| `:core-porter` | Icon source parsers, `ZteSystemApps` aliases, `IconSetWriter` |
| `:core-glass` | Android Framework rendering, shared settings and icon composition |
| `:xposed-hooks` | Host hooks, `NebulaModule`, libxposed API 102 shim |

- `:core-glass` and `:xposed-hooks` must not depend on AndroidX, Compose, coroutines, APK Parser, or `:core-porter`. Never use module `R.*` in host rendering; the classloader and assets belong to the host.
- `:app` and `:core-porter` must not import the Xposed API or hook shim. `:app` may use the libxposed service. With Xposed unavailable, Studio must still install, launch, show inactive status, edit and back up settings, and import icons.
- Guard every hook callback with `try/catch (Throwable)` (or an existing equivalent guard), log failures, and fall back to stock behavior. Repeated SystemUI crashes can trigger RescueParty. Where the host casts a drawable to a concrete type, preserve the instance and intercept its draw by identity. Check for host layout/state writes before adding reapplication logic.
- Keep release minification and resource shrinking on. R8 must keep the entry class named in `java_init.list` and `dev.nebula.glass.hook.**`, and adapt the entry list. Verify `java_init.list`, `module.prop`, and `scope.list` under `META-INF/xposed/` in the release APK.
- `IconSetWriter` writes `files/iconsets/<id>/index.json` and PNGs, keyed by exact `package/activity`; `LayoutProvider` serves the launcher read-only. Keep reader and writer in sync. `ZteSystemApps` maps stock stems and aliases to one source icon per assigned system app.
- `INTERNET` is for the tap-only GitHub release check in `UpdateCheck`. No other network use, analytics, or background requests. Never unignore, stage, or commit personal captures, decompiled APKs, or signing keys.

## Workflow and verification

- Start with `git status --short --branch` and `git log -n 5 --oneline`. Verify the worktree before editing and preserve unrelated changes.
- Use JDK 21 and the Gradle wrapper: `./gradlew testDebugUnitTest assembleDebug` (`.\gradlew.bat` in PowerShell). Run targeted checks first. For release or packaging changes, also run `assembleRelease lintVitalRelease` and inspect the APK. App SDK levels: min 31, target 36, compile 37; libraries compile against 36. AGSL needs API 33+; keep the stock fallback.
- Use separate worktrees and disjoint paths for parallel agents. Only one agent may install or restart hosts on NX733J at a time. Integrate one worktree at a time and rerun the debug gate.
- Match reasoning depth to the task. Use a high-reasoning agent for host hooks, shaders, R8, or architectural gates; escalate with exact evidence after two failed attempts.
- Record the branch, status, and actual verification results in the relevant tracker row. Update the device handoff if runtime hook behavior changes. Keep scratch files out of Git.
