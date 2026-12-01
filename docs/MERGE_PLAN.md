# Nebula Theme Studio — Combine & Architecture Plan

- **Status (2026-12-02):** **Phase R (Reshaper Reforge) in progress (latest: `R11` round 7, lock screen) — supersedes the `.zmtp` builder parts of `P2`–`P5`.** See Section 0. Sections 1–5 are kept as history; where they conflict with Section 0, Section 0 wins.
- **Previous status:** Code & Automated Verification Complete (`P0`–`P6`) — Installed on NX733J, Awaiting On-Device Visual Confirmation (`P4-2`, `P6-1`)

---

## 0. Phase R — Reshaper Reforge (current direction)

**Product change (user decision, 2026-12-01):** Nebula Theme Studio is an **Xposed-powered NebulaAIOS UI reshaper**, not a theme builder.

- **Removed:** the offline `.zmtp` builder/exporter, gradient wallpaper generator, `ProjectStore` projects, rootless mode, and **Baked Glass (烘焙玻璃 / `GlassIconMode.BAKED_ZMTP`, `GlassIconPlate`)**. Vector/LSPosed is required. `:core-porter` remains only as the **icon source parser**.
- **iOS-style home screen icons, applied live in the launcher:** appearances **Default · Dark · Clear · Tinted**, each with **Auto / Light / Dark** variants; tint colour for Tinted; optional icon source (**installed icon pack APK**, **icon pack APK file**, **MIUI/HyperOS `.mtz`**, **Nubia `.zmtp` file or installed Nubia theme**). Apps not covered by the source are restyled from the launcher's own icon.
- **Edited on the home screen itself**, like the lock-screen editor: long-press the home screen → Nebula row → an in-launcher Liquid Glass sheet with appearance, variant, and tint controls that restyles the real icons live, with Done/Cancel.
- **The app is the settings hub:** module status, Home screen icons (source + style + "Edit on home screen"), global Liquid Glass look, per-part glass (Notification centre, Control centre, Lock screen, Home widgets, Widget board, Dock, Folders, Long-press menu) with toggles, and Backup/Restore.

### R.1 Data flow

```
 app (:app + :core-porter)                         launcher process (:xposed-hooks + :core-glass)
 ───────────────────────────                       ──────────────────────────────────────────────
 Source (APK / .mtz / .zmtp)                        LauncherIcons
   └ IconSetWriter → files/iconsets/<id>/             ├ BubbleTextView.setIcon  → remember Bitmap → ComponentName
        index.json  (component → layer files)         ├ FastBitmapDrawable.drawInternal(Canvas,Rect) [found by signature]
        <stem>.png  [+ <stem>_fg.png, _bg.png]         │     → IconComposer.render(layers, IconStyle) (cached, off-thread)
   LayoutProvider.openFile (launcher-only)  ◀──────── ├ Clear: Liquid Glass plate behind glyph (existing LensGlass/GlassSkin path)
 GlassConfig.icons (IconStyle JSON) ─ prefs+broadcast ▶ └ IconEditor overlay (long-press home) → LayoutProvider CALL_SAVE_ICONS
```

- `IconStyle` lives in `GlassConfig` (exported/imported with everything else).
- `IconComposer` (`:core-glass`, framework-only) is shared by the app preview and the hook, so what the app shows is what the launcher draws.
- Glyph extraction: use real layers when the source has them (`.zmtp` `_front`/`_back`, adaptive icons); otherwise estimate the plate colour from the icon rim and key it out (`GlyphMath`, pure Kotlin, unit-tested).

### R.2 Task board

| ID | Task | Allowed paths | Status | Verification / Notes |
|---|---|---|---|---|
| `R0` | Record the reforge plan (this section) | `docs/MERGE_PLAN.md` | `[x]` | — |
| `R1` | Remove the exporter, Porter UI, projects, baked glass (`GlassIconPlate`, `GlassIconMode`) | `app/`, `core-porter/`, `core-glass/` | `[x]` | Deleted `ThemeBuilder`, `IconPlanner`, `IconArt`, `PreviewRenderer`, `ProjectStore`, `NebulaSpec`, `ThemeArchive`, `ThemeXml`, `GrayscaleCurve`, overlay APK assets, `PorterScreens`/`PorterViewModel`, `StudioOverviewScreen`, `DebugBuildActivity`, `GlassIconPlate` + 8 exporter test suites. Kept `ZteSystemApps` (aliases), `SafeXml` split out. |
| `R2` | `IconStyle` + `GlyphMath` + `IconComposer` in `:core-glass` + JUnit | `core-glass/` | `[x]` | `GlyphMathTest` 9/9 pass (keying, gradient plate, glyph-only, busy-art fallback, dark flip, brand colour, mono, HSL, config round trip). |
| `R3` | `ZmtpSource` + installed-theme discovery + `IconSetWriter` in `:core-porter` | `core-porter/` | `[x]` | Compiles; parser suites 11/11 pass. `NubiaThemes` scans shared-storage folders only (Themes app's private downloads unknown — R8 item 7). No unit test for `IconSetWriter` yet (needs `android.graphics`). |
| `R4` | `LauncherIcons` rewrite: per-component restyle at draw time + Clear glass plate | `xposed-hooks/` | `[x]` code | Hooks `BubbleTextView.setIcon` (named), `FastBitmapDrawable` `(Canvas, Rect)` draw method + `BitmapInfo` Bitmap field + Paint field (by signature/type, logged at install). `IconRestyler`: single background thread, 40-entry analysis LRU, 24 MB render LRU, last-bitmap hold to avoid flashes. Device check pending (R8). |
| `R5` | In-launcher `IconEditor` (long-press home entry, live preview, Done/Cancel → provider) | `xposed-hooks/`, `app/.../LayoutProvider.kt` | `[x]` code | Entry row added to `OptionsPopupView`'s static options list (found by signature); also opened by `ACTION_EDIT_ICONS` broadcast from the app. `LayoutProvider`: `saveIcons` (launcher only) + read-only `openFile` for `iconset/<id>/<n>.png|index.json` (launcher or self). Device check pending (R8). |
| `R6` | New Compose settings hub (Home, Icons, Liquid Glass, Parts, Backup) | `app/` | `[x]` | `StudioApp` page stack (Home → App icons / glass look per part), `HomeScreen`, `IconsScreen`, `IconsViewModel` (real-app preview through `IconComposer`), shared `SettingsStore.of`, dynamic colour, zh strings added to `Strings.kt`. |
| `R7` | Gate: `testDebugUnitTest assembleDebug assembleRelease`, `xposed_init` keep check | — | `[x]` | 2026-12-01: `.\gradlew.bat testDebugUnitTest assembleDebug assembleRelease lintVitalRelease` pass; 24 tests 0 fail; `apkanalyzer` finds all 13 `xposed_init` classes + `IconEditor`, `IconRestyler`, `LayoutProvider`; boundary greps clean; `git diff --check` clean. Not committed. |
| `R8` | NX733J: hook discovery logs, editor flow, 4 appearances, scroll gfxinfo | device | `[~]` | 2026-12-01 on `320146880841`: all hooks resolve (`u1.o`/`c`/`h`/`a`/`g`, `z.G`, `MenuContainer` ×4); Default/Dark/Clear/Tinted live incl. folder previews and dock; edit-mode **图标** button + app button open the editor; Cancel reverts, Done persists; icon pack import 149/149 at stock size; crash buffer empty. Fixed on device: padded 149 px bitmaps (icon = px 36–112), folder-preview ownership (`ItemInfoWithIcon.newIcon` hook), Clear plate offset (`paddingTop`), busy-icon blobs (contrast mono). Folders use a rim glow, no glass (user request). Open: Clear paging p90 53 ms vs 42 ms Default (+44 MB PSS); `.mtz`/`.zmtp` imports and Themes app storage not yet tried; app preview Phone icon blank and Clear plates tinted peach. |
| `R9` | iOS 26 look rework from user reference shots: Clear = whole-icon brightness as white opacity on frosted glass; Tinted = deep→pale two-tone; Dark = black plate + brand-coloured glyph (light-plate flat icons kept); baked Liquid Glass bezel on all; real adaptive layers for stock icons; `IconSegmenter` force separation (k-means Lab background model, region growing, matting) for icon packs | `core-glass/`, `xposed-hooks/`, `app/` | `[x]` | 2026-12-01: 32 unit tests pass (`IconSegmenterTest` 6). On NX733J: Clear/Dark/Tinted match the reference shots on workspace, dock, large and small folders; fixed folder-preview glass-on-glass (Nubia snapshots icons with software canvases; styled draw now skipped there) and dark discs (live lens no longer drawn inside folder containers). Crash buffer clean. |
| `R10` | Icon shape & size: `IconShape` (corner Nubia's / 0–50 %, G2 continuous corners via `SmoothCorners`, size 70–130 %) applied to every appearance incl. Default (flat icons back-filled with their plate colour), live Clear lens clipped to the same outline; App icons page + launcher editor sliders. Tint hue stored in `IconStyle.hue` so saturation never moves it (user-reported bug) | `core-glass/`, `xposed-hooks/`, `app/` | `[~]` | 2026-12-01: gate passes (37 tests, `SmoothCornersTest` 5); installed on NX733J, hooks resolve, crash buffer clean. On-device visual check of the sliders pending (phone in use). |
| `R11` | `docs/seenbugs.md` fixes: (1) folder 添加 tile drew another app's icon, oversized (Nubia calls `setIcon` before `setItemInfo`, so the recycled view's old tag owned the new bitmap; owners now set from `newIcon` / `setItemInfo`, `theme.folder.add` left stock); (2) widget height split into Space above / Space below (`Shapes.widgetTop/Bottom`, `WidgetTweak.top/bottom`, old height migrates as half each); (3) dock panel centred on the icons' real drawn bounds through view transforms + X/Y offset sliders; (4) card drop shadow hidden under glass (black edges); (5) app icon preview draws the Clear plate in the App icons glass look and re-renders on glass edits; (6) Tinted glyph gets its own hue / saturation (`IconStyle.glyphTint`, app + launcher editor); (7) lock-screen glass sampled Nubia's stale `depth_background_wp_*` crop (previous wallpaper): crop now used only when it matches the lock wallpaper (thumbnail diff 63 stale vs 33–37 matching), shortcuts redraw when the backdrop lands; (8) Refraction / Dispersion now shown for every part and applied to notification / control-centre panels via `GlassSkin` bevel band + rim fringe | `core-glass/`, `xposed-hooks/`, `app/` | `[~]` | 2026-12-02: `testDebugUnitTest assembleDebug` pass; `git diff --check` clean; installed on NX733J `320146880841`, all hooks install, `setItemInfo` hook found, crash buffer empty; lock screen verified on device (cards, clock, shortcuts refract the real wallpaper; no card shadow band). User confirmed on device: 1, 5, 6. Round 2 (2026-12-02): widget Space above / below now -30..30 dp with the 31 notch = default (`Shapes.EDGE_DEFAULT`, new keys `widgetSpaceTop/Bottom`, `spaceTop/Bottom`; earlier keys migrate); in-launcher `DockEditor` (edit-mode bar 程序坞 button, or app Dock page > Edit on home screen): drag to move, handles for width / height, Done saves via `LayoutProvider` `saveDock`; panel optics made visible (bevel band + red/blue rim fringe), seen on the control centre tiles on device. `testDebugUnitTest assembleDebug` pass, installed, hooks active, crash buffer empty. Round 3: the panel bevel/fringe was rejected by the user and removed (GlassSkin back to HEAD); notification cards and control-centre tiles now use the lock cards' refractive lens (`drawPanelLens`: pre-blurred home wallpaper + panel dim as backdrop, no per-card GPU blur, re-recorded when a card moves) whenever the home screen is the top task; over an app and for heads-up cards the frosted skin stays (SystemUI cannot sample another app's window). Verified on NX733J: shade cards and control-centre tiles over home refract the wallpaper; crash buffer empty. Round 4 (seenbugs 9-12 + icon sizes): drag previews restyled (software draws skip only folder snapshots) and a per-app last-render fallback stops stock flashes while a new bitmap renders; `GlassOutline` thin dark ring outside every glass shape (LensGlass, GlassSkin st paths, restyled icons) with Outline strength / thickness in the look; icon glyph ring (`IconStyle.glyphOutline*`, follows the App icons look by default); iOS-drafted Light / Dark defaults (`GlobalStyle.ios`) for new installs and Reset look; standard icon box (most common launcher box) so full-bleed art (QQ邮箱) and clone-badged icons get the same plate; shortcuts restyle from their own art (Vector opened through a shell package rendered blank). Build + tests pass, installed, hooks load, crash buffer empty. Not yet checked on device: all of round 4 visually, DockEditor flow, negative widget space. Round 5: outline off by default (strength 0, thickness 0 = off), iOS presets keep the white edge; notification / control-centre lens now refracts a capture of what is behind the panel (`ScreenCapture.captureDisplay` via `DisplayManager.getDisplayToken`, panel windows excluded, half size, pre-blurred once, taken each time a panel opens), over apps too; wallpaper fallback over home when capture fails. Verified on NX733J: capture 304x672 logged, control-centre tiles refract the app behind, crash buffer empty. Round 6: panel capture runs continuously while a panel is open (one at a time, target 16 ms), quarter size, kept as a hardware bitmap and blurred once on the GPU in a shared RenderNode (`PanelBlur`); the first CPU copy+blur version measured 69.5 ms/capture (capture 6.3, copy 21.3, blur 40.3), the GPU version 6.8-7.4 ms (~58 captures/s). SystemUI with the control centre open over a scrolling app: 600 frames / 10 s, p50 15 ms, p90 19 ms, p99 27 ms, 9.5 % janky; crash buffer empty. Round 7 (2026-12-02, lock screen): (a) thin clock "9" filled in: `ClockFace` thinning goes through `Path.op` (even-odd output, unordered contours) and was appended to a winding path; glyphs are now unioned; (b) clock edge: text lens rim/hairline now directional like `GlassLensRenderer` (no constant all-round line), inner shadow removed (the 浮雕 look), look's outline ring drawn around the clock shape; seen flat on device; (c) the swipe-left lock magazine does not set the wallpaper (`wallpaper_lock` unchanged, pictures shown by SystemUI's `MFVKeyguardPlayer.apk` plugin `com.zte.mfvkeyguard.lockView.CustomImageView`): `WallpaperBackdrop` (lock) now draws visible magazine pages live at their screen position/alpha and redraws glass when they move or change (hook `ImageView.setImageDrawable` in `KeyguardText`). Not yet seen working on device: needs a swipe-left test. (d) stacked lock-card flicker: on notification refreshes the card behind was drawn for one frame at stock Z / scale / alpha, i.e. on top of the front card (luma jumps at 2.6 / 4.6 / 9.0 / 39.6 s in a 40 s capture, wallpaper and magazine alike). Nubia sets these straight on the view outside `applyToView`; `DeckLock` now pins decked rows at `View.setTranslationZ/ScaleX/ScaleY/Alpha` (front cards Z only, peeking cards all four; our writes pass via `DeckLock.writing`). Re-measured 40 s: 3,173 stock writes pinned (Z 1,848, alpha 945, scale 190+190), 0 flicker frames, crash buffer empty. Magazine live glass confirmed on device (clock and cards refract the picked picture). `decktrace` now also logs restore paths and pins. `testDebugUnitTest assembleDebug` pass, crash buffer empty, `git diff --check` clean. Not committed. |
| `R12` | Hub split into two tabs (user request): **Switches** (module status, part on/off, backup) and **Style** (real app icon preview + App icons, shared glass look, each part's look); the fake App icons tile (`IconPreview`) removed from the glass preview grid and the App icons glass page now shows the real `IconsViewModel` preview; duplicate "Icon corner" (unused by the launcher; `IconShape` corner lives on App icons) removed | `app/`, `core-glass/.../Strings.kt` | `[~]` | 2026-12-02: `testDebugUnitTest assembleDebug` pass; installed on NX733J `320146880841`. Visual check on device pending. Not committed. Round 2: editor chrome (lock-screen editor bars, launcher icon editor sheet, dock editor bar) now drawn in the app-wide Glass look (`GlassSettings.shared`, global look of the active Light/Dark preset) instead of the Lock screen / Widget board part looks or fixed fills. `DockEditor`: no free drag; top / bottom handles move only their own edge (pad ± offset in 2 dp steps, other edge fixed); left / right linked (symmetric width); new corner handle on the top-right arc (0..60 dp, Pill at half height; Reset → Nubia's); `saveDockNow` now also stores `dockCorner`. Build + tests pass, installed, launcher + SystemUI restarted, all hooks installed, crash buffer empty. Dock editor / lock editor not yet tried by hand on device. Round 3: Tinted icons get **Tint intensity** (`IconStyle.tintIntensity` 0..100, default 100; `IconComposer.render(intensity)` draws the Default render and the tinted one over it at that alpha; in `renderKey`; App icons page slider + launcher `IconEditor` "Tint" bar). Hub tabs reordered: 外观调整 (Style) first and default, 开关 renamed 设置 (Settings). Build + tests pass, installed, launcher + SystemUI restarted, 8 hook groups installed, crash buffer empty. Round 4: `.zmtp` file and "Nubia themes on this phone" sources removed from App icons (both failed to read on device; user decision), with the all-files-access request they needed; new explicit **Current theme icons** source (no replacement: the icons of the theme applied in the Themes app, restyled; ticked when no source is set, tapping it removes an imported set). `ZmtpSource` / `NubiaThemes` stay in `:core-porter`, unused by the UI. Build + tests pass, installed. Round 5: per-widget corners in the launcher's Widget settings dialog: `WidgetTweak.corner` (`CORNER_FOLLOW` = Home widgets corner, else Nubia's / 0..60 dp / Pill; "Follow all widgets' corner" switch + slider) applied through `WidgetTweak.style()` to the card glass, and `WidgetTweak.innerCorner` (element's own / 0..60 dp / Pill) overriding inner glass pills in `drawInner`; `refresh` redraws the widget's views so the inner change previews live. Build + tests pass, installed, launcher restarted, widget card + inner glass hooks active, crash buffer empty. Dialog not yet used by hand. Dark-mode report: stored Dark preset is stale (tinted `#F26838` 48 %, palette edge/glow, outline 100 % / 1.2 dp — also rings every icon glyph via `glyphOutlineFollows`); no code fault found. Fixed on device per user choice: Dark preset = copy of Light (incl. per-part looks / follow), shared tint same hue 130°, saturation ×0.8 (#B0C8B4 → #B5C8B8), intensity 8 → 12 %; written to the module prefs, app force-stopped, launcher + SystemUI restarted; lock screen in dark mode verified (no orange, no outline). Round 6: home clock widget 浮雕 edge: `GlassTextHost.draw` built the glass glyph mask from the TextView's own paint, including Nubia's text shadow layer (baked in as a dark offset rim); the mask paint now always drops the shadow layer, and the look's outline ring is drawn around the glyphs as on the lock clock (`drawShape`). Applies to every text-glass caller (home clock, lock date / text). Build + tests pass, installed, launcher + SystemUI restarted, clock hook installed, crash buffer empty; not yet seen on device (screen covered). |
| `R13` | Release **v1.0.0** (`versionName 1.0.0`, `versionCode 1`): branch `nebula-theme-studio` on `themeporter` (GitHub), tag `v1.0.0`, GitHub release with the APK signed locally with `key1` (`NebulaThemePorterKey/key11`, cert SHA-256 `c3ec78c2…83d890db`); notes `docs/release-notes/v1.0.0.md`. Commit marked `[skip ci]` so the tag push does not also run `release.yml` | `app/build.gradle.kts`, `app/proguard-rules.pro`, `docs/` | `[x]` | 2026-12-02: `testDebugUnitTest assembleRelease lintVitalRelease` pass; R8 needed `-dontwarn android.app.AndroidAppHelper` (Xposed API jar, compileOnly); `apksigner verify` OK with the key above; `aapt2`: `com.nathanhanapps.nebulathemestudio` 1.0.0, no `INTERNET`; `apkanalyzer`: all 13 `xposed_init` classes kept; boundary greps clean (only framework `android.R` in hooks); `git diff --check` clean. |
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
