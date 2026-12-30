# NX733J device handoff

Runtime diagnosis and installation notes. See [MERGE_PLAN.md](MERGE_PLAN.md) for pending checks and [LIQUID_GLASS_PORT.md](LIQUID_GLASS_PORT.md) for rendering/host details.

## Build & NX733J device

- **Baseline:** Nubia NX733J, Android 16, Vector 2.2 (libxposed API 102). App ID: `com.nathanhanapps.nebulathemestudio`; entry: `NebulaModule`.
- Before testing SystemUI hooks, confirm ADB module-disable access. Install with `adb install -r`, then restart only the affected host (cold-restart scoped stock apps).
- **Logging:** `adb shell setprop log.tag I`, filter `adb logcat -s NebulaGlass` to verify hooks installed, then inspect `adb logcat -b crash`, deaths, and `dumpsys gfxinfo`. Always restore `adb shell setprop log.tag S` and reset any `debug.nebula.*` properties afterward.
- Vector retains manual scopes; compare with [`scope.list`](../app/src/main/resources/META-INF/xposed/scope.list) (includes Clock and Gboard) and add missing hosts via **System apps → Add to scope**, **Keyboard → Add to scope**, or Vector.

## Settings & migration

- `SettingsStore` mirrors prefs into libxposed remote preferences (`HookSettings` reads them) with a signature-protected change broadcast; `LayoutProvider` serves icons read-only to the launcher.
- Upgrading API 82 → 102 requires Backup before and Restore after (remote prefs are not migrated). JSON backups exclude icon PNGs, per-component overrides, and tone curves.

## Runtime diagnosis

| Area | Start with |
| --- | --- |
| Launcher icons | `LauncherIcons` / `IconRestyler`: check signatures, precedence, cache invalidation across workspace, dock, folders, drag. Clear uses live lens outside folders. |
| Lock screen | Drawn in SystemUI. Swipe-left magazine is a plugin view (`WallpaperBackdrop`), not a wallpaper change. Clock height morphs reuse the settled `ClockFace` anchor and scale the baked SDF anisotropically in `TEXT_LENS_AGSL` (`GlassText` keeps a 3-entry endpoint cache and allows `OffscreenView` backdrops during capture). |
| Lock deck | Check `restoreStackedCards` / `unpin`, `debug.nebula.decktrace`, and [FLICKER_PLAYBOOK.md](FLICKER_PLAYBOOK.md). `LockSceneBackdrop` uses a per-depth pool (`MAX_LOCK_CARD_DEPTH`) so capturing behind cards never poisons their HWUI `mRenderNode`s with flat skin. |
| Shade, CC, volume | `SystemUiPanels` uses per-surface `PanelBlur` nodes (`NOTIFICATION`, `CONTROL_CENTER`, `VOLUME`), tracks open state from `radius > 0`, runs real-time capture at `Display.getRefreshRate()` during touch/motion (+ 5 s hold, then 10 Hz idle; paused on screen-off) with open-panel-scoped invalidations (`redrawOpenPanelCards`), evaluates foreground ink against settled dim (`settledWindowScrim`/`settledCardScrim`), resets ink/luma caches on close, scopes sampling to visible same-root on-screen cards, and rechecks after settle (`debug.nebula.inktrace`). Keep stock drawables; detail menus keep stock ink. |
| System apps | `AppGlass` / `AppMirror`: mirrors stay above recorded owner content; `WindowBackdrop` records `decor` + `content` once per interactive frame into a shared `RenderNode`; live updates are touch-driven at native screen refresh rate until animations end (up to 5 s post-touch ceiling) then 0 fps idle; menus/dialogs refract owner snapshots; never skip `DecorView.drawBackground` on dialog roots (run into empty clip); Contacts dial pad uses `Role.PANEL` (`#dialpad_container`, scale-aware for 0.85× one-hand mode and unclipped across its upward lift), `Role.OVERLAY` (`#new_call_button`, synced to `panelLifts` above the panel), and suppresses `#tokeylayout`/`#space` solid backdrops; Global Search (`com.zte.mifavor.zsearch`) unclips top scroller containers (`openZSearchTop`) and paints a top `edgeGlass` gradient blur (`topEdgeLens`). |
| Keyboard (Gboard & IMEs) | `GboardGlass` (`com.google.android.inputmethod.latin`) and `ImeGlass` (QQ `com.tencent.qqpinyin`, WeType `com.tencent.wetype` / `:hld`, Sogou `com.sohu.inputmethod.sogou` & `.nubia`, Palm `com.xinshuru.inputmethod` / `.service`, Doubao `com.bytedance.android.doubaoime`, iFlytek `com.iflytek.inputmethod`; Baidu excluded because it ships a built-in Liquid Glass toggle): use `ViewRootImpl.createBackgroundBlurDrawable()` under `GlassSkin.drawPanel` for docked portrait/landscape, floating, and landscape fullscreen extract (`extractArea` / `ExtractEditText` / `ExtractButton`). Never skip `DecorView` root draws (run into empty clip or HWUI leaves an empty blur across mode/orientation transitions). `ImeGlass` hooks `View.updateDisplayListIfDirty()`, both `BaseRecordingCanvas` (HW) and `BaseCanvas` (software keyboard-bake bitmaps with `PorterDuff.Mode.CLEAR`), and sampled `NinePatchDrawable` keycaps. Restart IMEs by killing their PID (`kill $(pidof <proc>)`) rather than `am force-stop` (which can unregister them from `ime set`). Debug broadcasts (`DUMP` permission): `am broadcast -a com.nathanhanapps.nebulathemestudio.GBOARDGLASS --es mode glass\|stock\|dump` (filter `gboardtree`) and `am broadcast -a com.nathanhanapps.nebulathemestudio.IMEGLASS --es mode glass\|stock\|dump [--es pkg <pkg>]` (filter `imetree` / `imetrace`). |

View-tree dump (`DUMP` permission):

```sh
adb shell am broadcast -a com.nathanhanapps.nebulathemestudio.APPGLASS --es mode dump
```

Filter `apptree` in `NebulaGlass`. See [pending device checks](MERGE_PLAN.md#pending-verification) and `git show 1f3535a:docs/HANDOFF.md` for prior measurements.
