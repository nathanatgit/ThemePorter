# Resolved bug reports

Historical record, not an active backlog. Pending verification is tracked in the [task tracker](MERGE_PLAN.md).

## System apps UI & Search focus — 2026-12-30

- Extended scroll-under gradient-blur headers to Files (`CollapsingToolbarLayout` neutral background suppressed in `Role.HEADER`), Settings Homepage (`isEmptySpacer` in `hasScrollerAtTop` + immediate header recheck after `dockField`), and Clock (standalone top `Toolbar` header + `ViewPager` scroll-under).
- Fixed Gallery (and all compact tab bar) selection pill horizontal misalignment by replacing asymmetric horizontal padding/inset with uniform `TAB_INSET_DP = 4f` on all four sides and vertically centering tab items.
- Fixed solid background band appearing behind Messages' docked bottom search bar after scrolling up several screens by guarding `placeDock`'s parent-height clamp against full-page, `MATCH_PARENT`, and scrollable parents.
- Unified circular button diameter (`BUTTON_DIAM_DP = 46f`) and added same-row height and vertical-centre alignment (`alignRows`, `GlassMirror.rowSig`) across side-by-side buttons, grouped pills, search fields, and bars (including Clock FABs and Calculator toolbar icons).
- Fixed Search (`com.zte.mifavor.zsearch`) failing to auto-focus `#search_edit_text` and open the keyboard on re-entry by checking ancestor visibility strictly within `content` (`visibleInContent`) instead of `d.parent.isShown` in `placeDock`, and re-requesting `showSoftInput` when `dockField` reparents an already-focused text editor.
- Fixed Contacts (`com.android.contacts`) section headers (`★`, `A`–`Z`) overlapping contact avatars when top scroll-under padding was applied by counter-translating `ContextMenuRecyclerView`'s `ItemDecoration.onDrawOver` by `-roomOf[rv]` (`hookContactsDecor`).
- Fixed Contacts dial pad visual glitches during digit input and one-hand mode (`AppGlass` / `AppMirror`):
  - Mirrored `#new_call_button` as `Role.OVERLAY` above `Role.PANEL` (`#dialpad_container`) in `GlassLayer` and synced its upward lift (`panelLifts`, `liftOverlay`, `syncOverlays`) so the green call buttons stay crisp and vertically aligned with `#resizedialer`/`#hide` instead of sitting unlifted behind the dial pad glass and blurring through it.
  - Suppressed `#space`'s solid `GradientDrawable` background behind `#digits_text_edit_view` (`isDialpadBackdrop`, scoped to `#dialpad`) alongside `#tokeylayout`.
  - Restored the top band of `visible` attributable to our own upward `liftPanel` translation before computing `GlassMirror.clipBounds` (and preserved unclipped shadow margins on partial clips) so the dial pad's top rounded corners, rim, and shadow are not cropped flat.
  - Propagated cumulative `hostScaleX`/`hostScaleY` into `GlassMirror`, `liftPanel`, `paintPanel`, and `drawHost` so one-hand mode (`0.85x` scaled `#dialpad_container`) renders at true size, stays aligned with touch targets, and keeps `#resizedialer` and call buttons visible and restorable above the tab bar.

## Battery & rendering efficiency — 2026-12-30

- Reduced idle GPU/CPU drain by caching static `RenderNode` display lists via `OffscreenView.contentVersion` (`GlassLensRenderer`, `GlassText`, `WallpaperBackdrop`, `PanelBackdrop`, `BoardScene`, `CardBackdrop`, `WindowBackdrop`, `SnapshotBackdrop`) and pre-blurring home wallpapers for any Blur slider level (`WallpaperBackdrop.sharedBlurred(ctx, radiusPx)` across folders, widgets, dock, and clear icons).
- Made `AppGlass` touch-driven with a single shared per-frame `WindowBackdrop` `RenderNode`, removing the 20 fps cap during touch animations (native screen refresh rate via VSync) and stopping cleanly once animations settle (up to 5 s post-touch ceiling) so idle screens sit at 0 fps.
- Kept real-time display capture for Notification Shade, Control Centre, and Volume Flyout at the display's native refresh rate (`Display.getRefreshRate()`) for 5 s after touch/motion before stepping down to 10 Hz idle, while scoping capture invalidations to open panel(s) only, pausing on `ACTION_SCREEN_OFF`, and removing idle pre-draw allocations ([log](log/2026-12-30-battery-touch-driven-rendering.md)).

## Lock screen cards & clock — 2026-12-30

- Fixed lock-screen notification cards flickering to unblurred flat skin during stack drag/collapse (`LockSceneBackdrop` poisoning behind cards' HWUI `mRenderNode` via `inLockCardCapture`, and `GlassText` poisoning `clock_view` during `BackdropCapture.isActive`) by using a per-depth `LockSceneBackdrop` pool with cycle guarding and allowing `OffscreenView` backdrops during capture.
- Fixed lock-screen clock dropping out of Liquid Glass and stuttering during stack animation by keeping real Liquid Glass alive at native screen refresh rate via anisotropic `sdfScale` in `TEXT_LENS_AGSL`, a 3-entry endpoint SDF cache, skipping main-thread `ClockFace.of()` during motion, and settling immediately onto rounded `HEIGHT_STEP` endpoints ([log](log/2026-12-30-lock-card-flicker-and-clock-morph-fix.md)).

## Notification & control centre — 2026-12-30

- Fixed dynamic text and icon foreground colour opening inverted or flipping black ↔ white on touch/swipe by evaluating contrast against settled panel dim (`settledWindowScrim` / `settledCardScrim`) rather than transient `openRadius`, resetting luminance/ink caches on panel close, scoping glass sampling to visible on-screen views in the same window root, and rechecking content once slide-down settles ([log](log/2026-12-30-panel-dynamic-ink-fix.md)).

## Notification centre — 2026-12-29

- Fixed intermittent missing blur on notification cards on first pull-down (showing reflection and dispersion over an unblurred capture until swiping to Control Centre and back) by giving each panel surface its own `PanelBlur` node, tracking panel open state strictly from `radius > 0`, ignoring stale surface teardown transactions, and keeping the behind-panel capture loop resilient.

## System apps memo — 2026-12-24

- Search pill controls were adjusted and given side margins to clear the rounded ends.
- Search docks at the bottom, moves above the keyboard, and aligns vertically with a nearby floating action button where present.
- Gallery, Contacts, and Messages use bottom gradient glass instead of clipping content behind a solid strip.
- Clock (`zte.com.cn.alarmclock`) was added to the experimental System apps scope.

The remaining Messages keyboard animation caveat is tracked under R20.

## Launcher and glass — December 2026

- Fixed the random or oversized folder Add icon and stock-icon flashes during drag or folder opening.
- Split widget spacing above and below; centered the dock on the real icon bounds and added an in-place dock editor.
- Removed the dark shadow around resized notification cards and fixed stale lock-screen wallpaper sampling.
- Made Clear icon previews follow the glass look and gave Tinted icon glyphs independent hue and saturation.
- Extended lens optics to panel glass; added configurable outlines for glass shapes and icon glyphs.
- Added iOS-inspired light and dark defaults.
