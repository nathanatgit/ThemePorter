# nebulaColorize

> **Branches of this repository:**
> [Theme Porter (`master`)](https://github.com/nathanatgit/ThemePorter/tree/master) ·
> [Nebula Theme Studio (`nebula-theme-studio`)](https://github.com/nathanatgit/ThemePorter/tree/nebula-theme-studio) ·
> **nebulaColorize (`nebula-colorize`, you are here)**

> [!NOTE]
> **This module has been replaced by [Nebula Theme Studio](https://github.com/nathanatgit/ThemePorter/tree/nebula-theme-studio).** Studio has every feature below and more: iOS-style icons, glass for the volume panel, a refractive glass control centre that also works over apps, and a smooth change from the lock screen to the always-on display. It installs as a separate app, and its backup import reads nebulaColorize backups. This branch is kept for reference.

nebulaColorize is an Xposed module that adds Liquid Glass to NebulaAIOS on ZTE / nubia phones. It was built for the Nubia Z70 Ultra (NX733J) with NebulaAIOS 2 / Android 16. It glasses the launcher, widget board, lock screen, notification shade and control centre, and adds a lock-screen layout editor.

It needs **root and Vector** (LSPosed). It has no Internet permission.

**Download:** [v0.2.0](https://github.com/nathanatgit/ThemePorter/releases/tag/nebulaColorize-v0.2.0) (debug-signed) · [v0.1.0](https://github.com/nathanatgit/ThemePorter/releases/tag/nebulaColorize-v0.1.0).

Screenshots of the same glass surfaces, as drawn by its successor, are on the [Nebula Theme Studio page](https://github.com/nathanatgit/ThemePorter/tree/nebula-theme-studio#what-it-looks-like).

## Install

1. `adb install -r nebulaColorize-v0.2.0.apk` (or open the APK on the phone). Newer builds install over older ones and keep your settings.
2. In Vector, enable the module for the launcher (`com.zte.mifavor.launcher`), System UI (`com.android.systemui`), the lock screen (`com.zte.mfvkeyguard`) and the widget board (`com.zte.mifavor.miboard`).
3. In the app, tap **Apply to → Restart apps** (needs root). Don't do this while the lock-screen editor is open, or its unapplied edits are lost.

If System UI misbehaves, turn the module off in Vector and restart.

## What it changes

| Surface | Glass |
| --- | --- |
| Home screen | Folder tiles, long-press menu, clock widget, app widgets, dock |
| Widget board | Cards |
| Lock screen | Clock and dates, widgets, shortcuts, notification cards and the media player, which can stack at the bottom in iOS-style positions |
| Notification shade | Cards |
| Control centre | Tiles |

### Settings app

- **Glass tab:** choose what you're editing (all surfaces, or one of notifications, control centre, lock screen or widget board, which then gets its own look). Then set Clear or Tinted glass, the tint colour (with system-colour, wallpaper-colour and eyedropper buttons), intensity, blur, glow and dim.
- **Apply to tab:** a switch for each surface, the bottom layout for lock-screen widgets / shortcuts and notifications, clock size and boldness, Restart apps and Reset look.
- Separate **Light and Dark looks** that follow the system dark mode.
- **Widget menu:** long-press a home-screen widget to turn its glass background on or off.
- **Clock fonts** for the resized lock-screen clock (Roboto Flex, Rubik, Oswald), picked in Nubia's own editor (时钟字体).
- **Import / export** of all settings. Studio can import these backups.
- English and Chinese UI.

### Lock-screen editor

Drag the arc at the clock's lower right to resize the clock. Use the wedge for boldness, and ↺ to go back to Nubia's own clock and font. Nubia's widget picker places up to five columns. Cancel and Apply work like Nubia's own edits.

Only the one-line digital clock style can be resized.

The full list of settings and the known limits are in [release/2026-11-23/README.md](release/2026-11-23/README.md).

## Building

The Android project is in `xposed-android/` (AGP 8.13, Kotlin 2.3.20, `compileSdk 36`, `minSdk 31`, JDK 17 or newer):

```powershell
cd xposed-android
.\gradlew.bat assembleDebug
```

Hook entry points are listed in `xposed-android/src/main/assets/xposed_init`. Decompiled host APKs and docs are not tracked in this branch. [analysis/README.md](analysis/README.md) explains how the analysis tree is laid out.
