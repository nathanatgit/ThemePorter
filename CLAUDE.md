# Claude Code Instructions — Nebula Theme Studio

@AGENTS.md
@docs/MERGE_PLAN.md

Follow every rule, invariant, and verification gate in `AGENTS.md` and `docs/MERGE_PLAN.md`. The notes below apply specifically to Claude Code sessions in this repository:

## 1. Model & Thinking Selection inside Claude Code
- **Use Opus 4.6 with Extended Thinking** for:
  - Phase 1 (`P1-*`) multi-module Gradle + R8/Xposed classloader verification
  - Phase 4 (`P4-1`) `GlassIconPlate` AGSL/Canvas optical parity
  - Phase 5 (`P5-*`) `LauncherIcons.kt` (`BubbleTextView` hook) and Phase 6 (`P6-*`) NX733J flicker/crash debugging
  - Any problem where 2 previous attempts failed
- **Use Sonnet 4.6** (default workhorse) for:
  - Phase 2 (`P2-*`) Jetpack Compose + Material 3 Tonal Glass UI (`StudioTheme`, `GlassStudioScreen`, `AndroidView` wrappers)
  - Phase 3 (`P3-*`) & Phase 4 (`P4-2`) Kotlin feature implementation and JUnit tests
- **Use Haiku 4.5** (or fast subagent tasks) for:
  - Read-only codebase searches, `analysis/work/` class lookups, and `values` / `values-zh-rCN` `strings.xml` updates

## 2. Windows Shell & JDK Reminders
- This workspace runs on **Windows**. Prefer PowerShell-safe invocations (`$env:JAVA_HOME = ...`) when running Gradle (`.\gradlew.bat`).
- For `xposed-android/` (Gradle 8.13), set `$env:JAVA_HOME = "$env:USERPROFILE\.gradle\jdks\jetbrains_s_r_o_-21-amd64-windows.2"`.

## 3. Strict Guardrails
- **Never** import `androidx.*` / Compose / `R.*` inside `:core-glass` or `:xposed-hooks`.
- **Never** import `de.robv.android.xposed.*` inside `:app` or `:core-porter`.
- **Never** stage or commit files under `docs/screenshots/`, `docs/reference/`, `analysis/apk/`, or `analysis/work/`.
- Before finishing any task, update the corresponding task row in `docs/MERGE_PLAN.md` with verification command results and commit/branch info.
