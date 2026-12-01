# nebulaColorize handoff

Current state as of 2026-11-21. Start here. Per-surface engineering details, measurements and gotchas are in [LIQUID_GLASS_PORT.md](LIQUID_GLASS_PORT.md). The device baseline and the original lock-screen plan are in [PORT_PLAN.md](PORT_PLAN.md). Open user requests are in [todo.txt](todo.txt).

## Goal

nebulaColorize is an Xposed module that gives NebulaAIOS (Nubia Z70 Ultra, NX733J) a ColorOS 17 feel. It applies the Liquid Glass optics from [QWEA0/Liquid-Glass-Android](https://github.com/QWEA0/Liquid-Glass-Android) to the launcher, the widget board, the lock screen, notifications and the control centre.

## User decisions

- **Identity:** the module is named **nebulaColorize**, package `com.nathanhanapps.nebulaColorize`. The Kotlin sources stay in `dev.nebula.glass`.
- **Lock clock, date and lunar date:** these are glass *text* drawn on the host TextViews. The old editor-based glass clock is retired, and its code is archived, uncompiled, in `xposed-android/attic/clock/`.
- **Shapes:** Nubia's shapes are kept, and glass replaces fills only. The long-press icon row's `pill` style is kept as an alternate.
- **Dock:** bare by default, matching ColorOS. A glass dock is opt-in.
- **Settings model:** one Glass intensity (0–200 %), one Edge glow (0–300 %) and one Accent colour for every surface. Each surface has only an on/off toggle.
- **Out of scope:** the "Ask anything" capsule. Picture-only widgets such as KWGT stay stock; a mask-shaped attempt was removed.

## Surfaces

The scope ticked in Vector is `com.zte.mifavor.launcher`, `com.android.systemui`, `com.zte.mfvkeyguard` and `com.zte.mifavor.miboard`. Vector stores the scope by *package*, so if the applicationId changes, the user must enable the module again.

| Surface (`Surface.*`) | Host class | Hook | Default |
| --- | --- | --- | --- |
| Folder tiles `FOLDER` | `TransformFolderIcon` / `X1.a` | `LauncherFolders.kt` | on |
| Long-press menu `POPUP` | `PopupContainerWithArrow` | `LauncherPopup.kt` | on, `native` shapes |
| Dock `DOCK` | `Hotseat` | `LauncherDock.kt` | off |
| Home clock widget `HOME_CLOCK` | `appwidget_text_time_mfvclr` / `_day_week_mfvclr` | `LauncherClock.kt` | on |
| App widgets `HOME_WIDGET` | `AppWidgetHostView` (`launcher3.widget.U`) | `LauncherWidgets.kt` | on |
| Widget board `WIDGET_BOARD` | `miboard` `contents.*Card` | `BoardGlass.kt` | on |
| Lock clock/date/lunar `LOCK_CLOCK` | `clock_view`, `date_view`, `lunar_date_widget_horiz` | `KeyguardText.kt` | on |
| Lock widgets `LOCK_WIDGET` | `#widget_background` | `KeyguardGlass.kt` | on |
| Lock shortcuts `LOCK_SHORTCUT` | `KeyguardAffordanceView` | `KeyguardGlass.kt` | on. It adds a 52 dp circle that stock does not have; the user has not yet confirmed it. |
| Notification cards `NOTIFICATION` | `NotificationBackgroundView` | `SystemUiPanels.kt` | on |
| Control centre `CONTROL_CENTER` | `QSTileView*`, `QSDetail`, shade media panel | `SystemUiPanels.kt` | on |
| Traces | `LauncherTrace`, `KeyguardTrace`, `BoardTrace` | `SurfaceTrace.kt` | log only. Drop them from `xposed_init` for release. |

## Settings

The settings app lives in `ui/`. It opens from its launcher icon and from Vector's module settings. Settings persist in world-readable prefs (`xposedsharedprefs`) and reach the hooks live through a broadcast protected by a signature permission.

The app can't read the wallpaper image until the user grants all-files access. Until then, the ink picker uses an image the user picks.

### Shell overrides

The shell overrides are for debugging. They don't persist, and they need the DUMP permission, so they work only from the shell.

```
adb shell am broadcast -a com.nathanhanapps.nebulaColorize.DOCK         --es mode glass|raw|off|settings
adb shell am broadcast -a com.nathanhanapps.nebulaColorize.FOLDER       --es mode glass|stock
adb shell am broadcast -a com.nathanhanapps.nebulaColorize.POPUP        --es mode glass|stock --es style native|pill
adb shell am broadcast -a com.nathanhanapps.nebulaColorize.KEYGUARD     --es mode glass|stock
adb shell am broadcast -a com.nathanhanapps.nebulaColorize.KEYGUARDTEXT --es mode glass|stock
adb shell am broadcast -a com.nathanhanapps.nebulaColorize.CLOCKWIDGET  --es mode glass|stock
adb shell am broadcast -a com.nathanhanapps.nebulaColorize.DUMP         # logs each window's view tree and custom drawable fields
```

## Code map (`xposed-android/src/main/java/dev/nebula/glass/`)

- **Vendored from upstream** (MIT, commit `ea7908990247`; the licence is in `third_party/liquidglass/`): `GlassLensRenderer` (the AGSL lens, decoupled from `LiquidGlassView`), `BackdropCapture`, `GlassMaterial`, `LightSourceController`, `BackdropLuminanceMeter`, `GlassAccessibility`, `TextSdf`.
- **Lens and drawables:**
  - `LensGlass` is the rounded-rect lens. `blurRadiusOverride` is used over pre-blurred backdrops.
  - `GlassDrawable` is a background drawable that re-records when its host's screen position changes.
  - `GlassSurfaceView` and `GlassRegistry` track which views are glass and which are being captured.
- **Skin and text:**
  - `GlassSkin` is the canvas-only body, rim and sheen, used over system blurs.
  - `GlassText` and `GlassTextHost` render glass text from a `TextSdf`.
- **Backdrops:**
  - `WallpaperBackdrop` provides `shared` (the sharp home wallpaper at ½ size), `sharedBlurred` (¼ size, box-blurred) and `sharedLock` (the lock wallpaper at ½ size).
  - `CompositeBackdrop` draws the wallpaper with in-window content on top.
- **Settings:** `GlassSettings` (`Surface`, `GlassConfig`, `GlobalStyle`), `Looks` (the shared material values) and `hook/HookSettings`.
- **Debug build only:** `src/debug/.../lab/GlassLab.kt`, a launcher-shaped test bench with its own launcher icon.

## Build and device

- **Build:** Java 25 is the system default, and Gradle 8.13 cannot run on it. Set `$env:JAVA_HOME = "$env:USERPROFILE\.gradle\jdks\jetbrains_s_r_o_-21-amd64-windows.2"`, then run `.\gradlew.bat assembleDebug` in `xposed-android/`. The APK is at `build/outputs/apk/debug/nebulaColorize-debug.apk`.
- **Devices:**
  - `320146880841` is the NX733J (target).
  - `6f3e7112` is a GM1910 running the ColorOS 17 port (reference only).
  - Neither phone has a credential.
  - The NX733J's screen times out after 30 s. Wake it with `KEYCODE_WAKEUP`, then `wm dismiss-keyguard`.
- **Reload after install:**
  - launcher: `am force-stop com.zte.mifavor.launcher`, then HOME
  - SystemUI: `su -c 'kill $(pidof com.android.systemui)'`
- **Logs:** run `setprop log.tag I` before a capture and **always** `setprop log.tag S` afterwards. The tag is `NebulaGlass`.
- **After each change:** check `logcat -b crash` and the `am_proc_died` events for SystemUI and the launcher. Compare `dumpsys gfxinfo` with glass on and off over the same gestures.
- **Privacy:** don't keep screenshots that show chats, contacts, network or device names. Blur them or delete them.

## Remaining work

1. The items in [todo.txt](todo.txt): per-panel blur, accent and intensity settings for notifications, the control centre and the widget board (compare with ColorOS); the music widget glitch; clock variants and widgets without a transparent background; a restart button for the scoped packages.
2. **Lock screen:** the media card (`NotificationMediaPanelBackground`), the editor preview (in-tree `ExCropView#depth_back_wallpaper`), and confirming that AOD is untouched.
3. **Launcher:** tint the white long-press arrow (`launcher3.popup.A`). Optionally blur the home screen behind the menu, as ColorOS does.
4. **Tuning and checks:**
   - Compare against the ColorOS frames on a colourful wallpaper.
   - Check small 1×1 folders, light/dark switching, dark-mode widgets and the live-wallpaper fallback.
   - Make the settings preview use the skin for the skin-based surfaces (notifications and control centre).
5. **Cleanup:** drop the trace hooks from `xposed_init` and remove the noisy `blur.d` constructor logging.

## Risks

- **SystemUI:** repeated crashes trigger RescueParty. Every hook is guarded and falls back to stock, but each SystemUI change still needs a crash-buffer watch, with the Vector disable route ready.
- **Obfuscated names:** `X1.a`, `launcher3.widget.U`, `contents.views.g` and `launcher3.popup.A` will change between Nubia builds. The hooks log and skip a class when it's missing.
- **Git:** the repo is initialised on `master`, but nothing has been committed yet.
