# Liquid Glass port: engineering notes

This page records how the optics of [QWEA0/Liquid-Glass-Android](https://github.com/QWEA0/Liquid-Glass-Android) were ported to NebulaAIOS. It covers each surface's hook, material, measurements and gotchas. For the current state and the remaining work, see [HANDOFF.md](HANDOFF.md). The visual target is in [coloros17/](reference/coloros17/README.md) and [coloros17/launcher/](reference/coloros17/launcher/README.md).

All results below are from the NX733J, 2026-11-20 to 2026-12-02 (sections note their own dates where later). Cost figures come from `dumpsys gfxinfo` over identical gestures and are given as stock → glass.

## 1. What was taken from the library

The lens is one AGSL pass (API 33+). It needs only a signed distance `d = sceneSDF(p)` and its gradient, so the rest of the pass is the same for any shape:

```
record backdrop into RenderNode (with margin) → RenderEffect blur
  → AGSL: SDF coverage → normal → bevel → refraction (R/G/B dispersion)
          → vibrancy → tint/dim → two-lobe rim specular → inner shadow
```

| Upstream | Decision |
| --- | --- |
| `GlassLensRenderer` (`LENS_AGSL`, rounded-rect/smin lens) | Vendored and decoupled from `LiquidGlassView` |
| `TextSdf`, `GlassTextPrototypeView` shader | Vendored. They now drive glass text on the lock clock and the home clock widget. Tuned defaults: bevel 0.02×size, refraction 0.45×size, blur 20 px, dispersion 0.14, specular 2.49, inner shadow 1.47, saturation 130, tint `#3AFFFFFF` |
| `BackdropCapture`, `GlassMaterial` (REGULAR/CLEAR), `BackdropLuminanceMeter`, `GlassAccessibility` | Vendored |
| `LightSourceController` | Vendored, off by default on the lock screen to avoid sensor cost while dozing |
| `WindowStackBackdrop` | The pattern was borrowed for `WallpaperBackdrop` |
| `ScrollEdgeBlurView` | Not used yet |
| `LiquidGlassView` and its widget layer | Not vendored. It uses resources, which aren't available inside host processes |
| `cpp/` (NEON), `GlassRuntimeEffects` | Dropped. The device is SDK 36, so only the AGSL path is needed |

Each vendored file keeps a header naming the upstream commit. The Kotlin stdlib ships inside the module APK and loads in the module classloader, so it doesn't collide with the host's.

## 2. Backdrops: the wallpaper isn't in the view tree

The library samples the backdrop by recording the glass view's parent. On the launcher and the lock screen the wallpaper is a separate surface (the launcher window has `FLAG_SHOW_WALLPAPER`, and SystemUI draws `ImageWallpaper`), so recording the parent yields transparent black. Each surface therefore uses one of these sources:

1. **In-tree:** `BackdropCapture` on an ancestor that draws the wallpaper. Only the lock-screen editor has one (`ExCropView#depth_back_wallpaper`), and it isn't used yet.
2. **Wallpaper copy:** `WallpaperBackdrop` paints a private decode of `getWallpaperFile` in screen space. It is centre-cropped like `ImageWallpaper` and panned by the launcher's `setWallpaperOffsets`. `setPageOffsets` drives every copy, sharp and pre-blurred. The sharp copy is decoded at ½ size, because the current 5376×2688 wallpaper would take about 58 MB at full size.
3. **Composite:** source 2 with in-window content on top, for example the `DragLayer` behind the popup.
4. **Display capture (notification shade, control centre):** while a panel is open, SystemUI captures the display without the panel windows (`ScreenCapture.captureDisplay` with the panels' `SurfaceControl`s excluded, quarter size, hardware bitmap blurred once on the GPU in a shared `RenderNode`, about 7 ms per capture, one capture in flight at a time) and the cards' lens refracts that. If capture fails, over the home screen the pre-blurred wallpaper is used; otherwise the frosted `GlassSkin` stays. Heads-up cards over an app keep the skin.
5. **Lock scene (lock cards, lock clock):** `WallpaperBackdrop.sharedLock` plus, for cards, the clock/widget branches and the cards behind drawn on top (`LockSceneBackdrop`). The lock backdrop also draws the swipe-left magazine pictures live (see the lock-screen trace notes below).
6. **None, system blur:** the widget board sits over a SurfaceFlinger blur that no process can sample. `GlassSkin` paints a translucent body, a two-lobe rim and a top sheen with plain Canvas calls. Over nothing, the lens would output an opaque slab.

Display/layer capture cannot replace sources 2 and 5 on the lock screen: the magazine, clock and cards are views inside the same `NotificationShade` window, so capturing that layer would include the glass itself, and capturing below it only yields the wallpaper.

**Live wallpapers:** `isLive` falls back to a frosted tint with no refraction.

**Crash, fixed:** `WallpaperManager.getDrawable()` returns a process-wide bitmap that SystemUI's `ImageWallpaper` recycles, which caused `SIGABRT: invalid/free'd bitmap`. Keep only private decodes, and skip any bitmap that has been recycled.

**Re-record rules:**
- A background drawable has its own RenderNode, so `View.invalidate()` doesn't re-record it; use `Drawable.invalidateSelf()`. This bug left the dock showing the previous wallpaper.
- Nubia pages don't move through `onScrollChanged`. A per-frame `OnPreDrawListener` re-records any visible glass whose screen position has changed. Without it, tiles recorded off-screen stayed black after a swipe.

## 3. Trace findings

The traces came from the `SurfaceTrace` hooks and the `DUMP` broadcast. The evidence is in [nebulaos/launcher/](reference/nebulaos/launcher/) and [nebulaos/lockscreen-trace/](reference/nebulaos/lockscreen-trace/).

**Launcher (`com.zte.mifavor.launcher`):**
- `Hotseat` is 1216×344 at y=2344 and has no background.
- Folder tiles are `TransformFolderIcon` (2×1 = 454×327, 1×1 = 227×327, 2×2 = 908×654). Their background, `X1.a`, extends `InsetDrawable` and wraps a static nine-patch, so the frosted look is an image, not a blur.
- `launcher3.blur.d`, created about 349 times a minute, belongs to the folder-open scrim.
- There is no app drawer.
- No launcher code calls the window or view blur APIs.

**Lock screen:**
- Everything is drawn in SystemUI's `NotificationShade`, using `com.zte.mifavor.keyguard.*` and `com.zte.feature.*`. The `com.zte.mfvkeyguard` app attaches none of its `lockscreen.base.*` views.
- **Swipe-left magazine (2026-12-02):** the pictures are shown by SystemUI's plugin `/data/user_de/0/com.android.systemui/files/MFVKeyguardPlayer.apk` (classes `com.zte.mfvkeyguard.lockView.*`; `CustomImageView#wallpaper_view`, `centerCrop`). Browsing or picking a picture does **not** change `wallpaper_lock`. `KeyguardText` registers these views from `ImageView.setImageDrawable`; `WallpaperBackdrop.drawScenes` draws the visible pages at their screen position, image matrix and alpha, and a per-frame check re-records lock glass when a page moves or changes.
- Nubia's `depth_background_wp_*` crop in `MY_CLOCK_STYLE` can be stale (the previous wallpaper); it is used only when a thumbnail diff says it matches the lock wallpaper.
- Widget panels use `BackgroundBlurDrawable`, a real cross-window blur. The screen-time widget uses a `ColorDrawable`.
- The only `setRenderEffect` caller is the dynamic-island media panel.

**Panels:**
- A pull-down from the right opens Nubia's control centre, a separate `control_center` window (`STATUS_BAR_SUB_PANEL`).
- A pull-down from the left opens the AOSP notification shade.

**Widget board:** `com.zte.mifavor.miboard` runs as its own process with a `MiBoardWindow` overlay over a system blur of the home screen.

## 4. Surfaces

### Dock (`LauncherDock.kt`, default off)
- A `DockDrawable` is the `Hotseat` background. It spans the full width minus 12 dp and hugs the icons by ±12 dp, with a 30 dp corner.
- Material: REGULAR, bevel 40, refraction 120, dispersion 0.08. At 100 % intensity it uses the shared pre-blurred wallpaper.
- The app toggle is live. The shell `DOCK` switch is an override, and `mode settings` hands control back to the app.
- **Alignment:** `raw` mode differs from off by at most 25/255 (mean 3.7), and there are no doubled edges ([diff](reference/nebulaos/dock/raw-off-diff-strip.png)).
- **Cost:** jank 1.83 → 2.13 %, p50 15 → 5 ms, p99 30 → 25 ms. [Compare](reference/nebulaos/dock/compare-off-glass-page2.png).

### Folder tiles (`LauncherFolders.kt`)
- Hooks `DrawableWrapper.draw`, filtered to `X1.a`, and draws a lens in the same bounds.
- Material: corner 16 dp, bevel 10, refraction 18, saturation 190, white tint `0x26`, specular 0.8. The lens blur is off, and the tile samples `sharedBlurred`, a copy blurred once on the CPU (¼ size, 3-pass box blur, about 40 px).
- **Accent:** Nubia's neutral nine-patch tint (`#80F1F1F1`) follows the accent. A coloured tint (saturation ≥ 0.15, meaning the user picked a folder colour) overrides it. This path is untested.
- **Cost:** jank 1.83 → 1.83 %, p50 18 → 15 ms, p99 32 → 32 ms. A first version with a live 36 px GPU blur per tile cost p50 14 ms against 5 ms for stock, which is why the backdrop is now pre-blurred. [Compare](reference/nebulaos/folders/compare-stock-glass.png).

### Long-press menu (`LauncherPopup.kt`)
- On attach, `#deep_shortcuts_container` and the `#system_shortcut` / `#system_shortcuts_container` rows get a `GlassDrawable`, with the original kept as the fallback. Row fills are cleared, and ripples and text stay stock.
- Backdrop: composite, with the popup's own branch skipped.
- Material: REGULAR, blur about 30 px, saturation 170, tint `#B8F7F7F9` light / `#B82A2A2E` night, bevel 8 dp.
- **Corner:** taken from the original `GradientDrawable`, else the outline, else 16 dp. The `pill` style turns the icon row into a single capsule.
- **Arrow:** recoloured with a layer-paint colour filter to the glass body tint (untested on device; the log line is `popup arrow tinted`). [Compare](reference/nebulaos/popup/compare-stock-glass.png) · [row styles](reference/nebulaos/popup/compare-row-stock-native-pill.png).

### Home clock widget (`LauncherClock.kt`)
Uses the same `GlassTextHost` renderer as the lock clock and re-records when the page moves.

### App widgets (`LauncherWidgets.kt`)
- **Host kinds:**
  - Image-only (KWGT-style, a single bitmap) is left stock.
  - Flat `GradientDrawable` panels, such as Microsoft To Do.
  - A flat `ColorDrawable` root, such as the calendar.
- **Card:** a `GlassDrawable` sits under the host background, inset to the content. Its corner comes from the panel's `GradientDrawable`, else the outline, else the system widget radius. Flat card layers covering at least ¼ of the widget are hidden.
- **Restyling:** styling runs again after every `updateAppWidget` and layout, because `RemoteViews` re-applies the card. The host padding is preserved, and Off restores everything.
- **Material:** pre-blurred wallpaper, saturation 175, frosted tint `#9EF4F5F7` light / `#9E1C1C1E` night, so that text designed for opaque cards stays readable.
- **Inner elements** (`styleInner`): flat fills of at least 16 dp and under ¼ of the card become `GlassSkin`s in their own shape. Saturated marks, such as today's dot, keep their fill. `draw()` is hooked and filtered by identity; nothing is replaced. Verified on Hevy, To Do and the ZTE battery widget.
- **Cost:** jank 4.3 → 3.2 %, p50 10 → 8 ms, p99 21 → 19 ms. [Compare](reference/nebulaos/widgets/compare-stock-glass.png).
- **Open:** transparent or bitmap cards get no glass, by design. Dark mode is unchecked.

### Widget board (`BoardGlass.kt`)
- **Card structure:** the cards are `contents.*Card` (Search, Fast, Sport, Widget, Express), built on the obfuscated base `contents.views.g`.
  - The base's `onDraw` paints field `A`, a white `GradientDrawable` with a 52 px radius.
  - `ExpressCard` paints `P`, a bitmap card.
  - The speed-up card is an `ImageView#image_bg` holding a white `ColorDrawable`.
- **Approach:** `GlassSkin` over the system blur. `draw()` of each fill's class is hooked and filtered by identity.
  - Fields are tracked along each card's class chain, at attach and before `onDraw`. Checks run again after layout and on `setImageDrawable`.
  - Picture cards keep their art at about 22 % opacity.
  - Light `ColorDrawable` fills covering at least half a card become the card panel. Inner tiles get lighter glass.
  - Solid saturated fills, such as the steps card's orange block, stay as they are.
- [Capture](reference/nebulaos/widget-board/glass.png).

### Lock widgets and shortcuts (`KeyguardGlass.kt`)
- **Backdrop:** `sharedLock`.
- **Widget panels:** Nubia sets `BackgroundBlurDrawable` *after* attach, so `View.setBackgroundDrawable` is hooked. Real panels (a `BackgroundBlurDrawable` or `GradientDrawable`) become glass in the same shape. Transparent non-panels are left alone.
- **Shortcuts:** a 52 dp glass circle centred in the 202 px target.
- **Shell switch:** `stock` restores the saved backgrounds immediately.
- **Cost** (4 wake/unlock cycles): jank 4.77 → 4.91 %, p50 7 → 5 ms, p99 57 → 57 ms. [Compare](reference/nebulaos/lockscreen-glass/compare-stock-glass.png).

### Lock clock, date and lunar date (`KeyguardText.kt`, `GlassText`/`TextSdf`)
- The glass body is tinted 62 % toward the TextView's own text colour, so it follows Nubia's clock colour setting.
- **Gotcha:** the clock's TextClock scrolls a huge layout box (`scrollX` ≈ 524 000), so the draw has to undo the `-scrollX` canvas translate. [Stock](reference/nebulaos/lockscreen-text/stock.png) · [glass](reference/nebulaos/lockscreen-text/glass.png).
- **Resized clock** (`LockClock`, `ClockFace`): the digits are an outline path in the font picked in Nubia's editor (variable Rubik / Oswald where available), drawn as glass from a path SDF. Boldness thins static fonts with `Path.op`; each glyph is unioned into the outline so its fill rule survives (a thinned 9 used to fill in).
- **Edge (2026-12-02):** the rim glow and hairline follow the light direction like the panel lens (no constant all-round line), there is no inner shadow (it read as embossed), and the look's outline ring is drawn around the clock path.

### Notifications and control centre (`SystemUiPanels.kt`, `GlassSkin`)
- **Never replace Nubia's drawables.** Its code casts them, for example to `GradientDrawable` to recolour a tile. Instead, hook `RippleDrawable.draw` and `GradientDrawable.draw`, filter to the tracked instances, and re-track on attach, `setBackgroundDrawable` and `setCustomBackground`.
- **Notification cards:** use the live `mCornerRadii`. In the shade and control centre they are a refractive lens over the display capture (source 4); the frosted body (`#B3FAFAFC` light / `#A61C1C1E` night) remains the fallback and the heads-up look.
- **Lock-screen cards** (`Surface.LOCK_CARD`): a lens over the lock scene (source 5), stacked by `LockArrange` into an iOS-style deck (peeking cards at scale 0.945 / 0.89, alpha 0.86 / 0.62, negative Z). Nubia rewrites row Z / scale / alpha from `ViewState.applyToView` and directly from its stack animator, which drew the card behind on top of the front card for one frame on every refresh. Both are handled: `applyToView` is re-applied after, and `DeckLock` pins decked rows at `View.setTranslationZ/ScaleX/ScaleY/Alpha` (front cards Z only). Measured 40 s: 3,173 stock writes pinned, 0 flicker frames.
- **Tiles** (`QSTileViewWide`, `QSTileViewCircle`):
  - Tiles keep Nubia's colour, and on-state tiles keep their solid accent.
  - Nubia fills tiles with a gradient colour *array*, and `getColor()` returns null. The tile colour is read in this order: colour filter, drawable tint, view tint, colour, gradient colours.
- **Tile sheet** (`QSDetail`, `QsDetailModule$RoundCornerDrawable`, `#D9FFFFFF`): glass in its own bounds.
- **Shade media player** (`NotificationMediaPanelNoBlurBg`):
  - Stock shows square, cut-off edges, because a 561 px panel sits in a 395 px clip.
  - Its `onDraw` is replaced with a glass card fitted to the visible container, using the notification cards' largest corner radius.
  - It lives in Nubia's feature classloader, so it is hooked lazily from the first live instance.
- **Cost** (control centre open/close ×5): jank 0.96 → 1.2 %, p50 10 → 12 ms, p99 24 → 27 ms. [Compare](reference/nebulaos/control-centre/compare-stock-glass.png). No notification screenshots are kept, because they show private messages.
- **Open:**
  - Press ripples aren't drawn while the skin is on.
  - The control-centre sliders are untouched.
  - Tile state changes by tap weren't exercised.

### Settings app (`:app`)
- **Hub:** Compose + Material 3 (`StudioApp` page stack): **Home** (module status + Restart UI, app-icon hero, shared glass look, parts with switches, backup) → **App icons** page and a **glass look** page per part (`GlassStudioScreen` with the `PreviewStage` `AndroidView`).
  - The look covers tint and intensity, blur, glow colour and angle (optionally following device tilt), refraction, dispersion, vibrancy, frost, dim and the outline ring, with iOS Light / Dark presets.
  - Colours can be Auto, picked from the wallpaper with the ink picker (eyedropper), or set by hand.
- **Storage:** `SettingsStore` writes `xposedsharedprefs` and sends a broadcast guarded by `…permission.SETTINGS`. Old per-surface JSON still loads, keeping only the on/off value.
- **Wallpaper access:** the app gets a `SecurityException` on the wallpaper image.
  - Swatches use `getWallpaperColors` instead.
  - The ink picker falls back to the photo picker until all-files access is granted. The real-wallpaper path is untested.
- **Verified:** settings load after a SystemUI restart, and changes to the accent and to Auto apply live.

## 5. Removed or not pursued

- **Editor-based glass clock (old phases G1–G3):** retired on 2026-11-20 and archived in `attic/clock/`.
- **Mask-shaped glass for KWGT and picture widgets:** removed at the user's request. The tiles were near-opaque, and colour-keying risked punching holes in photos. The unused mask SDF code remains in `TextSdf.buildFromMask` / `GlassText.setMask`.
- **Not started:**
  - widget sheets (`WidgetsBottomSheet`, `WidgetsTwoPaneSheetMfv`)
  - page indicator
  - recents
  - the unlock-to-HOME transition

## 6. Guard rails

- **Fail closed.** If the AGSL compile fails, the canvas isn't hardware, the backdrop is missing, the wallpaper is live or high-contrast text is on, draw stock. Catch everything inside hooks, because a throw in SystemUI risks a boot loop.
- **Draw only when visible.** Re-record only on layout, scroll, position change or wallpaper change. Don't run a sensor listener on the lock screen.
- **Don't stack blurs.** Replace Nubia's blur on surfaces we take over, or use the skin over a system blur.
- **Don't use host or module resources** inside host processes.
- **Native paths:** authentication, credential entry and unlock decisions stay in native code.
