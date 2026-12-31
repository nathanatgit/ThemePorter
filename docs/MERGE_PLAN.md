# Nebula Theme Studio — task tracker

Rules: [AGENTS.md](../AGENTS.md) · Ollama: [GEMINI.md](../GEMINI.md) · Device: [HANDOFF.md](HANDOFF.md). Keep ≤ 1,000 words (`wc -w`); archive older detail to `docs/log/` or [seenbugs.md](seenbugs.md).

## Pending verification

| ID | Status | Remaining check |
| --- | --- | --- |
| R8/R10–R12 | Partial device coverage | Icon size/corner sliders, negative widget spacing, Dock/Lock/per-widget editors on NX733J. |
| R14/R18–R19 | Shipped (v1.2.0); partial | Recents/Settings icons, ZSound, wake-to-lock clock morph, About support action. |
| R20 | Shipped (experimental) | Retest Settings subpages, Gallery cold start, dialog transitions. Caveat: Messages search snapshot briefly animates up before docked pill appears. |
| R21–R22 | Shipped | Live settings toggles on NX733J (sliders/tabs checked). |
| R23 | Committed; unverified | Individual icon pick/replace/reset, live launcher render, persistence across source changes. |
| R24 | Committed; unverified | Long-press tone curve edit/reset, independence from artwork assignment. |
| Status bar | NX733J verified for whole-bar tint at 79%, inside battery digits, dual rows with 5G, Wi-Fi, Vector and HeartyService monochrome plates | Check tint with iOS off, SIM removal, SF weight extremes, zero limit and stock restoration. |

## Recent work (`nebula-theme-studio`)

- **Notification bar** — Independent shadow opacity sliders and preview. Verified on NX733J.

- **2026-12-31 — Launcher widgets** — Restored global glass appearance on NX733J. [Widget fixes and verification](seenbugs.md#launcher-widget-fixes)

- **2026-12-31 — Keyboard contrast:** Light sheets use #CBD1DA with existing opacity for live blur and fallback. QQ bitmap key faces inset 2.5 dp horizontally and 3.5 dp vertically. Verified 9/26-key layouts on NX733J Settings search.
- **2026-12-31 — Settings search:** Dock the complete homepage search row. On NX733J, WLAN and 开发 returned results after cold start. [Settings and IME evidence](seenbugs.md).
- **2026-12-31 — Doubao:** Hide the keyboard bitmap and candidate toolbar under ToolboxKeyboardView while retaining the live glass sheet. NX733J verified both pages, Back and reopen. Debug tests and assembly passed.
- **2026-12-31 — iFlytek:** Hide the grid visually while the spacebar speech menu is shown, preserving touch handling and the live glass sheet. Use regular text for selected oversized icon-font labels in InputGridRootView. Check glyph mappings after host upgrades.
- **2026-12-31 — Sogou:** Inset wide nine-patch key faces by 3 dp without changing hit areas. Clear the split logo and candidate backgrounds in 拼音大九键. Preserve ToolkitBounceContainer background and outline for the logo menu. Tested on standard Sogou, Nubia variant pending.
- **2026-12-31 — Palm 5.0.1:** NX733J native startup SIGSEGV with Vector 2.2 even before deferred hooks. Removed Palm from recommended and active module scope. Stock service binds again.
- **2026-12-31 — WeType key shadows:** Match translucent black strips by geometry before the alpha cutoff. NX733J Chinese QWERTY showed 34 shadows (39 px tall) in both themes. Dark mode uses alpha 0x8C, light uses 0x26 and 0x3F. Debug tests and assembly passed.
- **2026-12-30 — Multi-IME Liquid Glass (`ImeGlass`):** Universal glass engine for QQ, WeType, Sogou, Sogou Nubia, Doubao, and iFlytek (Baidu excluded: has built-in toggle), with installed-IME scope filtering (`GlassViewModel.missingKeyboardScope`, `KeyboardScopeRow`). Handles multi-process services, `#inputArea`+`#candidatesArea`, `updateDisplayListIfDirty()`/`draw`, HW `BaseRecordingCanvas` + SW `BaseCanvas` (clear anti-ghosting), and sampled `NinePatchDrawable` keycaps. Verified: debug/unit/release/lint + `META-INF/xposed/*` (7 keyboard pkgs); live screenshots across 6 IMEs, clean crash log, `log.tag=S`.
- **2026-12-30 — Gboard Liquid Glass & Global Search top blur:** Added `Surface.KEYBOARD` (`Shapes.keyboardCorner`) and `GboardGlass` using SurfaceFlinger `BackgroundBlurDrawable` across portrait, landscape+extract, and floating modes, translucent keycaps, crisp long-press popups, and empty-clipped `DecorView` draws. Unclipped `zsearch` top containers with `topEdgeLens`. Verified: debug/unit/release/lint + Xposed metadata; NX733J restart & user confirmation, clean crash log.
- **2026-12-30 — Contacts dial pad fixes (`AppGlass` / `AppMirror`):** Classified `#new_call_button` as `Role.OVERLAY` synced to `panelLifts`, suppressed `#space` solid backdrop, expanded lifted `clipBounds.top` to preserve corners/shadow, and propagated cumulative `hostScaleX`/`hostScaleY` for 0.85× one-hand mode. Verified: debug/unit + NX733J cold restart, user confirmed, clean logs.
- **2026-12-30 — System apps UI refinement, Search auto-focus & Contacts headers:** Extended gradient-blur headers (Files, Settings Homepage, Clock), unified compact tab pill insets (`TAB_INSET_DP = 4f`) and 46 dp buttons (`alignRows`), guarded `placeDock` parent clamp (Messages), fixed `zsearch` re-entry auto-focus/IME (`visibleInContent` + `showSoftInput`), and counter-translated Contacts section headers (`hookContactsDecor`). Verified: debug/unit + NX733J visual checks across 8 apps & Search IME re-entry, clean logs.
- **2026-12-30 — Battery / touch-driven native-fps rendering ([log](log/2026-12-30-battery-touch-driven-rendering.md)):** Cached static `RenderNode`s (`OffscreenView.contentVersion`) and multi-radius `WallpaperBackdrop.sharedBlurred`; made `AppGlass` touch-driven (native fps during animations, 0 fps idle) and scoped shade/CC/volume capture (native fps 5 s post-touch, 10 Hz idle, paused screen-off). Verified: debug/unit + NX733J restarts, clean crash log.
- **2026-12-30 — Lock card flicker & clock morph ([log](log/2026-12-30-lock-card-flicker-and-clock-morph-fix.md)):** Eliminated `LockSceneBackdrop`/`GlassText` `mRenderNode` poisoning via per-depth pool and capture guard; kept clock Liquid Glass live at native fps with anisotropic `sdfScale`, 3-entry endpoint SDF cache, and settled `ClockFace` anchor reuse. Verified: debug/unit + NX733J SystemUI restart, user confirmed.
- **2026-12-30 — Panel dynamic ink flip ([log](log/2026-12-30-panel-dynamic-ink-fix.md)):** Switched `SystemUiPanels` ink contrast to settled dim, cleared caches on close, forced fresh `LumaMap` + post-motion settle recheck, scoped sampling to same-root on-screen views, added `debug.nebula.inktrace`. Verified: debug/unit + NX733J zero flips, clean logs.
- **2026-12-29 — Notification centre missing blur:** Per-surface `PanelBlur` nodes, `radius > 0` open tracking, stale teardown filtering, empty-`excludes` retry. Verified on NX733J.
- **2026-12-25 — R20 dialogs & headers:** Fixed invisible Settings bottom sheets (empty-clip `DecorView.drawBackground`) and header overlap. Verified on NX733J.
- **2026-12-24 — R23/R24 (`1f3535a`):** Debug/unit/release/lint gates passed (13 tests; Xposed metadata verified). Installed on NX733J; live verification pending.

## Milestones

| IDs | Outcome |
| --- | --- |
| R0–R7 | Xposed reshaper pivot, settings hub, icon parsing, live launcher hooks. |
| R9–R12 | iOS icon looks, sizing, lens optics, in-place editors, Style/Settings split. |
| R13–R17 | v1.0.0–v1.1.1: expanded coverage, lock deck fixes, AOD clock morph. |
| R18–R22 | v1.2.0: libxposed API 102, perf cleanup, experimental System apps glass, glass controls. |
| R23–R24 | Per-component icon overrides and non-destructive tone curves. |

Archive: [release notes](release-notes/), [seenbugs.md](seenbugs.md), `git show 1f3535a:docs/MERGE_PLAN.md`.
