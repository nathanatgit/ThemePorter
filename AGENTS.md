# Nebula Theme Studio — Multi-Agent Engineering Rules

This repository grew out of two Android projects for **NebulaAIOS** (ZTE / Nubia, target baseline NX733J / Android 16 / SDK 36):

1. **nebulaThemePorter** (`remotes/themeporter/master`, `v1.4.0`) — an offline `.zmtp` theme builder. Its exporter is gone; only its icon-source parsers live on in `:core-porter`.
2. **nebulaColorize** (`remotes/themeporter/nebula-colorize`, `v0.2.0`) — the Xposed Liquid Glass module (`dev.nebula.glass.*`) for Nubia's launcher, widget board, lock screen, notifications, and control centre.

**Product (Phase R, since 2026-12-01):** **Nebula Theme Studio** / 星云Studio (`applicationId = com.nathanhanapps.nebulathemestudio`) — an **Xposed-powered NebulaAIOS UI reshaper** in one offline, R8-minified APK: Liquid Glass on every supported surface, iOS-style home-screen icons restyled live in the launcher (Default / Dark / Clear / Tinted, optional icon-pack, `.mtz` or `.zmtp` source), in-place editors on the home and lock screens, and a Compose + Material 3 settings hub. Vector/LSPosed is required; there is no rootless mode and no `.zmtp` export.

---

## 1. Canonical Reading Order (Start of Every Session)

Read only what your task requires, in this order:

1. `AGENTS.md` (this file) — architectural invariants, build/device rules, agent/model selection, handoff rules.
2. `docs/MERGE_PLAN.md` — **single source of truth** for task IDs, file ownership, and current status. Section 0 (Phase R, tasks `R0`..`R11`) is current; the `P0-1`..`P6-3` sections are history and lose wherever they conflict with Section 0.
3. Domain docs when relevant to your slice:
   - Xposed hooks, host classes, NX733J baseline: `docs/HANDOFF.md`, `docs/LIQUID_GLASS_PORT.md`, `docs/APK_STATIC_ANALYSIS.md`, `docs/PORT_PLAN.md`, `analysis/README.md`
   - SystemUI/Launcher flicker or frame-drop debugging: `docs/FLICKER_PLAYBOOK.md` and `docs/tools/luma.sh`
   - `.zmtp` archive & icon naming contract (read side, for `.zmtp` icon sources): `docs/NEBULA_THEME_FORMAT.md`
   - User-reported bugs backlog: `docs/seenbugs.md`
   - Cross-project user memory (only if prior machine/device context is needed): `C:\Users\Han\.codex\memories\MEMORY.md` (read narrowly; never edit without explicit user request).

---

## 2. Target Repository & Module Layout

The root Gradle project (Gradle 9.5, AGP 9.x, Kotlin 2.3.20) has **4 strict modules**. The old `xposed-android/` project is retired; its archived clock experiment is in `attic/clock/`.

```
:core-glass     -> Pure Android Framework code shared by app and hooks (dev.nebula.glass.*): AGSL lens/text glass, GlassSettings,
                   Looks, WallpaperBackdrop, StudioPaletteSync, IconStyle, IconComposer, GlyphMath, IconSegmenter
:xposed-hooks   -> Xposed entry points & host hooks ONLY (dev.nebula.glass.hook.*); depends on :core-glass + compileOnly io.github.libxposed:api:102.0.0;
                   entry NebulaModule + legacy-shaped shim in dev.nebula.glass.hook.xp
:core-porter    -> Icon-source parsers (installed / APK icon packs, .mtz, .zmtp), ZteSystemApps aliases, IconSetWriter
:app            -> Compose + Material 3 settings hub, AndroidView hosts for PreviewStage/InkPicker,
                   ContentProvider (LayoutProvider), SettingsStore (+ libxposed service), Manifest,
                   src/main/resources/META-INF/xposed/{java_init.list,module.prop,scope.list}
```

---

## 3. Non-Negotiable Architectural & Safety Invariants

1. **Invariant 1 — Xposed Classloader & Resource Isolation (`:core-glass`, `:xposed-hooks`)**:
   - `:core-glass` and `:xposed-hooks` MUST NEVER depend on `androidx.*`, `androidx.compose.*`, `kotlinx.coroutines.*`, `net.dongliu.apk.parser.*`, or `:core-porter`.
   - Hooked processes (`com.android.systemui`, `com.zte.mifavor.launcher`, `com.zte.mfvkeyguard`, `com.zte.mifavor.miboard`) execute inside the **host** `AssetManager` / classloader. NEVER reference module `R.*` resources inside `:xposed-hooks` or shared `:core-glass` rendering code. Keep `ui/` resource-using previews inside `:app` (or cleanly separated).

2. **Invariant 2 — No Xposed API outside the hooks; no crash without the module (`:app`, `:core-porter`)**:
   - `:app` and `:core-porter` MUST NEVER import `io.github.libxposed.api.*` or the hook shim `dev.nebula.glass.hook.*` (the app may use `io.github.libxposed.service.*` to talk to the framework).
   - Vector/LSPosed is required for the product to do anything, but when it is missing or the module is unchecked (`SettingsStore.hooksCanRead == false`) the app MUST still install, launch, show the inactive status, edit and back up settings, and import icon sources with zero crashes.

3. **Invariant 3 — SystemUI RescueParty & Host Drawable Safety**:
   - Repeated SystemUI crashes trigger Android RescueParty. Every hook callback in `:xposed-hooks` MUST wrap logic in `try { ... } catch (t: Throwable)` and fall back to stock behavior.
   - Never replace Nubia drawables where host code casts them (e.g., `GradientDrawable` / `RippleDrawable` in SystemUI tiles, `X1.a` in folders). Hook `draw(Canvas)` filtered by tracked identity (`WeakHashMap`), and re-apply after last-writer layout/state resets per `docs/FLICKER_PLAYBOOK.md`.

4. **Invariant 4 — R8 Minification & Resource Shrinking Safety**:
   - Release builds enable `isMinifyEnabled = true` and `isShrinkResources = true`.
   - `app/proguard-rules.pro` MUST `-keep` the `XposedModule` entry class named in `META-INF/xposed/java_init.list` (with `-adaptresourcefilecontents` for that file) and `dev.nebula.glass.hook.**`.
   - The APK MUST contain `META-INF/xposed/java_init.list`, `module.prop` and `scope.list` (`packaging.resources.merges += "META-INF/xposed/*"`); check with `unzip -l` after `assembleRelease`.

5. **Invariant 5 — Icon source & ZTE System App Naming Rules**:
   - Icon sets are written by `IconSetWriter` to `files/iconsets/<id>/` (`index.json` + PNGs) keyed by exact `package/activity`, and served to the launcher read-only through `LayoutProvider`. Keep that contract in step with `LauncherIcons` / `IconRestyler`.
   - `.zmtp` files are only read. Stock ZTE stems (e.g., Gallery `com_android_gallery3d-com_android_newgallery_NewGallery`) and other ROMs' component names map onto NebulaAIOS system apps through `ZteSystemApps`; one source icon per assigned system app.

6. **Invariant 6 — Offline Privacy & Git Hygiene**:
   - `android.permission.INTERNET` is used ONLY by `UpdateCheck` (Settings → About → Check for updates): one GitHub releases API request, made only when the user taps it (user decision 2026-12-07). No other network access, no background requests, no analytics; everything else stays offline.
   - NEVER unignore, stage, or commit personal screenshots/videos (`docs/screenshots/`, `docs/reference/`), decompiled APKs (`analysis/apk/`, `analysis/work/`), or release keystores.

---

## 4. Build, Shell & Device Rules

- **OS & Shell**: Windows host with **PowerShell**. Use PowerShell-native syntax (`$env:VAR = '...'`, `.\gradlew.bat ...`) rather than Bash-only quoting.
- **JDK Selection**: build from the repo root with JDK 21 (CI uses Temurin JDK 21 in `.github/workflows/release.yml` and `test-release.yml`):
    ```powershell
    $env:JAVA_HOME = "$env:USERPROFILE\.gradle\jdks\jetbrains_s_r_o_-21-amd64-windows.2"
    .\gradlew.bat testDebugUnitTest assembleDebug
    ```
- **Target Device (NX733J)**:
  - `minSdk = 31`, `targetSdk = 36`, `compileSdk = 36` (AGSL glass needs API 33+ at run time; below that it falls back to stock drawing).
  - Logcat is muted (`S`) on NebulaAIOS by default. Before capturing hook logs run `adb shell setprop log.tag I` (tag `NebulaGlass`); **always** restore `adb shell setprop log.tag S` and clear any `debug.nebula.*` trace props afterward.
  - Before SystemUI experiments, verify Vector disable route via ADB (`docs/PORT_PLAN.md`). To load a new build: `adb install -r`, wait ~3 s, then `adb shell su -c 'killall com.android.systemui'` (or restart the launcher) and confirm `... hooks installed` in `NebulaGlass` logs. After changes, check `logcat -b crash`, `am_proc_died`, and `dumpsys gfxinfo`.

---

## 5. Agent & Model Selection Rules (Claude, ChatGPT/Codex, Antigravity, Local)

Apply capability-matched allocation across **Claude**, **ChatGPT/Codex**, **Antigravity**, and local tools. Do not waste high-reasoning tokens on mechanical tasks, and do not assign Xposed/AGSL/R8 debugging to low-reasoning workers.

### Tier Policy

| Tier | Recommended Models | Reasoning / Thinking | Best Used For |
|---|---|---|---|
| **Tier 1 — Architect / Systems / Hooks / Shaders** | **ChatGPT / Codex**: `gpt-5.4` or `o3` (High reasoning)<br>**Claude / Claude Code**: **Claude Opus 4.6** (Extended Thinking ON)<br>**Antigravity**: Plan / Coordinator (Gemini High) | **High** | Phase planning & integration reviews; Gradle 4-module split + R8/Xposed verification; AGSL/Canvas optical math (`IconComposer`, `GlassText`, `LensGlass`); Xposed `BubbleTextView` & SystemUI hooks; flicker/crash root-cause debugging; any task after 2 failed attempts |
| **Tier 2 — Feature & UI Implementation** | **Claude / Claude Code**: **Claude Sonnet 4.6** *(preferred for Compose UI)*<br>**ChatGPT / Codex**: `gpt-5.4` / Codex (Medium reasoning) *(preferred for `:core-porter`, color math, unit tests)* | **Medium** | Jetpack Compose + Material 3 screens (`StudioTheme`, `HomeScreen`, `IconsScreen`, `GlassStudioScreen`, `AndroidView` hosts); `StudioPaletteSync` OKLab/HSV extraction; `GlassConfig` JSON schema; icon-source parsers / `IconSetWriter` integration & JUnit suites |
| **Tier 3 — Mechanical / Localization / Docs** | **Claude / Claude Code**: **Claude Haiku 4.5** (or Sonnet, thinking OFF)<br>**ChatGPT / Codex**: Low reasoning / `gpt-5-mini`<br>**Local Ollama**: `qwen3-coder:30b` (strictly single-module + automated test gate) | **Low** | File moves/renames, package refactors, `strings.xml` (`values` + `values-zh-rCN`) translations, `.github/workflows/release.yml` updates, documentation formatting |

### Cross-Agent Strength Routing

- **Pick Claude (`Sonnet 4.6` / `Opus 4.6`) when**:
  - Crafting or refactoring **Jetpack Compose + Material 3** UI (`StudioTheme`, `HomeScreen`, `IconsScreen`, `GlassStudioScreen`, `AndroidView` lifecycle glue, smooth visual hierarchy).
  - Synthesizing **Xposed hooks** against decompiled `analysis/work/Launcher_MFV` / `SystemUI_MFV` Java files (`Opus 4.6` + thinking).
  - Designing **AGSL / Canvas optical effects** (`IconComposer`, `GlassText`, `LensGlass`, rim lighting, preview parity).
- **Pick ChatGPT / Codex (`gpt-5.4` / `o3` High or Medium) when**:
  - Auditing **strict module boundaries, R8 ProGuard keep rules, AndroidManifest IPC/signature permissions**, and the libxposed remote-preferences contract.
  - Implementing deterministic **icon-source parsing / `IconSetWriter` / `GlyphMath` / `StudioPaletteSync`** logic and thorough **JUnit regression suites**.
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
- Independent tasks with **disjoint `Allowed Paths`** may run in parallel using git worktrees, for example:
  ```powershell
  git worktree add ..\nts-ui -b agent/r-app-ui
  git worktree add ..\nts-sources -b agent/r-icon-sources
  ```
- Example safe parallel pair: **Claude Sonnet 4.6** in `..\nts-ui` (`:app` Compose screens) while **Codex Medium** works in `..\nts-sources` (`:core-porter` icon sources). Hook work (`:xposed-hooks`) needs the one NX733J, so only one agent at a time may install and restart SystemUI / the launcher.
- Merge one worktree at a time onto the integration branch, run `./gradlew testDebugUnitTest assembleDebug`, then remove finished worktrees (`git worktree remove ...`).

### Copy-Paste Task Dispatch Template
When handing a slice from `docs/MERGE_PLAN.md` to Claude or ChatGPT, send:

```text
Task ID: <e.g. R11>
Recommended Tier / Agent: <e.g. Tier 2 — Codex Medium / Claude Sonnet 4.6>
Branch / Worktree: <e.g. agent/r-icon-sources>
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
