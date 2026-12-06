# Claude Code Instructions — Nebula Theme Studio

@AGENTS.md
@docs/MERGE_PLAN.md

Follow every rule, invariant, and verification gate in `AGENTS.md` and `docs/MERGE_PLAN.md`. The notes below apply specifically to Claude Code sessions in this repository:

## 1. Model & Thinking Selection inside Claude Code
- **Use Opus 4.6 with Extended Thinking** for:
  - Xposed hooks against decompiled host code (`LauncherIcons`, `IconEditor`, `LockArrange`, `SystemUiPanels`, `KeyguardText`)
  - AGSL/Canvas optics (`IconComposer`, `GlassText`, `LensGlass`, `GlassLensRenderer`)
  - NX733J flicker/crash debugging (`docs/FLICKER_PLAYBOOK.md`), R8/Xposed classloader issues
  - Any problem where 2 previous attempts failed
- **Use Sonnet 4.6** (default workhorse) for:
  - Jetpack Compose + Material 3 settings hub (`StudioTheme`, `HomeScreen`, `IconsScreen`, `GlassStudioScreen`, `AndroidView` wrappers)
  - Kotlin feature work in `:core-porter` / `:core-glass` and JUnit tests
- **Use Haiku 4.5** (or fast subagent tasks) for:
  - Read-only codebase searches, `analysis/work/` class lookups, and `values` / `values-zh-rCN` `strings.xml` updates

## 2. Windows Shell & JDK Reminders
- This workspace runs on **Windows**. Prefer PowerShell-safe invocations (`$env:JAVA_HOME = ...`) when running Gradle (`.\gradlew.bat`).
- Build from the repo root with JDK 21: `$env:JAVA_HOME = "$env:USERPROFILE\.gradle\jdks\jetbrains_s_r_o_-21-amd64-windows.2"`, then `.\gradlew.bat testDebugUnitTest assembleDebug`. (The old `xposed-android/` project is retired.)

## 3. Strict Guardrails
- **Never** import `androidx.*` / Compose / `R.*` inside `:core-glass` or `:xposed-hooks`.
- **Never** import `io.github.libxposed.api.*` or `dev.nebula.glass.hook.*` inside `:app` or `:core-porter` (`io.github.libxposed.service.*` is allowed in `:app`).
- **Never** stage or commit files under `docs/screenshots/`, `docs/reference/`, `analysis/apk/`, or `analysis/work/`.
- Before finishing any task, update the corresponding task row in `docs/MERGE_PLAN.md` with verification command results and commit/branch info.
