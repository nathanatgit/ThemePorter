# Nebula Theme Studio (星云Studio)

An Xposed module that reshapes the NebulaAIOS interface on ZTE / nubia phones (built and tested on the NX733J, Android 16): Liquid Glass surfaces across the launcher, lock screen, notifications and control centre, and iOS-style home-screen icons applied live in the launcher.

It needs **Vector or LSPosed**. Without the module enabled the app still opens and keeps its settings, but nothing on the phone changes. Everything runs offline: the app has no Internet permission.

## Setup

1. Install the APK.
2. In Vector / LSPosed, enable **Nebula Theme Studio** for its suggested scope: launcher (`com.zte.mifavor.launcher`), System UI (`com.android.systemui`), lock screen (`com.zte.mfvkeyguard`) and widget board (`com.zte.mifavor.miboard`).
3. Open the app and tap **Restart UI** on the status pill, or reboot.

## What it changes

**Home screen icons** (App icons page, or long-press the home screen → Nebula row / the edit-mode **图标** button to edit on the home screen itself)
- Appearances **Default · Dark · Clear · Tinted**, each with **Auto / Light / Dark** variants, tint hue and saturation, and a separate glyph tint for Tinted.
- Icon shape and size: corner radius from Nubia's own to 50 % with continuous (G2) corners, size 70–130 %.
- Optional icon source: an installed icon pack, an icon-pack APK file, a MIUI/HyperOS `.mtz`, or a Nubia `.zmtp`. Apps the source doesn't cover are restyled from the launcher's own icon.
- Changes are drawn at render time; Done saves, Cancel restores.

**Liquid Glass parts**, each with its own switch and glass look (blur, tint, glow and light angle, refraction, dispersion, frost, outline):
- Home screen: folder tiles, long-press menu, dock panel (with an on-screen dock editor), clock widget, app widgets, widget board cards.
- Lock screen: clock, date and lunar date (resizable clock with weight control), widgets, bottom shortcuts, notification cards and the media player, which stack into an iOS-style deck. The glass refracts whatever the lock screen shows, including pictures browsed from the swipe-left gallery.
- Notification cards and control-centre tiles, which refract a live capture of what is behind the panel.

**Backup**: export and import all settings as JSON (older nebulaColorize backups import too).

## Building

Windows PowerShell, from the repo root:

```powershell
$env:JAVA_HOME = "$env:USERPROFILE\.gradle\jdks\jetbrains_s_r_o_-21-amd64-windows.2"
.\gradlew.bat testDebugUnitTest assembleDebug assembleRelease
```

Release builds are R8-minified with resource shrinking; `app/proguard-rules.pro` keeps every class in `assets/xposed_init`.

## Docs for developers

- [AGENTS.md](AGENTS.md) — module boundaries, invariants, build and device rules.
- [docs/MERGE_PLAN.md](docs/MERGE_PLAN.md) — task tracker (Phase R, Section 0, is current).
- [docs/HANDOFF.md](docs/HANDOFF.md) — current state, hooked host classes, debug broadcasts.
- [docs/LIQUID_GLASS_PORT.md](docs/LIQUID_GLASS_PORT.md) — per-surface engineering notes and measurements.
- [docs/FLICKER_PLAYBOOK.md](docs/FLICKER_PLAYBOOK.md) — how flicker bugs are measured and fixed.
- [docs/NEBULA_THEME_FORMAT.md](docs/NEBULA_THEME_FORMAT.md) — the `.zmtp` format, read when importing Nubia themes as an icon source.
