# Nebula Theme Studio / 星云Studio Handoff

Unified handoff for **Nebula Theme Studio** (Chinese display name: **星云Studio**, `v2.0.0`, combining `nebulaColorize` + `nebulaThemePorter`). Start with `AGENTS.md` and `docs/MERGE_PLAN.md`. Per-surface engineering details, measurements and gotchas are in [LIQUID_GLASS_PORT.md](LIQUID_GLASS_PORT.md); `.zmtp` archive & icon naming contracts are in [NEBULA_THEME_FORMAT.md](NEBULA_THEME_FORMAT.md).

## Current Handoff State

- **Git Branch:** `agent/nebula-theme-studio-plan` (local commits cleanly separate Phase 0, Phase 1, Stage 2 unified Compose/PaletteSync/Baked Glassify, Stage 3 live `LauncherIcons`/3-tab UI/restored icon, and `星云Studio` i18n handoff). Do not push until visual verification completes.
- **Completed (`P0`–`P5`, `P6-2`, `P6-3`):**
  - 4-module Gradle 9.5 + AGP 9.3.2 build (`:core-glass`, `:xposed-hooks`, `:core-porter`, `:app`) with R8 minification & resource shrinking (`app/proguard-rules.pro`, `res/raw/keep.xml`).
  - Reorganized 3-tab Jetpack Compose Studio (**Themes** with 4-tab `Icons` / `Wallpaper` / `Apps` / `Export` editor, **Liquid Glass**, **Apply & Sync**), restored `nebulaColorize` 3D rainbow adaptive launcher icon (`ic_launcher_fg.png` + `ic_launcher_bg.xml`), and Chinese branding **星云Studio**.
  - `StudioPaletteSync` (`:core-glass`) + paired `SavedProject` (`ProjectStore`).
  - Dual-path **Glassify Icons** (`BAKED_ZMTP` offline frosted `.zmtp` plates + `XPOSED_LIVE` foreground glyphs + `LauncherIcons.kt` `Surface.APP_ICONS` hook).
  - Automated gates passed: `.\gradlew.bat testDebugUnitTest assembleDebug assembleRelease --no-daemon` (65 unit tests passed, 1 expected `StockThemeRegressionTest` skip), `apkanalyzer` confirmed all 13 `xposed_init` classes in R8 DEX, `NX733J` (`320146880841`) rootless install & launch verified crash-free.
- **Remaining Visual Validation (`P4-2`, `P6-1`):**
  - Visually check the **星云Studio** launcher icon and 3-tab UI on NX733J.
  - Export and apply a **Baked Glass (.zmtp)** theme in `com.zte.beautify` to confirm fixed-PNG alpha translucency on Nubia's launcher (`P4-2`).
  - Enable **星云Studio / Nebula Theme Studio** in Vector (and untick legacy `nebulaColorize`), tap **Restart apps** in **Apply & Sync**, and visually check live Liquid Glass surfaces + optional **App icons** (`P6-1`).

## Identity & Modules

- **Application ID:** `com.nathanhanapps.nebulathemestudio` (offline, zero `INTERNET` permission, R8-minified + resource-shrunk release).
- **Root Gradle 9.5 + AGP 9.3.2 (4 modules):**
  - `:core-glass` (`dev.nebula.glass.*`): Pure Android SDK + AGSL optical renderer, `GlassSettings`, `Looks`, `StudioPaletteSync`, `GlassIconPlate`.
  - `:xposed-hooks` (`dev.nebula.glass.hook.*`): Xposed `IXposedHookLoadPackage` hooks (`compileOnly xposed:api:82`).
  - `:core-porter` (`com.nathanhanapps.nebulaThemePorter.*`): `.zmtp` / `.mtz` parser, `IconPlanner`, `FixedIconArt` (Baked & Live Glassify), `ThemeBuilder`, `ProjectStore`.
  - `:app` (`com.nathanhanapps.nebulathemestudio.*`): Unified Jetpack Compose + Material 3 3-tab Studio (**Themes** / **Liquid Glass** / **Apply & Sync**), `AndroidView` hosts (`PreviewStage`, `InkPicker`), `SettingsStore`, `LayoutProvider` (`com.nathanhanapps.nebulathemestudio.layout`), `assets/xposed_init`, and legacy `nebulaColorize` adaptive launcher icon.

## Surfaces (`Surface.*`)

The Vector scope in `app/src/main/res/values/scope.xml` (`tools:keep="@array/scope"` in `res/raw/keep.xml`) covers `com.zte.mifavor.launcher`, `com.android.systemui`, `com.zte.mfvkeyguard`, and `com.zte.mifavor.miboard`.

| Surface (`Surface.*`) | Host class | Hook | Default |
| --- | --- | --- | --- |
| App icons `APP_ICONS` | `BubbleTextView` (`0` workspace, `2` open folder, `5` hotseat) | `LauncherIcons.kt` | off (`LensGlass` over `sharedBlurred`, or `GlassSkin` featherweight toggle) |
| Folder tiles `FOLDER` | `TransformFolderIcon` / `X1.a` | `LauncherFolders.kt` | on |
| Long-press menu `POPUP` | `PopupContainerWithArrow` | `LauncherPopup.kt` | on, `native` shapes |
| Dock `DOCK` | `Hotseat` | `LauncherDock.kt` | off |
| Home clock widget `HOME_CLOCK` | `appwidget_text_time_mfvclr` / `_day_week_mfvclr` | `LauncherClock.kt` | on |
| App widgets `HOME_WIDGET` | `AppWidgetHostView` (`launcher3.widget.U`) | `LauncherWidgets.kt` | on |
| Widget board `WIDGET_BOARD` | `miboard` `contents.*Card` | `BoardGlass.kt` | on |
| Lock clock/date/lunar `LOCK_CLOCK` | `clock_view`, `date_view`, `lunar_date_widget_horiz` | `KeyguardText.kt` | on |
| Lock widgets `LOCK_WIDGET` | `#widget_background` | `KeyguardGlass.kt` | on |
| Lock shortcuts `LOCK_SHORTCUT` | `KeyguardAffordanceView` | `KeyguardGlass.kt` | on |
| Notification cards `NOTIFICATION` | `NotificationBackgroundView` | `SystemUiPanels.kt` | on |
| Control centre `CONTROL_CENTER` | `QSTileView*`, `QSDetail`, shade media panel | `SystemUiPanels.kt` | on |

*Trace hooks (`LauncherTrace`, `KeyguardTrace`, `BoardTrace`) remain in `:xposed-hooks` source for manual debugging and are omitted from `app/src/main/assets/xposed_init` for release.*

## Settings & Shell Overrides

- World-readable prefs (`xposedsharedprefs`) under `com.nathanhanapps.nebulathemestudio` + signature-protected broadcast (`com.nathanhanapps.nebulathemestudio.permission.SETTINGS`).
- `SettingsActivity` `<activity-alias>` preserves Vector's `MODULE_SETTINGS` and SystemUI lock-editor jump into **Liquid Glass**.
- Shell debug overrides (require `DUMP`):
```powershell
adb shell am broadcast -a com.nathanhanapps.nebulathemestudio.ICONS        --es mode glass|skin|stock|settings
adb shell am broadcast -a com.nathanhanapps.nebulathemestudio.DOCK         --es mode glass|raw|off|settings
adb shell am broadcast -a com.nathanhanapps.nebulathemestudio.FOLDER       --es mode glass|stock
adb shell am broadcast -a com.nathanhanapps.nebulathemestudio.POPUP        --es mode glass|stock --es style native|pill
adb shell am broadcast -a com.nathanhanapps.nebulathemestudio.KEYGUARD     --es mode glass|stock
adb shell am broadcast -a com.nathanhanapps.nebulathemestudio.KEYGUARDTEXT --es mode glass|stock
adb shell am broadcast -a com.nathanhanapps.nebulathemestudio.CLOCKWIDGET  --es mode glass|stock
adb shell am broadcast -a com.nathanhanapps.nebulathemestudio.DUMP
```

## Build & NX733J Device

- **Build (Windows PowerShell, from repo root):**
  ```powershell
  $env:JAVA_HOME = "$env:USERPROFILE\.gradle\jdks\jetbrains_s_r_o_-21-amd64-windows.2"
  .\gradlew.bat testDebugUnitTest assembleDebug assembleRelease --no-daemon
  ```
- **Target device:** `320146880841` (`NX733J`). Remember to run `adb shell setprop log.tag I` before hook log capture (`NebulaGlass`) and **always restore** `adb shell setprop log.tag S` afterward.
