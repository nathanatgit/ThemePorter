# Liquid Glass port: engineering notes

Engineering reference for porting [QWEA0/Liquid-Glass-Android](https://github.com/QWEA0/Liquid-Glass-Android) to NebulaAIOS (NX733J, Android 16). Measurements are `dumpsys gfxinfo` (stock → glass) from 2026-11-20 to 2026-12-02. See [HANDOFF.md](HANDOFF.md) for current procedures.

## 1. Upstream components

Single AGSL pass (API 33+) driven by signed distance `d = sceneSDF(p)` and gradient:
`RenderNode backdrop → RenderEffect blur → AGSL (SDF → bevel → RGB dispersion → vibrancy → tint/dim → specular rim → inner shadow)`.

- **Vendored:** `GlassLensRenderer` (decoupled from `LiquidGlassView`), `TextSdf` & `GlassTextPrototypeView` shader (lock/home clocks; defaults: bevel 0.02×, refraction 0.45×, blur 20 px, dispersion 0.14, specular 2.49, inner shadow 1.47, sat 130, tint `#3AFFFFFF`), `BackdropCapture`, `GlassMaterial`, `BackdropLuminanceMeter`, `GlassAccessibility`, `LightSourceController` (off on lock screen while dozing).
- **Adapted / Dropped:** `WindowStackBackdrop` pattern → `WallpaperBackdrop`. Dropped `LiquidGlassView` (uses host-unavailable resources) and `cpp/` NEON (SDK 36 uses AGSL). Kotlin stdlib loads in the module classloader.

## 2. Backdrops

Launcher (`FLAG_SHOW_WALLPAPER`) and lock screen (`ImageWallpaper`) render wallpaper on a separate surface, so parent capture yields black. Sources:

1. **In-tree:** `BackdropCapture` on an ancestor drawing wallpaper (only lock editor `ExCropView#depth_back_wallpaper`; unused).
2. **Wallpaper copy:** `WallpaperBackdrop` decodes private half-size copies of `getWallpaperFile`, centre-cropped and panned via `setWallpaperOffsets` / `setPageOffsets`.
3. **Composite:** Source 2 + in-window views (e.g. `DragLayer` behind popups).
4. **Display capture (shade / control centre / volume):** `ScreenCapture.captureDisplay` excluding panel `SurfaceControl`s, ¼ size, GPU-blurred in per-surface `RenderNode` (~7 ms, one in flight). Falls back to blurred wallpaper over home, else `GlassSkin`; heads-up cards keep `GlassSkin`.
5. **Lock scene:** `WallpaperBackdrop.sharedLock` + swipe-left magazine + clock/widget/behind-card branches (`LockSceneBackdrop`). Display capture cannot replace this because views share `NotificationShade`.
6. **System blur (`GlassSkin`):** Widget board sits over an unsampleable SurfaceFlinger blur; painted with plain Canvas body, rim, and sheen.

**Invariants:**
- Live wallpapers (`isLive`) fall back to frosted tint.
- Never use `WallpaperManager.getDrawable()` (SystemUI recycles it → `SIGABRT`); keep private decodes and skip recycled bitmaps.
- Background drawables own a RenderNode: invalidate via `Drawable.invalidateSelf()`, not `View.invalidate()`.
- Nubia page moves skip `onScrollChanged`: re-record via `OnPreDrawListener` when screen coordinates change.

## 3. Host trace findings

- **Launcher (`com.zte.mifavor.launcher`):** `Hotseat` is 1216×344 at `y=2344`, no background. Folders are `TransformFolderIcon` (bg `X1.a`, `InsetDrawable` wrapping a nine-patch). `launcher3.blur.d` is the folder-open scrim. No app drawer; no launcher blur API calls.
- **Lock screen:** Drawn inside SystemUI `NotificationShade` (`com.zte.mifavor.keyguard.*`, `com.zte.feature.*`); `com.zte.mfvkeyguard` attaches no views. Swipe-left magazine comes from plugin `MFVKeyguardPlayer.apk` (`CustomImageView#wallpaper_view`), tracked via `ImageView.setImageDrawable` and drawn by `WallpaperBackdrop.drawScenes`. `depth_background_wp_*` can be stale; verified via thumbnail diff. Widgets use `BackgroundBlurDrawable` (screen-time uses `ColorDrawable`). Dynamic-island media panel is the only `setRenderEffect` caller.
- **Panels:** Right pull-down = `control_center` (`STATUS_BAR_SUB_PANEL`); left = AOSP `NotificationShade`.
- **Widget board:** Separate process `com.zte.mifavor.miboard` (`MiBoardWindow`).

## 4. Surfaces

- **Dock (`LauncherDock.kt`, default off):** `DockDrawable` on `Hotseat` (width − 12 dp, ±12 dp icon hug, 30 dp corner, shared pre-blurred wallpaper). Cost: jank 1.83 → 2.13 %, p50 15 → 5 ms.
- **Folders (`LauncherFolders.kt`):** Hooks `DrawableWrapper.draw` filtered to `X1.a`, sampling CPU pre-blurred `sharedBlurred` (¼ size, ~40 px). Saturated custom folder tints (sat ≥ 0.15) override accent. Cost: jank 1.83 → 1.83 %, p50 18 → 15 ms.
- **Long-press menu (`LauncherPopup.kt`):** `GlassDrawable` on `#deep_shortcuts_container` and `#system_shortcut*`, composite backdrop, `#B8F7F7F9`/`#B82A2A2E` tint, `pill` capsule option, arrow tinted via layer filter.
- **Home clock (`LauncherClock.kt`):** Shared `GlassTextHost` renderer; re-records on page move.
- **App widgets (`LauncherWidgets.kt`):** Skips bitmap-only widgets (KWGT). Applies `GlassDrawable` (pre-blurred wallpaper, `#9EF4F5F7`/`#9E1C1C1E`), hides flat fills ≥ ¼ card, re-runs after `updateAppWidget`/layout. Inner fills (≥ 16 dp, < ¼ card) become `GlassSkin` by identity hook; saturated marks stay stock. Cost: jank 4.3 → 3.2 %, p50 10 → 8 ms.
- **Widget board (`BoardGlass.kt`):** Hooks obfuscated base `contents.views.g` (field `A`, 52 px `GradientDrawable`), `ExpressCard` (field `P`), and `#image_bg` (`ColorDrawable`). `GlassSkin` over system blur; picture cards keep ~22 % art opacity; saturated blocks stay stock.
- **Lock widgets & shortcuts (`KeyguardGlass.kt`):** `sharedLock` backdrop; hooks `View.setBackgroundDrawable` for `BackgroundBlurDrawable`/`GradientDrawable` panels; 52 dp circle shortcuts. Cost: jank 4.77 → 4.91 %, p50 7 → 5 ms.
- **Lock clock & dates (`KeyguardText.kt`, `LockClock`, `ClockFace`):** Body tinted 62 % toward text colour; undoes `TextClock`'s ~524k `scrollX`. Resized clock renders outline path SDF (variable Rubik/Oswald or `Path.op`-thinned unioned static glyphs) with directional rim and outline ring, no inner shadow.
- **Notifications & control centre (`SystemUiPanels.kt`):** Never replace stock drawables (host casts them); hook `draw()` by identity or replace `NotificationBackgroundView.onDraw`. Cards refract display capture (source 4); lock cards (`LOCK_CARD`) refract lock scene (source 5) and use `LockArrange` + `DeckLock` (re-apply after `ViewState.applyToView` and pin Z/scale/alpha setters; 3,173 stock writes pinned, 0 flicker). Tiles read colour from filter → drawable tint → view tint → colour → gradient array; active tiles keep solid accent. `QSDetail` and `NotificationMediaPanelNoBlurBg` (cropped 561→395 px) draw fitted glass. Cost: jank 0.96 → 1.2 %, p50 10 → 12 ms.
- **Settings hub (`:app`):** Compose Material 3 (`StudioApp`, `GlassStudioScreen`, `PreviewStage`). Writes remote prefs + signature broadcast (`…permission.SETTINGS`). Wallpaper swatches use `getWallpaperColors` (raw wallpaper throws `SecurityException`).

## 5. Retired / Not started

- **Retired:** Editor glass clock (archived in `attic/clock/`); mask-shaped KWGT/photo widget glass (unused helpers remain in `TextSdf.buildFromMask`).
- **Not started:** Widget sheets (`WidgetsBottomSheet`, `WidgetsTwoPaneSheetMfv`), page indicator, recents, unlock-to-home transition.

## 6. Guard rails

- **Fail closed:** Fall back to stock on AGSL failure, software canvas, missing/live backdrop, or high-contrast text; catch all hook `Throwable`s.
- **Draw only when visible;** never run tilt sensors on the lock screen; never stack blurs; never reference host/module `R.*` in host processes; keep auth/unlock paths native.
