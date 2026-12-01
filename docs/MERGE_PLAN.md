# Nebula Theme Studio — Combine & Architecture Plan

- **Status:** Code & Automated Verification Complete (`P0`–`P6`) — Installed on NX733J, Awaiting On-Device Visual Confirmation (`P4-2`, `P6-1`)
- **Target Product:** **Nebula Theme Studio** / **星云Studio** (`applicationId = com.nathanhanapps.nebulathemestudio`)
- **Source Baselines:**
- **nebulaColorize (`v0.2.0`)**: local `master` / `remotes/themeporter/nebula-colorize` (`243a7d3`) — Xposed Liquid Glass module (`xposed-android/`, Kotlin package `dev.nebula.glass.*`)
- **nebulaThemePorter (`v1.4.0`)**: `remotes/themeporter/master` (`6c8538a`) — Offline `.zmtp` icon pack & `.mtz` converter (`app/`, Kotlin package `com.nathanhanapps.nebulaThemePorter.*`)

> **Rule for all agents:** This document is the single active execution tracker. Update the status, branch, and verification notes in Section 3 after completing each task. Follow all invariants in `AGENTS.md`.

---

## 1. Executive Architecture & Settled Decisions

### 1.1 Identity & Side-by-Side Migration
- **Package ID:** `com.nathanhanapps.nebulathemestudio`
- **Why new ID:** Installs cleanly alongside both legacy apps (`com.nathanhanapps.nebulaThemePorter` v1.4.0 and `com.nathanhanapps.nebulacolorize` v0.2.0) on NX733J during validation.
- **Migration paths:**
  - `GlassConfig` JSON exported from `nebulaColorize` imports directly (updating `exportApp` metadata on save; `GlassConfig.parse` preserves all Light/Dark presets, shapes, `lockLayout`, and `widgets`).
  - `SavedProject` folders/JSON from `nebulaThemePorter` can be imported via a Studio project import/restore flow.
  - Because Vector/LSPosed stores Xposed scope by `applicationId`, the user ticks `Nebula Theme Studio` once in Vector after installing.

### 1.2 Four-Module Gradle Structure (Single Lightweight APK)
Unify onto **Gradle 9.5 + AGP 9.x + Kotlin 2.3.20** (matching `themeporter/master`), targeting **`compileSdk = 36`, `targetSdk = 36`, `minSdk = 31`**, `abiFilters += "arm64-v8a"`, with R8 minification and resource shrinking enabled on `release`.

```
                    +-----------------------+
                    |         :app          |
                    |  Compose M3 Studio UI |
                    |  AndroidView Previews |
                    |  SettingsStore, IPC   |
                    |  assets/xposed_init   |
                    +-----+-----+-----+-----+
                          |     |     |
           +--------------+     |     +--------------+
           v                    v                    v
   +---------------+    +---------------+    +---------------+
   |  :core-porter |    | :xposed-hooks |    |  :core-glass  |
   | .zmtp / .mtz  |    | IXposedHook*  |    | AGSL, Looks,  |
   |  IconPlanner  |    | HookSettings  |    | GlassSettings,|
   |  FixedIconArt |    | LauncherIcons |    | PaletteSync,  |
   |  ProjectStore |    | SystemUiPanels|    | GlassIconPlate|
   +-------+-------+    +-------+-------+    +-------+-------+
           |                    |                    ^
           +--------------------+--------------------+
             (:core-porter & :xposed-hooks depend on :core-glass;
              they NEVER depend on each other or on Compose/AndroidX)
```

**Strict Dependency Boundaries:**
- `:core-glass` — Pure Android SDK (`android.*`, `org.json.*`). **Zero** `androidx.*`, Compose, Coroutines, `apk-parser`, `de.robv.android.xposed.*`, or `R.*`.
- `:xposed-hooks` — Depends on `:core-glass` + `compileOnly("de.robv.android.xposed:api:82")`. **Zero** `androidx.*`, Compose, `R.*`, or `:core-porter`.
- `:core-porter` — Depends on `:core-glass`, `net.dongliu:apk-parser:2.6.10`, and `kotlinx-coroutines-android`. **Zero** `de.robv.android.xposed.*`.
- `:app` — Depends on `:core-glass`, `:core-porter`, and `implementation` of `:xposed-hooks` (packaged into the APK's DEX for Vector/LSPosed to load, **never** imported from `:app` Kotlin code). Hosts Jetpack Compose Material 3 UI, `SettingsStore`, `LayoutProvider`, `android:allowBackup="false"`, `MANAGE_EXTERNAL_STORAGE`, and **no** `INTERNET` permission.

### 1.3 Unified "Tonal Glass Studio" UI Architecture
Replace the dual-UI split (Compose in Porter vs. imperative `SettingsActivity` views in Colorize) with **one consistent Jetpack Compose + Material 3 shell** (`StudioTheme` evolved from `PorterTheme`):
- **Aesthetic:** Clean Material 3 Tonal Spot palette (`PorterTheme` neutral surfaces + blue-grey accent) with translucent/tonal surface cards, 6–24 dp corners, and subtle optional wallpaper tint accents—fast, legible, zero bloat.
- **Top-level Navigation (3 Tabs in `StudioApp.kt`):**
  1. **Themes** (`PorterApp`) — Unified ThemePorter & Studio launcher/editor:
     - Top Studio header (`Nebula Theme Studio`, Xposed/Rootless status pill, `Open Themes` shortcut), import hub (**Installed icon pack**, **APK**, **`.mtz`**), and **Saved Tweaks** gallery with Glassify/Paired badges + `Apply Glass` quick action.
     - Inside **`ConfigureScreen`**, a clean **4-Tab Segmented Editor** (**Icons** · **Wallpaper** · **Apps** · **Export**): **Icons** consolidates the live icon preview strip, **Glassify Icons** mode (`OFF` / `BAKED_ZMTP` / `XPOSED_LIVE`), shape gallery, and optics/tint controls into one flow.
  2. **Liquid Glass** (`GlassStudioScreen`) — Pure Compose look editor:
     - Compact header (`All` back chip, Light/Dark quick-toggle pill, `Scope ▾` menu), hardware-accelerated AGSL **`PreviewStage` (`AndroidView`)** extended with 7th tile **`APP_ICONS`**, plus **`InkPicker` (`AndroidView`)** eyedropper modal.
     - Consolidated per-surface card (`Follow all surfaces` + `Shapes` / Lock layout), **`Colour & tint`** 3-channel editor, **`Blur & lighting`**, and **`Lens optics`** + `Copy from Light/Dark` & `Reset look`.
  3. **Apply & Sync** (`StudioApplySyncScreen`) — System hooks & palette hub:
     - **System Hook & Quick Actions** (`Restart apps`, `Open Themes App`), **Wallpaper & Palette Sync** (`Sync Both` / `Glass` / `Icons`), **Enabled Surfaces** expandable toggles (incl. `App icons`), and **Backup & Restore** (`Export` / `Import` JSON).

### 1.4 Non-Root / Rootless Compatibility
- When Vector/LSPosed is **inactive** (`SettingsStore.hooksCanRead == false`), **every Studio screen remains usable**:
  - `.zmtp` importing, icon curving, **Mode A (Baked `.zmtp` Glassify Icons)**, gradient wallpaper generation, and `.zmtp` export to `Internal storage/Theme` work 100% natively without root.
  - The Liquid Glass tab remains interactive as a live optical sandbox + Palette Sync previewer, displaying a concise non-blocking banner: *"Xposed inactive — live system hooks need Vector/LSPosed; offline .zmtp Glassify Icons work without root."*

---

## 2. Detailed Feature Specifications

### S1. Unified Wallpaper & Palette Sync (`StudioPaletteSync`)
- **Sources supported:**
  1. Imported `.mtz` wallpaper (`wallpaper/wallpaper1.*` or `lockscreen/*`)
  2. Custom picked wallpaper image file
  3. `GeneratedWallpaper` 3-color gradient (`colorA`, `colorB`, `colorC`, `mix`, `angle`, `blur`)
  4. Device live wallpaper (`LockWallpaper.load` / `LockWallpaper.systemColors`)
- **Color Extraction & Role Mapping (`:core-glass` -> `StudioPaletteSync`):**
  - Extracts dominant & harmonic accents (using `Palette` / HSV / OKLab-like luminance/chroma separation) into a `StudioPalette`:
    - `primaryAccent` (vivid mid-luminance tint)
    - `secondaryAccent` (complementary / secondary stop)
    - `lightGlassTint`, `lightEdgeTint`, `lightGlowTint`
    - `darkGlassTint`, `darkEdgeTint`, `darkGlowTint`
    - `iconPadPlate` & `iconGlyphTint`
- **Sync Modes:**
  - **One-tap "Sync Palette -> Liquid Glass"** and **"Sync Palette -> Icon Tint / Plate"** buttons.
  - Optional **"Auto-sync wallpaper palette"** toggle in a project so editing `GeneratedWallpaper` or picking an `.mtz` keeps both `.zmtp` icon colors and Liquid Glass `Accent / Edge / Glow` coherent.

### S2. "Glassify Icons" Dual-Path System
Gives NebulaAIOS a cohesive Liquid Glass icon experience across both stock theme application and optional Xposed runtime hooks.

#### Shared Optical Model (`:core-glass` -> `GlassIconPlate`)
Defines a unified, Compose-independent specification `GlassIconSpec`:
- `mode`: `OFF` | `BAKED_ZMTP` | `XPOSED_LIVE`
- `cornerFraction` / `FixedIconShape` silhouette
- `bodyAlpha`, `tintColor`, `frostAmount`
- `glowIntensity`, `glowAngle`, `edgeColor`, `glowColor`
- `iconScale`, `iconAlpha`, `bevelShadow`
- `liveOptics`: `REFRACTIVE_LENS` (`LensGlass`) | `FEATHERWEIGHT_SKIN` (`GlassSkin`, zero extra `RenderNode`s)

#### Path A — Standard Theme-Apply Mode (`.zmtp` Baked Glass Plates, Default / Rootless)
- Runs inside `:core-porter` (`FixedIconArt` + `GlassPlateRenderer`) using `GlassIconPlate` CPU/Canvas math so exported PNGs match `:core-glass` `GlassSkin` visuals (frosted translucent plate, inner bevel shading, directional two-lobe specular rim highlight at `glowAngle`, configurable tint/edge/glow).
- Outputs standard fixed-shape `.zmtp` (`icons_cur.zip` + `ThemeBuilder`), immediately applicable in `com.zte.beautify` (**Themes** app) with **no root / no Xposed**.
- **Critical NX733J verification note (`P4-2`):** `docs/NEBULA_THEME_FORMAT.md` observed that variable-shape `_back` layers with partial alpha blended over black on Nubia's launcher, while fixed-shape PNG partial alpha is not yet verified on device. Therefore Path A includes a **`translucent` vs `wallpaperTonedBackdrop`** backing mode: if fixed PNG alpha composites cleanly on NX733J, translucent glass PNGs ship directly; if Nubia composites fixed PNGs over black, Path A automatically pre-composites the blurred/sampled selected wallpaper tint behind the glass plate so it always looks crisp and glassy.

#### Path B — Enhanced Live Xposed Hook Mode (`Surface.APP_ICONS` + `LauncherIcons.kt`)
- **Theme Studio side (`:core-porter`):** When user selects **"Xposed Live Glass"** for a build:
  - Exports **foreground-only** icon glyphs (`padBackground = 0x00000000`, `FixedIconShape.NONE`, preserving `fixedTintColor`, `fixedTintBlendMode`, and per-icon `GrayscaleCurve` adjustments) + transparent-plate dynamic calendar/clock strips into the `.zmtp`.
  - Also sets `Surface.APP_ICONS` enabled in `GlassConfig` and pushes live settings via `SettingsStore`.
- **Xposed side (`:xposed-hooks` -> `LauncherIcons.kt`):**
  - **Verified host target (from `analysis/work/Launcher_MFV/sources/com/android/launcher3/BubbleTextView.java`):**
    - `BubbleTextView.onDraw(Canvas)` (line 1676) calls `super.onDraw(canvas)` (which draws `compoundDrawables[1]` top icon inside `getIcon().bounds`) then draws badges/dots/labels (`X`, `U`, `Y`, `T`, `R`, `V`, `Z`).
    - Public `getIcon()` and `setIconBoundsScale(float)` exist un-obfuscated on `BubbleTextView`.
  - **Hook strategy:**
    1. Hook `BubbleTextView.onDraw(Canvas)` `beforeHookedMethod` (guarded by `try/catch`, enabled only when `GlassSettings[Surface.APP_ICONS].enabled`, skipping non-icon instances such as folder tiles `TransformFolderIcon` or all-apps headers where inappropriate).
    2. Compute icon bounds from `getIcon()?.bounds` translated to view padding/scroll coordinates (supporting workspace, hotseat dock, and inside open folders).
    3. **Refractive Mode (`LensGlass`):** Draw a `LensGlass` rounded-rect/squircle plate behind the icon sampling `WallpaperBackdrop.sharedBlurred` (`blurRadiusOverride = 0f`, matching `LauncherFolders.kt` to avoid per-icon GPU blur overhead) on workspace/dock, or `CompositeBackdrop` when inside an open folder scrim. Re-record only when screen coordinates change (`OnPreDrawListener` / `Workspace.onScrollChanged`).
    4. **Featherweight Mode (`GlassSkin`):** Pure Canvas translucent body + two-lobe directional rim + top sheen — zero extra `RenderNode`s per icon, guaranteed smooth 120 fps scrolling on heavy pages.
    5. **Compatibility Fallback:** Automatically respects Nubia's `BubbleTextView` scale/alpha animations (`getScaleX`, `getAlpha`) and skips views whose icon already carries an opaque square plate unless the user explicitly enables forced glass backing.

### S3. Paired Studio Projects (`SavedProject` + `GlassConfig`)
- Extend `SavedProject` (`:core-porter` -> `ProjectStore`) with backward-compatible optional fields:
  - `glassConfigJson: String? = null` (or embedded `JSONObject` `"glassConfig"`)
  - `glassIconMode: GlassIconMode = GlassIconMode.OFF`
  - `paletteSyncEnabled: Boolean = false`
- Keep `ProjectStore.VERSION = 1` because `fromJson` falls back to defaults for any missing keys (`v1.4` projects load unchanged).

---

## 3. Master Task Board & Phase Execution Plan

Legend: `[ ]` Todo · `[~]` In Progress · `[x]` Done · `[!]` Blocked

| ID | Phase & Task | Recommended Agent / Tier | Parallel Group | Allowed Paths | Status | Verification / Notes |
|---|---|---|---|---|---|---|
| `P0-1` | Merge `remotes/themeporter/master` (`6c8538a`) into integration branch preserving git history (`theme-porter/` or root layout prep) | **Tier 2** — Codex Medium or Claude Sonnet 4.6 | Seq (first) | Root `.git` merge, `theme-porter/` (staging) | `[x]` | Merged on `agent/nebula-theme-studio-plan` (`5c7cfda`); screenshots excluded |
| `P0-2` | Import `docs/NEBULA_THEME_FORMAT.md` into `docs/` and reconcile `docs/HANDOFF.md` links | **Tier 3** — Haiku 4.5 / Codex Low | Seq after `P0-1` | `docs/` | `[x]` | `docs/NEBULA_THEME_FORMAT.md` & `docs/release-notes/*.md` tracked (`5c7cfda`) |
| `P1-1` | Create 4-module Gradle skeleton (`settings.gradle.kts`, root `build.gradle.kts`, Gradle 9.5 + AGP 9.x + Kotlin 2.3.20, `:core-glass`, `:xposed-hooks`, `:core-porter`, `:app`) | **Tier 1** — Codex High or Claude Opus 4.6 | Seq (critical foundation) | `settings.gradle.kts`, `build.gradle.kts`, `gradle/`, `*/build.gradle.kts` | `[x]` | Gradle 9.5 + AGP 9.3.2 + Kotlin 2.3.20 resolve all 4 modules |
| `P1-2` | Relocate `dev.nebula.glass.*` non-UI into `:core-glass`, `dev.nebula.glass.hook.*` into `:xposed-hooks`, and `nebulaThemePorter` core/build/source/storage into `:core-porter` | **Tier 2** — Codex Medium | After `P1-1` | `core-glass/`, `xposed-hooks/`, `core-porter/` | `[x]` | `SourceFiles` opened; `xposed-android/` retired; 10 `:core-porter` test suites pass (60 tests, 0 fail, 1 stock skip) |
| `P1-3` | Migrate identity to `com.nathanhanapps.nebulathemestudio` (`GlassSettings.PKG`, `LayoutProvider` authority, signature permission, `assets/xposed_init`, `res/values/scope.xml`, legacy `SettingsStore` JSON import) | **Tier 1** — Codex High | After `P1-2` | `core-glass/GlassSettings.kt`, `app/src/main/AndroidManifest.xml`, `app/src/main/.../LayoutProvider.kt`, `app/src/main/.../SettingsStore.kt` | `[x]` | `aapt2 dump badging` verified `com.nathanhanapps.nebulathemestudio`, no `INTERNET` permission |
| `P1-4` | **Phase 1 Gate:** R8 `proguard-rules.pro` (`xposed_init` `-keep`), `res/raw/keep.xml` (`@array/scope`), dependency-isolation check, release APK verification | **Tier 1** — Codex High / Opus 4.6 | Gate after `P1-3` | `app/proguard-rules.pro`, `app/src/main/res/raw/keep.xml` | `[x]` | `testDebugUnitTest assembleDebug assembleRelease` passed (3m 15s); `apkanalyzer` confirmed all 15 `xposed_init` classes; `aapt2` confirmed `@array/scope`; overlays/fonts `STORED`; zero `androidx.*` in hooks & zero `xposed.*` in `:app`/`:core-porter` |
| `P2-1` | Build unified `StudioTheme` + 3-tab Compose navigation shell (**Studio**, **Theme & Icons**, **Liquid Glass**) + rootless Vector-inactive UX banner | **Tier 2** — Claude Sonnet 4.6 | **Parallel A** (after `P1-4`) | `app/src/main/java/.../ui/theme/`, `app/src/main/java/.../ui/StudioApp.kt`, `MainActivity.kt` | `[x]` | `StudioTheme`, `StudioApp`, `StudioOverviewScreen` built & verified in `assembleDebug` / `assembleRelease` |
| `P2-2` | Migrate `SettingsActivity.kt` (`Glass` & `Apply to` tabs) into Compose (`GlassStudioScreen`, `GlassApplyScreen`) with `AndroidView` hosts for `PreviewStage` & `InkPicker`; keep `MODULE_SETTINGS` intent filter | **Tier 2** — Claude Sonnet 4.6 | **Parallel A** (after `P2-1`) | `app/src/main/java/.../ui/glass/`, `app/src/main/java/.../glasspreview/` | `[x]` | `GlassStudioScreen` + `GlassViewModel` + `SettingsActivity` `activity-alias` verified (`aapt2` + release DEX) |
| `P2-3` | Update bilingual strings (`values/strings.xml`, `values-zh-rCN/strings.xml`, `Strings.kt` consolidation) | **Tier 3** — Haiku 4.5 / Codex Low | After `P2-2` | `app/src/main/res/values*/strings.xml` | `[x]` | Bilingual `values` + `values-zh-rCN` + `Strings.kt` verified with `lintVitalRelease` clean |
| `P3-1` | Implement `StudioPaletteSync` in `:core-glass` (extract `StudioPalette` from `Bitmap` / `GeneratedWallpaper` / system colors -> Light & Dark `GlobalStyle` + Porter tints) + JUnit tests | **Tier 2** — Codex Medium | **Parallel B** (after `P1-4`, disjoint from `P2-*`) | `core-glass/src/main/.../StudioPaletteSync.kt`, `core-glass/src/test/...` | `[x]` | `StudioPaletteSync` + 4 JUnit tests in `StudioPaletteSyncTest` pass |
| `P3-2` | Extend `ProjectStore` (`SavedProject`) to persist paired `glassConfig`, `glassIconMode`, and `paletteSyncEnabled` + Studio UI wiring | **Tier 2** — Codex Medium | After `P3-1` & `P2-1` | `core-porter/src/main/.../storage/ProjectStore.kt`, `core-porter/src/test/...`, `app/.../PorterViewModel.kt` | `[x]` | 10 JUnit tests in `ProjectStoreTest` pass; paired apply & Studio wiring verified |
| `P4-1` | Implement shared `GlassIconPlate` (`:core-glass`) & CPU `GlassPlateRenderer` + Mode A `.zmtp` baked Glassify pipeline in `FixedIconArt` / `ThemeBuilder` + unit tests | **Tier 1** — Claude Opus 4.6 (optics) + **Tier 2** Codex Medium (tests) | After `P1-4` | `core-glass/.../GlassIconPlate.kt`, `core-porter/.../render/`, `core-porter/.../build/ThemeBuilder.kt` | `[x]` | `GlassIconPlate` + `FixedIconArt` + `ThemeBuilder` verified across 64 passing unit tests + `assembleRelease` |
| `P4-2` | Add Glassify Icons UI controls & live preview in Compose **Theme & Icons** tab + verify fixed-PNG alpha rendering on NX733J `com.zte.beautify` | **Tier 2** — Claude Sonnet 4.6 + Device | After `P4-1` & `P2-1` | `app/src/main/java/.../ui/porter/`, `core-porter/.../render/` | `[~]` | UI + engine complete; awaiting NX733J `com.zte.beautify` visual check |
| `P5-1` | Extend `Surface.APP_ICONS` in `:core-glass` + `PreviewStage` 7th tile + `.zmtp` "Xposed Live Glass" foreground-only export option in `:core-porter` | **Tier 1** — Codex High / Opus 4.6 | After `P4-1` | `core-glass/GlassSettings.kt`, `core-glass/Looks.kt`, `app/.../Previews.kt`, `core-porter/...` | `[x]` | `Surface.APP_ICONS`, `IconPreview` (`PreviewStage` 7th tile), auto-enable on `XPOSED_LIVE`, 65/65 tests + `assembleDebug` pass |
| `P5-2` | Implement `:xposed-hooks` `LauncherIcons.kt` (`BubbleTextView.onDraw` + `WallpaperBackdrop.sharedBlurred` `LensGlass` + zero-RenderNode `GlassSkin` toggle), register in `xposed_init`, drop trace hooks in release | **Tier 1** — Claude Opus 4.6 | After `P5-1` | `xposed-hooks/.../LauncherIcons.kt`, `app/src/main/assets/xposed_init` | `[x]` | `LauncherIcons.kt` registered in `xposed_init` (trace hooks removed); all 13 entry points kept in `app-release-unsigned.apk` via `apkanalyzer` |
| `P6-1` | NX733J Device Validation: Vector scope enable, `logcat -b crash` clean, `FLICKER_PLAYBOOK.md` (`luma.sh` range < 0.2), `dumpsys gfxinfo` 24-icon scroll benchmark (`LensGlass` vs `GlassSkin` vs stock) | **Tier 1** — Coordinator + Device | After `P5-2` | `docs/HANDOFF.md` | `[~]` | Reorganized APK (`nebulaColorize` icon restored) installed & verified crash-free on NX733J `320146880841`; awaiting user Vector module tick + visual confirmation |
| `P6-2` | Rootless smoke test: disable module in Vector / fresh non-root profile, verify `.zmtp` Glassify build, `PreviewStage`, and `Restart apps` graceful fallback | **Tier 2** — Codex Medium + Device | After `P6-1` | `app/` | `[x]` | Installed on NX733J without Vector enabled; `.MainActivity` & `SettingsActivity` alias launched (`502 ms`/`0 ms`), PID `15868` running, zero crashes in `logcat -b crash` & `files/crash/` |
| `P6-3` | Update `.github/workflows/release.yml` for unified APK output path, bump version (`v2.0.0-studio` or `v1.5.0`), final `docs/HANDOFF.md` sync | **Tier 3** — Codex Low / Haiku 4.5 | Final | `.github/workflows/release.yml`, `docs/HANDOFF.md`, `docs/MERGE_PLAN.md` | `[x]` | `versionName = "2.0.0"`, `test-release.yml` & `release.yml` aligned, `testDebugUnitTest assembleDebug assembleRelease` passed (65 pass, 1 expected skip), `docs/HANDOFF.md` synced |

---

## 4. Safe Parallel `git worktree` Lanes

Never run two agents in the same checkout. After **Phase 1 Gate (`P1-4`)** passes, these lanes have completely disjoint `Allowed Paths`:

- **Lane A (Compose UI — Claude Sonnet 4.6):** `git worktree add ..\nts-ui -b agent/p2-compose-ui` -> owns `app/src/main/java/.../ui/` and `app/src/main/res/`.
- **Lane B (Palette & Storage — Codex Medium):** `git worktree add ..\nts-palette -b agent/p3-palette-sync` -> owns `core-glass/.../StudioPaletteSync.kt` and `core-porter/.../storage/`.
- **Lane C (Glassify Optics — Opus 4.6 / Codex High):** After `P3` merges, `git worktree add ..\nts-glassify -b agent/p4-glassify` -> owns `core-glass/.../GlassIconPlate.kt` and `core-porter/.../render/`.

---

## 5. Known Technical Pitfalls & Guardrails

1. **R8 Stripping Xposed Entry Points:** `nebulaThemePorter` uses `isMinifyEnabled = true` and `isShrinkResources = true`. Without explicit `-keep` rules for `xposed_init` classes and `tools:keep="@array/scope"`, a release APK compiles fine and silently fails in Vector/LSPosed. Always inspect the built release APK in `P1-4` and `P5-2`.
2. **Host Process `R.*` Crash:** Any `dev.nebula.glass.*` file touched by `:xposed-hooks` runs inside SystemUI/Launcher/MiBoard. Never move `Previews.kt` or string/drawable `R.*` lookups into `:core-glass`.
3. **Nubia Launcher Fixed-PNG Alpha Handling:** Variable-shape `_back` layers with partial alpha blended onto black on NX733J (`docs/NEBULA_THEME_FORMAT.md`). Test a translucent Mode A fixed PNG early in `P4-2`; keep the `wallpaperTonedBackdrop` composite fallback ready if needed.
4. **28-Icon `RenderNode` Budget:** A single launcher screen holds 20–28 app icons. `LauncherFolders.kt` proved live 36 px GPU blur per tile raised p50 from 5 ms to 14 ms, whereas sampling `WallpaperBackdrop.sharedBlurred` (`blurRadiusOverride = 0f`) kept p50 at 15 ms (vs 18 ms stock). `LauncherIcons.kt` MUST default to `sharedBlurred` or zero-RenderNode `GlassSkin`, never live per-icon GPU blurs.
5. **SystemUI `ViewState` / `removeView` Flicker:** Any future work touching SystemUI/lock-screen hooks must follow `docs/FLICKER_PLAYBOOK.md` and verify with `docs/tools/luma.sh` (stationary range < 0.2).
6. **Broadcast & Authority Rename:** Changing `applicationId` to `com.nathanhanapps.nebulathemestudio` changes `GlassSettings.PKG`, `GlassSettings.PERMISSION`, `GlassSettings.ACTION`, `GlassSettings.LAYOUT_AUTHORITY`, and shell debug broadcast actions (`DOCK`, `FOLDER`, `POPUP`, etc.). Update all hooks, manifest permissions, and `docs/HANDOFF.md` together in `P1-3`.
7. **ZTE Gallery & System Stems:** Never break `IconPlanner`'s single-stem reservation rule for assigned ZTE system apps (`com_android_gallery3d-com_android_newgallery_NewGallery.png`).
