# Nebula Theme Studio / 星云Studio Handoff

Unified handoff for **Nebula Theme Studio** (Chinese display name: **星云Studio**, `v2.0.0`, combining `nebulaColorize` + `nebulaThemePorter`). Start with `AGENTS.md` and `docs/MERGE_PLAN.md`. Per-surface engineering details, measurements and gotchas are in [LIQUID_GLASS_PORT.md](LIQUID_GLASS_PORT.md); `.zmtp` archive & icon naming contracts are in [NEBULA_THEME_FORMAT.md](NEBULA_THEME_FORMAT.md).

## Current Handoff State

- **Individual icon grid and curves (R24, 2026-12-13):** The individual-app picker is a four-column grid. Tap opens source selection; long-press opens a histogram-backed, non-destructive grayscale curve editor with point add / drag / removal, Reset, Cancel and Done. Curves live separately under `curves` in the icon-set index, keyed by exact component, and survive replacing or removing an automatic source and changing manual artwork. `IconRestyler` applies the curve to full and adaptive foreground bitmaps before `IconComposer.prepare`, also for stock icons; the source version invalidates prepared/rendered caches. The app's icon preview uses the same operation. Curves and icon files are not included in the existing settings-only backup. Debug/unit/release/lint gates pass. This build was installed on NX733J on 2026-12-13 and its SHA-256 matches the local APK; launcher and SystemUI were not restarted, and gestures and live rendering remain unverified.

- **Individual icon assignments (R23, 2026-12-13):** App icons → below Shape & size → Assign individual icons. Choose an installed launcher activity, then artwork from the current icon source, another installed icon pack, an APK, or an MTZ. Search and paged browsing are available; icon packs' `drawable.xml` contributes unmapped artwork. The new `overrides` object in `files/iconsets/<id>/index.json` maps exact components to existing numeric PNG filenames and takes precedence over automatic matches in `IconRestyler.SourceIndex` and the app preview. Assignments survive changing/removing the automatic source; resetting one reveals the automatic match. Source reference version increments to invalidate hook caches. Older imported sources without a usable source descriptor expose cached matched icons only. Settings JSON backups do not include icon image files. Device: debug APK installed on NX733J on 2026-12-13 and SHA-256 matches the local APK; launcher and SystemUI not restarted, and live behavior remains unverified.

- **Direction changed (2026-12-01, Phase R in `docs/MERGE_PLAN.md` Section 0):** the studio is now an **Xposed-powered NebulaAIOS UI reshaper**. The `.zmtp` builder/exporter, gradient wallpapers, `ProjectStore`, rootless mode and **Baked Glass** are removed; `:core-porter` only parses icon sources.
- **Git Branch:** `nebula-theme-studio` (latest release: `v1.1.1`, `versionCode 3`; see `R13`–`R17` in `docs/MERGE_PLAN.md`).
- **v1.1.1 lock-screen deck fixes (`R17`, 2026-12-04, `LockArrange.kt`):** peeking cards clipped to their visible strip below the front card (`DeckLock.Pin.clipTop` + `View.setClipBounds` hook intersecting Nubia's clipping) so text no longer shows through front glass; front cards pin `translationZ` only and never restore mid-entry-animation scale/alpha snapshots (fixes invisible media/leading cards); 2-card sets stack as front + 1 peeking card; unfolding bottom stack shrinks the clock only once unfolded cards reach it.
- **Done in code (R0–R7):**
  - iOS-style home-screen icons, live in the launcher: **Default · Dark · Clear · Tinted** with **Auto / Light / Dark** tone and tint colour (`IconStyle` in `GlassConfig.icons`).
  - Shared renderer `IconComposer` + pure `GlyphMath` (plate keying, Dark brand-colour glyphs, mono glyphs) in `:core-glass`; used by the app preview and the hook.
  - Icon sources: installed icon pack, icon pack APK, MIUI/HyperOS `.mtz`, Nubia `.zmtp` file or `.zmtp` found in shared storage (`ZmtpSource`, `NubiaThemes`). `IconSetWriter` writes `files/iconsets/<id>/index.json` + PNGs keyed by exact `package/activity`; `ZteSystemApps` aliases map other ROMs' names onto NebulaAIOS system apps.
  - `LauncherIcons.kt` rewritten (draw-time restyle, no icon-cache writes) + `IconRestyler.kt` (background render, LRU caches) + `IconEditor.kt` (in-launcher Liquid Glass sheet).
  - New Compose hub: **Home** (status, icon hero, glass look, parts with switches, backup) → **App icons** page and per-part **glass look** pages. Material You dynamic colour.
  - Gates: `testDebugUnitTest assembleDebug assembleRelease lintVitalRelease` pass (24 unit tests: 13 core-glass, 11 core-porter); all 13 `xposed_init` classes plus `IconEditor`/`IconRestyler`/`LayoutProvider` present in the release DEX.
- **NX733J results (R8, 2026-12-01):** hooks, editor (Nubia edit-mode **图标** button and the app button), all four appearances, icon-pack import and Cancel/Done verified on device; crash buffer clean. Measured paging (other glass parts on): Default p50 32 / p90 42 ms, 5.8 % janky, 422 MB PSS; Clear p50 34 / p90 53 ms, 11.6 % janky, 466 MB PSS.
- **Device facts learned:** launcher icon bitmaps are 149 px with the icon at px 36–112 (`IconComposer.contentBox` frames everything); empty-workspace long-press opens Nubia's edit mode (`com.android.launcher3.menu.MenuContainer`), not `OptionsPopupView`; Vector keeps the module prefs at `/data/misc/<uuid>/prefs/com.nathanhanapps.nebulathemestudio/glass.xml`.
- **iOS 26 look (R9):** `IconComposer` bakes the whole look into each icon bitmap (veil, glyph shading, Liquid Glass bezel), so folders and previews need no live glass; only workspace and dock icons outside folders get the live frosted lens. Stock icons use their real adaptive layers (read from the app's raw resources in the launcher process); icon-pack icons go through `IconSegmenter` when "Separate artwork from background" is on (default).
- **Launcher gotchas found (R9):** Nubia snapshots icons into new bitmaps with a software canvas for folder previews and registers them as icons again; never draw styled art into a non-hardware canvas. Icon views inside Nubia's large folders report the workspace display but are scaled; never put the live lens on views with a folder ancestor.
- **Later rounds (R9–R11):** iOS 26 icon look, icon shape & size, `docs/seenbugs.md` fixes, live display-capture lens for the shade and control centre, dock editor, and the lock-screen round below. Per-round details and measurements are in the `R9`–`R11` rows of `docs/MERGE_PLAN.md`.
- **Still open:** `.mtz` / `.zmtp` imports, where the Themes app stores downloaded themes, Clear jank budget, app preview (blank Phone icon, peach Clear plates).

### Lock screen session (2026-12-02, R11 round 7) — uncommitted

Four user reports, all on the NX733J lock screen. Installed build: `assembleDebug` + `testDebugUnitTest` pass, `git diff --check` clean, crash buffer empty after every SystemUI restart.

| Report | Cause | Fix (file) | Device status |
|---|---|---|---|
| Clock edge looks rigid / embossed (浮雕), ignores the glass look | Text lens drew a constant 0.22 hairline + 0.08 rim floor all round every digit, plus an inner shadow on the side away from the light; the look's outline ring was never drawn for text | `GlassText.kt` shader: rim and hairline follow the light lobes like `GlassLensRenderer`; `innerShadow = 0`. `GlassTextHost.drawShape` draws `GlassOutline` around the clock path when the look's outline > 0 | Seen flat (no emboss) on device |
| Thin clock "9" fills in | Boldness thinning uses `Path.op` (result meant for even-odd, contours unordered); it was appended to a path filled with the font's rule | `ClockFace.shape`: each glyph is unioned into the output (`out.op(glyph, UNION)`) so every glyph keeps its own fill | **Not yet seen** — needs a thin clock showing a 9 |
| Glass shows an old picture after swipe-left gallery pick | The swipe-left gallery (lock magazine) does **not** set the wallpaper: `wallpaper_lock` keeps its mtime. Pictures are `ImageView`s in SystemUI's own plugin `/data/user_de/0/com.android.systemui/files/MFVKeyguardPlayer.apk`, class `com.zte.mfvkeyguard.lockView.CustomImageView` (`analysis/work/MFVKeyguard_MFV` has a different package, `com.zte.lockscreen.base.lockView`) | `KeyguardText` hooks `ImageView.setImageDrawable` and registers views whose class ends in `.lockView.CustomImageView`; `WallpaperBackdrop.trackScene` / `drawScenes` (lock backdrop only) draws every visible page at its screen position, image matrix and effective alpha on top of the wallpaper, and a pre-draw check calls `changed()` once per frame when a page moves, fades or changes picture, so all lock glass re-records live | Confirmed: clock and cards refract the picked picture |
| Stacked notification flickers on refresh | On a refresh the card behind was drawn for one frame with stock Z / scale / alpha, i.e. on top of the front card. Nubia's stack animator sets these directly on the view, outside `ViewState.applyToView` (which was already re-applied) | `LockArrange.kt`: `DeckLock` pins decked rows at `View.setTranslationZ / setScaleX / setScaleY / setAlpha` (front cards: Z only, so swipe-dismiss still animates; peeking cards: all four). Our own writes pass through `DeckLock.writing { }` (wraps `arrange()` and `reapplyDeck`) | Fixed: 40 s capture, 3,173 stock writes pinned, 0 flicker frames (was ~1 per 10–15 s) |

**Not checked after the `DeckLock` change:** unlock animation, pulling the shade over the lock screen, unfolding the stack, swiping a card away. If any of them sticks, a pin is outliving the deck: check that `restoreStackedCards` / `unpin` ran (`decktrace restore…` lines).

**Diagnostics added:** `adb shell setprop debug.nebula.decktrace 1` now also logs `decktrace restore` / `restoreAll` and `decktrace pin <setter> stock=… -> deck=…`; `debug.nebula.blurtrace 1` logs per-card glass paths (`skip covered`, `skip hidden`). Always reset both to 0 and `log.tag S` afterwards.

**Measurement method used (docs/FLICKER_PLAYBOOK.md):** `screenrecord` 40 s, then per-frame `signalstats` YAVG on the peek strip (`crop=1000:40:110:1765`) and the card (`crop=1000:120:110:1640`) for the stack position in these runs; a flicker is a ±2 jump that returns on the next frame. Card y positions move with the lock layout, so re-pick regions from a screenshot first.

**User direction from this session:** the user wants lock glass rendered live, not from cached pictures. Display/layer capture (as used for notification and control-centre panels) cannot help here: the magazine, clock and cards are views in the same `NotificationShade` window, so capturing that layer includes the glass itself, and capturing below it only gets the wallpaper. An offered next step, not started: draw the magazine container's own RenderNode by reference instead of page bitmaps (picks up Nubia's parallax/fades; guard against glass inside that subtree; SurfaceView video pages stay invisible either way).

**Next steps:** (1) watch a thin-weight clock showing 9; (2) run the four interaction checks above; (3) decide on the RenderNode magazine path; (4) commit when the user has reviewed (only on this branch; never stage `docs/screenshots/`, `docs/reference/`, `analysis/`).

### Phase R device checklist (R8)

1. `adb shell setprop log.tag I`, open the launcher, and check `logcat -s NebulaGlass` for
   `icons: setIcon=true fbd=… drawInternal=… info=… bitmap=… paint=…` and `icons: options menu …`. Any `null` there means a signature lookup failed; nothing else in the icon feature will run. Restore `log.tag S` afterwards.
2. Long-press an empty spot on the home screen → **Home screen icons** row → editor sheet. Try all four appearances, tone, and tint drags; Cancel must restore, Done must persist across a launcher restart.
3. App → **App icons** → **Edit on home screen** must open the same sheet (broadcast `com.nathanhanapps.nebulathemestudio.EDIT_ICONS`, signature permission).
4. Import one source of each kind; icons from the source must replace the stock ones (folder previews and drag included). Compare icon size against stock icons: Launcher3 normally shrinks icons to leave room for shadows, so full-bleed source icons may look slightly larger. If they do, add an inset in `IconSetWriter`.
5. Clear: refractive plates on workspace and dock, `GlassSkin` plates in folders; `dumpsys gfxinfo com.zte.mifavor.launcher` while paging (compare with Default).
6. `logcat -b crash` clean; launcher memory (`dumpsys meminfo com.zte.mifavor.launcher`) not grown by more than ~40 MB with a source active.
7. Find where the Themes app keeps downloaded `.zmtp` files; add that folder to `NubiaThemes.roots` if it is readable with all-files access.

## Identity & Modules

- **Application ID:** `com.nathanhanapps.nebulathemestudio` (offline except the tap-only GitHub update check in About, the sole `INTERNET` use; R8-minified + resource-shrunk release).
- **Root Gradle 9.5 + AGP 9.3.2 (4 modules):**
  - `:core-glass` (`dev.nebula.glass.*`): Pure Android SDK + AGSL optical renderer, `GlassSettings`, `Looks`, `StudioPaletteSync`, `IconStyle`, `IconComposer`, `GlyphMath`.
  - `:xposed-hooks` (`dev.nebula.glass.hook.*`): Xposed hooks on the modern libxposed API (`compileOnly io.github.libxposed:api:102.0.0`, since R18). One entry, `NebulaModule` (`META-INF/xposed/java_init.list`), runs each hook group's `handleLoadPackage` from `onPackageReady`; the groups keep their API 82 shape through the shim in `dev.nebula.glass.hook.xp` (`XC_MethodHook`, `XposedBridge`, `XposedHelpers` on libxposed interceptors + plain reflection).
  - `:core-porter` (`com.nathanhanapps.nebulaThemePorter.*`): icon source parsers (`IconPackSource`, `MtzSource`, `ZmtpSource`), `ZteSystemApps` aliases, `IconSetWriter`.
  - `:app` (`com.nathanhanapps.nebulathemestudio.*`): Compose + Material 3 settings hub (**Home** → **App icons** / glass look per part), `AndroidView` hosts (`PreviewStage`, `InkPicker`), `SettingsStore`, `LayoutProvider` (`com.nathanhanapps.nebulathemestudio.layout`: lock layout, widget and icon-style saves; read-only `iconset/` files for the launcher), `io.github.libxposed:service` (module status + remote prefs), `src/main/resources/META-INF/xposed/` (`java_init.list`, `module.prop` min/target API 102, `scope.list`).

## Surfaces (`Surface.*`)

The default scope in `app/src/main/resources/META-INF/xposed/scope.list` covers `com.zte.mifavor.launcher`, `com.android.systemui`, `com.zte.mfvkeyguard`, `com.zte.mifavor.miboard`, `com.android.settings`, `com.zte.zsound` and the stock apps of `GlassSettings.SYSTEM_APPS` (`com.android.dialer`, `com.android.contacts`, `com.android.messaging`, `com.android.gallery3d`, `com.zte.mifavor.zsearch`, `zte.com.cn.filer`). Vector keeps the user's own scope: add missing apps from the System apps page ("Add to scope") or `adb shell su -c '/data/adb/lspd/cli scope add com.nathanhanapps.nebulathemestudio <pkg>/0'`.

| Surface (`Surface.*`) | Host class | Hook | Default |
| --- | --- | --- | --- |
| App icons (`GlassConfig.icons`; `APP_ICONS` is the Clear plate's look) | `BubbleTextView.setIcon`, `FastBitmapDrawable` `drawInternal(Canvas, Rect)` (found by signature), `OptionsPopupView` options list | `LauncherIcons.kt`, `IconRestyler.kt`, `IconEditor.kt` | Default (stock). Clear plates: `LensGlass` over `sharedBlurred` on workspace/dock; folders, previews and drag get an icon-shaped rim glow only (no glass) |
| Folder tiles `FOLDER` | `TransformFolderIcon` / `X1.a` | `LauncherFolders.kt` | on |
| Long-press menu `POPUP` | `PopupContainerWithArrow` | `LauncherPopup.kt` | on, `native` shapes |
| Dock `DOCK` | `Hotseat` | `LauncherDock.kt` | off |
| Home clock widget `HOME_CLOCK` | `appwidget_text_time_mfvclr` / `_day_week_mfvclr` | `LauncherClock.kt` | on |
| App widgets `HOME_WIDGET` | `AppWidgetHostView` (`launcher3.widget.U`) | `LauncherWidgets.kt` | on |
| Widget board `WIDGET_BOARD` | `miboard` `contents.*Card` | `BoardGlass.kt` | on |
| Lock clock/date/lunar `LOCK_CLOCK` | `clock_view`, `date_view`, `lunar_date_widget_horiz` | `KeyguardText.kt`, `LockClock.kt` (resized clock), `LockArrange.kt` / `LockEditor.kt` (layout) | on |
| Lock widgets `LOCK_WIDGET` | `#widget_background` | `KeyguardGlass.kt` | on |
| Lock shortcuts `LOCK_SHORTCUT` | `KeyguardAffordanceView` | `KeyguardGlass.kt` | on |
| Lock cards & player `LOCK_CARD` | `NotificationBackgroundView` on the keyguard, `NotificationMediaPanel` | `SystemUiPanels.kt` (lens over the lock scene), `LockArrange.kt` (iOS deck, `DeckLock` pins) | on |
| Notification cards `NOTIFICATION` | `NotificationBackgroundView` | `SystemUiPanels.kt` (lens over a live display capture while a panel is open; frosted skin as fallback / heads-up) | on |
| Control centre `CONTROL_CENTER` | `QSTileView*`, `QSDetail`, shade media panel | `SystemUiPanels.kt` (same display-capture lens; detail menus under `qs_detail` keep Nubia's ink) | on |
| System apps `SYSTEM_APPS` | MiFavor kit in the stock apps: `TabLayoutZTE` / bottom bars, `SearchViewZTE`, toolbar / floating / island buttons, dial keys (`one`..`pound`), call buttons, `PopupWindow`, `Dialog` | `AppGlass.kt` + `AppMirror.kt`: bars, fields and buttons are drawn by a `GlassMirror` in a `GlassLayer` above the content (refractive lens of the window, droplet, then the control; the original draws nothing). Never put a lens inside the content: lenses there reference each other's recordings and crash the render thread (libhwui stack overflow). Keys, call buttons, menus and dialogs: in-place frosted skin. `GlassMotion` press / enter / droplet | on |

*Trace hooks (`LauncherTrace`, `KeyguardTrace`, `BoardTrace`) remain in `:xposed-hooks` source for manual debugging and are not listed in `NebulaModule.groups` for release.*

## Settings & Shell Overrides

- Settings JSON in the app's private prefs, mirrored into the module's libxposed remote preferences (group `GlassSettings.PREFS`, written through `XposedService` once LSPosed / Vector binds to the app; read by `HookSettings.load`) + signature-protected broadcast (`com.nathanhanapps.nebulathemestudio.permission.SETTINGS`).
- `SettingsActivity` `<activity-alias>` preserves Vector's `MODULE_SETTINGS` and SystemUI lock-editor jump into **Liquid Glass**.
- Shell debug overrides (require `DUMP`):
```powershell
adb shell am broadcast -a com.nathanhanapps.nebulathemestudio.DOCK         --es mode glass|raw|off|settings
adb shell am broadcast -a com.nathanhanapps.nebulathemestudio.FOLDER       --es mode glass|stock
adb shell am broadcast -a com.nathanhanapps.nebulathemestudio.POPUP        --es mode glass|stock --es style native|pill
adb shell am broadcast -a com.nathanhanapps.nebulathemestudio.KEYGUARD     --es mode glass|stock
adb shell am broadcast -a com.nathanhanapps.nebulathemestudio.KEYGUARDTEXT --es mode glass|stock
adb shell am broadcast -a com.nathanhanapps.nebulathemestudio.CLOCKWIDGET  --es mode glass|stock
adb shell am broadcast -a com.nathanhanapps.nebulathemestudio.APPGLASS     --es mode glass|stock|dump   # dump: view tree with roles / mirrors (tag NebulaGlass, apptree)
adb shell am broadcast -a com.nathanhanapps.nebulathemestudio.DUMP
```

## Build & NX733J Device

- **Build (Windows PowerShell, from repo root):**
  ```powershell
  $env:JAVA_HOME = "$env:USERPROFILE\.gradle\jdks\jetbrains_s_r_o_-21-amd64-windows.2"
  .\gradlew.bat testDebugUnitTest assembleDebug assembleRelease --no-daemon
  ```
- **Target device:** `320146880841` (`NX733J`). Remember to run `adb shell setprop log.tag I` before hook log capture (`NebulaGlass`) and **always restore** `adb shell setprop log.tag S` afterward.
