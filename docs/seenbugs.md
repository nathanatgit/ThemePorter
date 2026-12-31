# Resolved bug reports

Historical record, not an active backlog. Keep ≤ 1,000 words (`wc -w`); pending checks live in [MERGE_PLAN.md](MERGE_PLAN.md).

## Launcher widget fixes

NX733J, Android 16, 2026-12-31. Debug tests and assembly passed.

- **Follow global.** White labels triggered a darker card tint in light mode. Widget cards now use the resolved glass tint and frost. White labels retain their text shadow. After installation and launcher restart, the user confirmed the restored appearance.
- **Google Tasks.** Styling ripple masks offset the plus and stacked rectangles behind checkboxes. Native controls restored one circle per row and a centered plus. User confirmed. [Before](screenshots/2026-12-31/tasks-before.png) · [After](screenshots/2026-12-31/tasks-after.png)
- **OneNote and Outlook.** Removed idle pills from toolbar buttons and agenda controls for adjustable zoom and margins. Installed and restarted the launcher. The page-six preview predates removal.

## NX733J Settings and keyboard evidence — 2026-12-31

- **Settings search.** Entering 开发 left the homepage visible. The dock moved only the decorative SearchViewZTE, leaving the native search mask and microphone in a zero-height row. Stock tapping the mask launched Settings Intelligence. With the entire `#search_bar_view` docked, the mask measured 1074 × 133 px and the microphone 65 × 133 px. After a cold start, tapping the bottom pill launched `com.android.settings.intelligence.search.SearchActivity`. WLAN returned network rows and 开发 returned three matches.
- **Doubao toolbox.** Stock covered the keyboard bitmap and toolbar with an opaque menu. Clearing that background exposed both siblings through the tiles. While ToolboxKeyboardView is visible, hide those siblings using transition alpha. Both pages showed glass, Back restored the keyboard and reopening showed a clean first page.
- **Local evidence.** Ignored captures and SHA-256 checksums live in `docs/screenshots/2026-12-31/`. The folder also includes iFlytek voice and cancel states, Sogou layouts and menu, and WeType light and dark test comparisons. WeType after screenshots came from test builds. The final filters were checked against drawing traces.

## NX733J status bar — 2026-12-31

- **Battery percentage.** The old fill used the status bar colour ahead of the content tint. Prefer `mContentColor` and use opaque ink for inside percentages. Hiding the label alone left duplicate digits because `MFVBatteryViewLayout.drawTextHollowEffect` also draws them. SystemUI owns the digits on device. Only the Studio preview draws synthetic digits.
- **5G and Wi-Fi.** Nubia overlays `mobile_type` on the signal frame. Scale the label to 62% and reserve the right side for both SIM rows. Suppress `wifi_inout` arrows over the iOS arcs. With hotspot alone, SystemUI hides the Wi-Fi slot. Connecting to Wi-Fi restored the strength indicator.
- **Vector and 掌心管家 (HeartyService).** Both notification masks loaded correctly. The ROM drew a separate coloured `GradientDrawable` behind each icon. In custom modes, `StatusBarIcons` skips only the actual background draw of a status bar notification view, preserving drawable identity and system defaults.

Verified on NX733J running Android 16 after ADB installation and a SystemUI restart. Screenshots confirmed single battery digits, separated 5G and dual signals, connected Wi-Fi arcs and both monochrome notifications. Debug build passed with 63 tests passed and one optional icon harness skipped. See [remaining checks](MERGE_PLAN.md#pending-verification).

## System apps UI & Search focus — 2026-12-30

- Extended gradient-blur headers to Files (suppressed `CollapsingToolbarLayout` neutral bg in `Role.HEADER`), Settings Homepage (`isEmptySpacer` + header recheck after `dockField`), and Clock (standalone `Toolbar` + `ViewPager` scroll-under).
- Fixed Gallery/compact tab pill offset with uniform `TAB_INSET_DP = 4f` and centered tabs.
- Fixed Messages solid band behind docked search by guarding `placeDock` against full-page/`MATCH_PARENT`/scrollable parents.
- Unified circular buttons (`BUTTON_DIAM_DP = 46f`) and same-row height/center alignment (`alignRows`, `GlassMirror.rowSig`), including Clock FABs and Calculator toolbar icons.
- Fixed `zsearch` re-entry auto-focus/IME (`visibleInContent` instead of `d.parent.isShown`, plus `showSoftInput` on focused reparent).
- Fixed Contacts section headers (`★`, `A`–`Z`) overlapping avatars by counter-translating `ItemDecoration.onDrawOver` by `-roomOf[rv]` (`hookContactsDecor`).
- Fixed Contacts dial pad (`AppGlass` / `AppMirror`):
  - Mirrored `#new_call_button` as `Role.OVERLAY` synced to `panelLifts` above `#dialpad_container` so call buttons stay crisp and aligned.
  - Suppressed `#space` solid `GradientDrawable` backdrop behind digits alongside `#tokeylayout`.
  - Expanded `clipBounds.top` by upward `liftPanel` offset (preserving unclipped shadow margins) so top corners/rim aren't cropped.
  - Propagated cumulative `hostScaleX`/`hostScaleY` so 0.85× one-hand mode renders and hits at true scale.

## Battery & rendering efficiency — 2026-12-30

- Cached static `RenderNode` display lists (`OffscreenView.contentVersion`) and multi-radius home wallpaper pre-blurs (`WallpaperBackdrop.sharedBlurred`).
- Made `AppGlass` touch-driven via a shared `WindowBackdrop` `RenderNode` (native refresh rate during motion, 5 s ceiling, 0 fps idle).
- Kept shade/CC/volume real-time capture at native fps for 5 s post-touch (10 Hz idle), scoped invalidations to open panels, paused on `ACTION_SCREEN_OFF`, removed idle pre-draw allocations ([log](log/2026-12-30-battery-touch-driven-rendering.md)).

## Lock screen cards & clock — 2026-12-30

- Fixed lock notification cards flickering to flat skin (`LockSceneBackdrop`/`GlassText` poisoning HWUI `mRenderNode`) using a per-depth backdrop pool with cycle guard and allowing `OffscreenView` backdrops during capture.
- Fixed lock clock dropping out of Liquid Glass/stuttering during stack animation via anisotropic `sdfScale` in `TEXT_LENS_AGSL`, 3-entry endpoint SDF cache, skipping `ClockFace.of()` mid-motion, and settling onto `HEIGHT_STEP` endpoints ([log](log/2026-12-30-lock-card-flicker-and-clock-morph-fix.md)).

## Notification & control centre — 2026-12-30

- Fixed dynamic ink opening inverted/flipping black ↔ white on swipe by scoring contrast against settled dim (`settledWindowScrim`/`settledCardScrim`), clearing caches on close, scoping sampling to visible same-root views, and rechecking after settle ([log](log/2026-12-30-panel-dynamic-ink-fix.md)).

## Notification centre — 2026-12-29

- Fixed intermittent missing blur on first pull-down via per-surface `PanelBlur` nodes, `radius > 0` open tracking, stale teardown filtering, and resilient capture retries.

## System apps memo — 2026-12-24

- Adjusted search pill controls/side margins; docked search above keyboard aligned with FABs.
- Added bottom gradient glass for Gallery, Contacts, and Messages; added Clock (`zte.com.cn.alarmclock`) to experimental scope.
- Remaining Messages IME animation caveat is tracked under R20.

## Launcher and glass — December 2026

- Fixed folder Add icon glitches and stock-icon flashes during drag/open.
- Split widget spacing; centered dock on icon bounds with in-place dock editor.
- Removed dark shadow on resized notification cards and fixed stale lock wallpaper sampling.
- Aligned Clear icon previews with glass look; split Tinted glyph hue/saturation.
- Extended lens optics and outlines to panels/glyphs; added iOS-inspired light/dark defaults.
