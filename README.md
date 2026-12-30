# Nebula Theme Studio (星云Studio)

> **Branches of this repository:**
> [Theme Porter (`master`)](https://github.com/nathanatgit/ThemePorter/tree/master) ·
> **Nebula Theme Studio (`nebula-theme-studio`, you are here)** ·
> [nebulaColorize (`nebula-colorize`)](https://github.com/nathanatgit/ThemePorter/tree/nebula-colorize)

An Xposed module that reshapes the NebulaAIOS interface on ZTE / nubia phones. It was built and tested on the Nubia Z70 Ultra (NX733J) with Android 16. It adds Liquid Glass to the launcher, lock screen, notifications, control centre and volume panel, and draws iOS-style home-screen icons live in the launcher.

It replaces both earlier projects in this repository: the [nebulaColorize](https://github.com/nathanatgit/ThemePorter/tree/nebula-colorize) glass module, and the icon handling of [Theme Porter](https://github.com/nathanatgit/ThemePorter/tree/master). Theme Porter is still the tool to use if you have no root, because it builds a normal `.zmtp` theme.

It needs **Vector or LSPosed**. Without the module enabled, the app still opens and keeps its settings, but nothing on the phone changes. Everything runs offline. The only network request is **Check for updates** (Settings → About), which asks GitHub for a newer release only when you tap it.

**Download:** [latest release](https://github.com/nathanatgit/ThemePorter/releases/latest) (v1.3.0).

## What it looks like

All screenshots are from an NX733J running the module.

<table>
  <tr>
    <td align="center"><img src="docs/images/home_dark.jpg" width="240" alt="Home screen with Dark icons, glass folders, glass dock and glass widgets"><br><sub>Home: Dark icons, glass folders, dock and widgets</sub></td>
    <td align="center"><img src="docs/images/lock.jpg" width="240" alt="Lock screen with a glass clock, glass notification card and glass shortcuts"><br><sub>Lock screen: glass clock, cards and shortcuts</sub></td>
    <td align="center"><img src="docs/images/control_centre.jpg" width="240" alt="Control centre with refractive glass tiles"><br><sub>Control centre: tiles refract what is behind the panel</sub></td>
  </tr>
  <tr>
    <td align="center"><img src="docs/images/notifications.jpg" width="240" alt="Notification centre with glass media and notification cards"><br><sub>Notification centre</sub></td>
    <td align="center"><img src="docs/images/icon_editor.jpg" width="240" alt="Icon editor sheet opened on the home screen"><br><sub>Editing icons on the home screen</sub></td>
    <td align="center"><img src="docs/images/home_clear_preview.jpg" width="240" alt="Home screen previewing the Clear icon appearance in the editor"><br><sub>Live preview of the Clear appearance</sub></td>
  </tr>
</table>

### The app

<table>
  <tr>
    <td align="center"><img src="docs/images/app_style.jpg" width="240" alt="Style tab: gallery of real previews and the shared glass look"><br><sub>外观调整 / Style: real previews of each part, shared glass look</sub></td>
    <td align="center"><img src="docs/images/app_icons.jpg" width="240" alt="App icons page: preview, appearance, shape and size"><br><sub>App icons: appearance, shape and size, icon source</sub></td>
    <td align="center"><img src="docs/images/app_settings.jpg" width="240" alt="Settings tab: module status, part switches and backup"><br><sub>设置 / Settings: module status, part switches, backup</sub></td>
  </tr>
</table>

## Setup

1. Install the APK from the [releases page](https://github.com/nathanatgit/ThemePorter/releases/latest).
2. In Vector / LSPosed, enable **Nebula Theme Studio** for its suggested scope:
   - launcher `com.zte.mifavor.launcher`
   - System UI `com.android.systemui`
   - lock screen `com.zte.mfvkeyguard`
   - widget board `com.zte.mifavor.miboard`
   - Settings `com.android.settings` (system app icons; optional)
   - ZSound `com.zte.zsound` (per-app volume panel; optional)
3. Open the app and tap **重启界面 / Restart UI** next to the module status, or reboot.

## What it changes

### Home screen icons

Open **App icons** in the app, or edit on the home screen itself (long-press the home screen → Nebula row, or the edit-mode **图标** button).

- Appearances **Default · Dark · Clear · Tinted**, each with **Auto / Light / Dark** variants. Tinted has a tint hue and saturation, a separate glyph tint, and tint intensity.
- Icon shape and size: corner radius from Nubia's own up to 50 %, with continuous (G2) corners, and size 70–130 %.
- Icon source: the **current theme's icons** (the default), an installed icon pack, an icon-pack APK file, or a MIUI / HyperOS `.mtz`. Apps the source doesn't cover are restyled from the launcher's own icon. Flat icon-pack art can be separated from its background so that Dark, Clear and Tinted treat it like a layered icon.
- Recents and system app icons (Settings, System UI) are restyled the same way.
- Icons are restyled when the launcher draws them. Done saves your changes and Cancel restores the previous style.

### Liquid Glass parts

Each part has its own switch. It can follow the shared glass look or use its own look: blur, tint, glow and light angle, refraction, dispersion, frost and outline. Light and Dark presets switch with the system dark mode.

- **Home screen:** folders, long-press menu, dock panel, clock widget, app widgets and widget board cards. The dock and the shapes of folders and widgets each have an editor on the home screen. Each widget also has its own corner, text colour and glass settings.
- **Lock screen:** clock, date and lunar date, widgets, bottom shortcuts, notification cards and the media player. Notification cards and the media player stack into an iOS-style deck. The clock can be resized and made bolder. The glass refracts whatever the lock screen shows, including pictures from the swipe-left gallery. When the screen turns off, the clock morphs smoothly into the always-on display.
- **Notification centre and control centre:** cards and tiles refract a live capture of what is behind the panel, apps included. Text switches between white and black to stay readable.
- **Volume panel:** the volume flyout, its music button, the volume bars and the per-app volume panel.

### Backup

Export and import all settings as one JSON file. Backups from nebulaColorize import too.

## Building

From the repo root with JDK 21:

```sh
./gradlew testDebugUnitTest assembleDebug
```

In Windows PowerShell, use `.\gradlew.bat` instead. See the [contributor guide](AGENTS.md#workflow-and-verification) for release checks.

## Docs for developers

Start with the [contributor guide](AGENTS.md). Open the [task tracker](docs/MERGE_PLAN.md) for current work or the [device handoff](docs/HANDOFF.md) for on-device testing. The guide links to other references by task.
