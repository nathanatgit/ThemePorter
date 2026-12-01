# Nebula Theme Studio — Multi-Agent Engineering Rules

This repository combines two Android projects for **NebulaAIOS** (ZTE / Nubia, target baseline NX733J / Android 16 / SDK 36):

1. **nebulaThemePorter** (`remotes/themeporter/master`, `v1.4.0`) — Offline `.zmtp` theme builder that imports icon pack APKs (`appfilter.xml`) and MIUI/HyperOS `.mtz` themes, applies fixed shapes, tone curves, blend modes, and gradient wallpapers, and exports `.zmtp` files for Nubia's **Themes** app (`com.zte.beautify`).
2. **nebulaColorize** (`master` / `remotes/themeporter/nebula-colorize`, `v0.2.0`) — Xposed Liquid Glass module (`xposed-android/`, sources in `dev.nebula.glass.*`) bringing ColorOS 17-style AGSL refraction, frosted blur, and directional edge glow to Nubia's launcher, widget board, lock screen, notifications, and control centre.

**Target unified product:** **Nebula Theme Studio** (`applicationId = com.nathanhanapps.nebulathemestudio`) — a single offline, R8-minified APK with a unified Jetpack Compose + Material 3 UI, synced wallpaper/palette theming, offline `.zmtp` **Glassify Icons**, and an optional live Xposed launcher icon glass hook.

---

## 1. Canonical Reading Order (Start of Every Session)

Read only what your task requires, in this order:

1. `AGENTS.md` (this file) — architectural invariants, build/device rules, agent/model selection, handoff rules.
2. `docs/MERGE_PLAN.md` — **single source of truth** for combine phases, task IDs (`P0-1` .. `P6-3`), file ownership, and current status.
3. Domain docs when relevant to your slice:
   - Xposed hooks, host classes, NX733J baseline: `docs/HANDOFF.md`, `docs/LIQUID_GLASS_PORT.md`, `docs/APK_STATIC_ANALYSIS.md`, `docs/PORT_PLAN.md`, `analysis/README.md`
   - SystemUI/Launcher flicker or frame-drop debugging: `docs/FLICKER_PLAYBOOK.md` and `docs/tools/luma.sh`
   - `.zmtp` archive & icon naming contract: `docs/NEBULA_THEME_FORMAT.md` (currently on `remotes/themeporter/master` until Phase `P0-2` brings it into `docs/`)
   - User requests backlog: `docs/todo.txt`
   - Cross-project user memory (only if prior machine/device context is needed): `C:\Users\Han\.codex\memories\MEMORY.md` (read narrowly; never edit without explicit user request).

---

## 2. Target Repository & Module Layout

Before Phase `P1-1`, Xposed code lives in `xposed-android/` and ThemePorter code lives on `remotes/themeporter/master`. Once Phase 1 is complete, the root Gradle project uses **4 strict modules**:

```
:core-glass     -> Pure Android Framework + AGSL optical/settings/palette/glass-icon-plate code (dev.nebula.glass.*)
:xposed-hooks   -> Xposed entry points & host hooks ONLY (dev.nebula.glass.hook.*); depends on :core-glass + compileOnly xposed:api:82
:core-porter    -> Pure Kotlin + Android Bitmap/ZIP .zmtp parser, planner, curve/tint/glassify renderer, ProjectStore
:app            -> Unified Jetpack Compose + Material 3 Studio UI, AndroidView hosts for PreviewStage/InkPicker,
                   ContentProvider (LayoutProvider), SettingsStore, Manifest, assets/xposed_init, overlays
```

---

## 3. Non-Negotiable Architectural & Safety Invariants

1. **Invariant 1 — Xposed Classloader & Resource Isolation (`:core-glass`, `:xposed-hooks`)**:
   - `:core-glass` and `:xposed-hooks` MUST NEVER depend on `androidx.*`, `androidx.compose.*`, `kotlinx.coroutines.*`, `net.dongliu.apk.parser.*`, or `:core-porter`.
   - Hooked processes (`com.android.systemui`, `com.zte.mifavor.launcher`, `com.zte.mfvkeyguard`, `com.zte.mifavor.miboard`) execute inside the **host** `AssetManager` / classloader. NEVER reference module `R.*` resources inside `:xposed-hooks` or shared `:core-glass` rendering code. Keep `ui/` resource-using previews inside `:app` (or cleanly separated).

2. **Invariant 2 — Rootless / Non-Xposed Graceful Operation (`:app`, `:core-porter`)**:
   - `:app` and `:core-porter` MUST NEVER import `de.robv.android.xposed.*`.
   - When Vector/LSPosed is not installed or the module is unchecked (`SettingsStore.hooksCanRead == false`), `com.nathanhanapps.nebulathemestudio` MUST install, launch, import packs/MTZs, preview glass looks, and export `.zmtp` themes (including offline baked Glassify Icons) with zero crashes.

3. **Invariant 3 — SystemUI RescueParty & Host Drawable Safety**:
   - Repeated SystemUI crashes trigger Android RescueParty. Every hook callback in `:xposed-hooks` MUST wrap logic in `try { ... } catch (t: Throwable)` and fall back to stock behavior.
   - Never replace Nubia drawables where host code casts them (e.g., `GradientDrawable` / `RippleDrawable` in SystemUI tiles, `X1.a` in folders). Hook `draw(Canvas)` filtered by tracked identity (`WeakHashMap`), and re-apply after last-writer layout/state resets per `docs/FLICKER_PLAYBOOK.md`.

4. **Invariant 4 — R8 Minification & Resource Shrinking Safety**:
   - Release builds enable `isMinifyEnabled = true` and `isShrinkResources = true`.
   - `app/proguard-rules.pro` MUST `-keep` every class listed in `assets/xposed_init` and all `de.robv.android.xposed.IXposedHook*` implementations.
   - `res/raw/keep.xml` MUST retain `@array/scope` (`tools:keep="@array/scope"`) so resource shrinking never strips `xposedscope`.

5. **Invariant 5 — `.zmtp` & ZTE System App Naming Rules**:
   - Outer `.zmtp` entries MUST use DEFLATE in alphabetical order with no directory entries. Bundled overlay APKs MUST stay uncompressed (`noCompress += "apk"`).
   - An assigned ZTE system app MUST emit **exactly one output stem** (copying stock stems verbatim, e.g., Gallery `com_android_gallery3d-com_android_newgallery_NewGallery.png`). Do not write extra real-activity aliases alongside a reserved system stem.

6. **Invariant 6 — Offline Privacy & Git Hygiene**:
   - NEVER add `android.permission.INTERNET`. The Studio operates 100% offline.
   - NEVER unignore, stage, or commit personal screenshots/videos (`docs/screenshots/`, `docs/reference/`), decompiled APKs (`analysis/apk/`, `analysis/work/`), or release keystores.

---

## 4. Build, Shell & Device Rules

- **OS & Shell**: Windows host with **PowerShell**. Use PowerShell-native syntax (`$env:VAR = '...'`, `.\gradlew.bat ...`) rather than Bash-only quoting.
- **JDK Selection**:
  - `xposed-android/` (Gradle 8.13) cannot run on JDK 25; set:
    ```powershell
    $env:JAVA_HOME = "$env:USERPROFILE\.gradle\jdks\jetbrains_s_r_o_-21-amd64-windows.2"
    ```
  - After Phase 1 upgrades the root wrapper to Gradle 9.5 + AGP 9.x (matching `themeporter/master`), use the configured JDK 21/25 toolchain documented in `gradle/gradle-daemon-jvm.properties` and verify CI parity (Temurin JDK 21 in `.github/workflows/release.yml`).
- **Target Device (NX733J)**:
  - `minSdk = 31` (or `26` for rootless Porter compatibility — final unified `minSdk = 31` for Android 12+ AGSL/RenderEffect studio parity, `targetSdk = 36`, `compileSdk = 36`).
  - Logcat is muted (`S`) on NebulaAIOS by default. Before capturing hook logs run `adb shell setprop log.tag I` (tag `NebulaGlass`); **always** restore `adb shell setprop log.tag S` and clear any `debug.nebula.*` trace props afterward.
  - Before SystemUI experiments, verify Vector disable route via ADB (`docs/PORT_PLAN.md`). After changes, check `logcat -b crash`, `am_proc_died`, and `dumpsys gfxinfo`.

---

## 5. Agent & Model Selection Rules (Claude, ChatGPT/Codex, Antigravity, Local)

Apply capability-matched allocation across **Claude**, **ChatGPT/Codex**, **Antigravity**, and local tools. Do not waste high-reasoning tokens on mechanical tasks, and do not assign Xposed/AGSL/R8 debugging to low-reasoning workers.

### Tier Policy

| Tier | Recommended Models | Reasoning / Thinking | Best Used For |
|---|---|---|---|
| **Tier 1 — Architect / Systems / Hooks / Shaders** | **ChatGPT / Codex**: `gpt-5.4` or `o3` (High reasoning)<br>**Claude / Claude Code**: **Claude Opus 4.6** (Extended Thinking ON)<br>**Antigravity**: Plan / Coordinator (Gemini High) | **High** | Phase planning & integration reviews; Gradle 4-module split + R8/Xposed verification; AGSL/Canvas optical math (`GlassIconPlate`); Xposed `BubbleTextView` & SystemUI hooks; flicker/crash root-cause debugging; any task after 2 failed attempts |
| **Tier 2 — Feature & UI Implementation** | **Claude / Claude Code**: **Claude Sonnet 4.6** *(preferred for Compose UI)*<br>**ChatGPT / Codex**: `gpt-5.4` / Codex (Medium reasoning) *(preferred for `:core-porter`, color math, unit tests)* | **Medium** | Jetpack Compose + Material 3 Tonal Glass screens (`StudioTheme`, `GlassStudioScreen`, `AndroidView` hosts); `StudioPaletteSync` OKLab/HSV extraction; `ProjectStore` JSON schema; `FixedIconArt` / `ThemeBuilder` integration & JUnit suites |
| **Tier 3 — Mechanical / Localization / Docs** | **Claude / Claude Code**: **Claude Haiku 4.5** (or Sonnet, thinking OFF)<br>**ChatGPT / Codex**: Low reasoning / `gpt-5-mini`<br>**Local Ollama**: `qwen3-coder:30b` (strictly single-module + automated test gate) | **Low** | File moves/renames, package refactors, `strings.xml` (`values` + `values-zh-rCN`) translations, `.github/workflows/release.yml` updates, documentation formatting |

### Cross-Agent Strength Routing

- **Pick Claude (`Sonnet 4.6` / `Opus 4.6`) when**:
  - Crafting or refactoring **Jetpack Compose + Material 3** UI (`StudioTheme`, `StudioHomeScreen`, `GlassStudioScreen`, `AndroidView` lifecycle glue, smooth visual hierarchy).
  - Synthesizing **Xposed hooks** against decompiled `analysis/work/Launcher_MFV` / `SystemUI_MFV` Java files (`Opus 4.6` + thinking).
  - Designing **AGSL / Canvas optical effects** (`GlassIconPlate`, rim lighting, preview parity).
- **Pick ChatGPT / Codex (`gpt-5.4` / `o3` High or Medium) when**:
  - Auditing **strict module boundaries, R8 ProGuard keep rules, AndroidManifest IPC/signature permissions**, and `xposedsharedprefs` contracts.
  - Implementing deterministic **`.zmtp` archive / `IconPlanner` / `ProjectStore` / `StudioPaletteSync`** logic and thorough **JUnit regression suites**.
  - Performing **Phase Gate reviews** and cross-checking diffs against `docs/MERGE_PLAN.md`.

### Escalation Rule
- A Tier 2 or Tier 3 worker gets **at most 2 attempts** at a failing build, test, or hook issue. If attempt 2 fails, or if an assumption in `docs/MERGE_PLAN.md` proves false (e.g., an obfuscated class name changed or Nubia strips fixed-PNG alpha), **stop, report exact evidence, and escalate to Tier 1**.

---

## 6. Multi-Agent Coordination & `git worktree` Protocol

### Single Active Tracker
- `docs/MERGE_PLAN.md` owns task states (`[ ]` Todo, `[~]` In Progress, `[x]` Done, `[!]` Blocked), assigned branch, and verification notes. Never rely on chat memory across agents.

### Session Start Checklist (Mandatory for Every Agent)
1. Run `git status --short --branch` and `git log -n 5 --oneline`.
2. Read `AGENTS.md` and the assigned task block in `docs/MERGE_PLAN.md`.
3. Verify the working tree matches expectations before writing any file.

### Parallel Work via `git worktree`
- **Never run two agents simultaneously in the same directory.**
- Once **Phase 1** (the 4-module Gradle skeleton) is merged, independent tasks with **disjoint `Allowed Paths`** may run in parallel using git worktrees:
  ```powershell
  git worktree add ..\nts-p2-ui -b agent/p2-compose-ui
  git worktree add ..\nts-p3-palette -b agent/p3-palette-sync
  ```
- Example safe parallel pair: **Claude Sonnet 4.6** in `..\nts-p2-ui` (`:app` Compose screens) while **Codex Medium** works in `..\nts-p3-palette` (`:core-porter` + `:core-glass` palette/storage).
- Merge one worktree at a time onto the integration branch, run `./gradlew testDebugUnitTest assembleDebug`, then remove finished worktrees (`git worktree remove ...`).

### Copy-Paste Task Dispatch Template
When handing a slice from `docs/MERGE_PLAN.md` to Claude or ChatGPT, send:

```text
Task ID: <e.g. P3-1>
Recommended Tier / Agent: <e.g. Tier 2 — Codex Medium / Claude Sonnet 4.6>
Branch / Worktree: <e.g. agent/p3-palette-sync>
Objective: <1-2 sentences from docs/MERGE_PLAN.md>
Required Reading: AGENTS.md, docs/MERGE_PLAN.md (section for <Task ID>), <task-specific files>
Allowed Paths: <exact modules/directories this agent may edit>
Forbidden Paths: <modules/files owned by other tasks or protected invariants>
Verification Commands: <exact Gradle/test/dexdump/git diff --check commands>
Handoff Requirement: Update <Task ID> status and verification summary in docs/MERGE_PLAN.md; leave git status clean of temp files.
```

### Session End Checklist
1. Run the task's required verification commands after the **final** edit (`./gradlew testDebugUnitTest assembleDebug`, `git diff --check`, etc.).
2. Update `docs/MERGE_PLAN.md` (status + exact command outcomes) and `docs/HANDOFF.md` if runtime hook behavior changed.
3. Confirm `git status --short` contains **zero** screenshots, APKs, or untracked scratch files.

---

## 7. Efficient Execution Discipline

- Keep exploration proportional to the task; locate symbols with search (`rg` / `Select-String`) and read bounded line ranges instead of whole large files.
- Batch independent reads/checks in parallel; keep dependent commands sequential.
- Summarize large Gradle/logcat/adb outputs concisely rather than dumping raw logs.
- Never fabricate test results, class names, or device behavior not directly observed in files or tool output.
