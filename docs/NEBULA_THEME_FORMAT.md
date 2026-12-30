# NebulaAIOS theme format (.zmtp)

> **Status (2026-12-01, Phase R):** Nebula Theme Studio only **reads** `.zmtp` themes as an icon source (`ZmtpSource`, `NubiaThemes`). It no longer builds or exports `.zmtp` archives; export/variable-shape notes below are kept as format reference for how NebulaAIOS and `ZteSystemApps` naming work.

Evidence: stock themes `default_theme_04`, `13`, `49`, `60` (Theme Version `16.0.1`), community ports, and `com.zte.beautify` / `com.zte.mifavor.launcher` / `services.jar` / `framework.jar` on NX733J (Android 16).

## 1. Outer archive & metadata

Plain ZIP (DEFLATE, no directory entries, alphabetical in stock themes):

| Entry | Content |
|---|---|
| `description.xml` | Theme metadata |
| `wallpaper/wallpaper1.jpg`, `lockscreen/wallpaper1.jpg` | 1216×2688 wallpapers (`.png` / `wallpaper169.*` also accepted) |
| `overlays/{androidzte,com.android.settings,com.android.systemui}/resources.apk` | Unsigned resource-only overlay APKs (`hasCode=false`, `priority=1`) |
| `overlays/com.zte.mifavor.launcher.resource/raw/icons_cur.zip` | Launcher icons & dynamic assets |
| `preview/preview00.jpg`…`05.jpg`, `preview/1.mp4` | 1080×2400 previews, optional video |

`com.android.server.ThemeService` reads four keys from `description.xml`: `Theme Version` (`16.0.1`), `recompiled` (`true`), `isSupportIconShapeChange`, and `defaultIconShape` (`config` in `04`; `config_1` in `13`/`49`). Other keys (`id`, `label-*`, `author`, `LockScreenWallpaperType`, etc.) are metadata for the Themes app.

## 2. `icons_cur.zip` & icon naming

All files live under `icon/`.

### App icon stems

```text
<package (. → _)>-<activity class (. → _)><suffix>.png
com_tencent_mm-com_tencent_mm_ui_LauncherUI_back.png
```

- Usually uses the launcher activity's full class name; some stock system entries use a short name (`com_android_messaging-ui_conversationlist_ConversationListActivity`), so system apps preserve stock stems verbatim.
- **Package-only names** (`com_tencent_mm.png`) are an official fallback: `IconPackHelper.reNameIconFile` strips missing activities to `pkg[_back|_front].png`.
- **One file per assigned system app (confirmed NX733J):** Writing multiple stems for the same package (e.g. stock stem + real device activity + package-only for `com.android.gallery3d`) lets pack defaults override manual icons. Stock themes ship one stock stem per system app (even when the named activity is absent, as with Messages, Weather, AI Assistant, Compass, Wallet, Community).
- Themes app preview card reads `NebulaSpec.PREVIEW_STEMS` (notepad, recorder, calculator, camera, Chrome, contacts/dialer, gallery, settings, Google Photos, WeChat, QQ, phone manager, clock, files).

### Variable-shape vs fixed-shape files

| | Variable shape (`04`, `13`, `49`) | Fixed shape (`60`) |
|---|---|---|
| Per app | `_back.png` (opaque full-bleed) + `_front.png` (glyph in middle ~50–170 px), 216×216 | Flat `.png`, 156×156 |
| Preview stems | Also `_square.png` (216) + pre-clipped flat `.png` | — |
| Shapes | `config.xml` (circle), `config_1` (squircle), `config_2` (rounded square), `config_3` (leaf), `config_4` (teardrop) | Single `config.xml` (squircle) |

Shapes are 100×100 SVG paths in `<string name="config_icon_zte">`.

### Launcher assets

Variable-shape themes ship 5 variants (`<base>_config[_1.._4].png`); fixed themes ship `<base>.png`:

- `theme_mask_icon` (156×156, solid black shape)
- `theme_folder_icon` (216/156, white α=153; absent in `49`/`60`)
- `theme_folder_add` (156×156, dashed outline + `+`)
- `theme_dynamic_calendar` (4992×156 or 6656×208; 32 frames: days 1–31 on transparency + frame 31 shaped background)
- `theme_dynamic_clock` (468×156 or 624×208; 3 frames: hour hand, minute hand, dial; hands point to 3 o'clock → rotate MIUI 12-o'clock hands +90°)

Single-copy files:
- `theme_shortcut_bg_settings.png` (216/156)
- `theme_bg_icon-0_65.png`, `theme_bg_icon-66_100.png` (light/dark fallback plates selected by icon brightness)
- `theme_info_dynamic_calendar.xml` (`showWeekInfo`, `paddingTop`, `textColor`, `textSize`)
- `theme_info_icon.xml` (optional list of layered icons; absent in `49`)
- `theme_info.xml` (`overlapBg=1` in community fixed ports) & `theme_icon_effect_top.png` (MIUI `icon_border`)

## 3. How NebulaAIOS applies themes (`services.jar` / `framework.jar`)

1. Theme name = **filename without extension**, cached at `/data/resource-cache/cache/<name>` (`persist.sys.theme_icon_name`).
2. `icons_cur.zip` unpacks to `/data/resource-cache/cache/icon-cache/icon/icon`; `ThemeService.reNameIconForShapePic` copies the active `config*` variants to plain names.
3. `IconPackHelper.readShapeDrawable` wraps `_back`/`_front` in `AdaptiveIconDrawable` (drawn at **1.5× zoom**, middle 2/3 visible; confirmed 1.48–1.52× on device).
4. `AdaptiveIconDrawableMifavor` applies the `config*.xml` mask **only when the theme name starts with `default_theme_`**.
5. The Themes app (`IconChoosePresenter`) only shows the shape picker for presets in `ThemeResource_MFV.apk` `res/mw.xml` (`default_theme_04/13/49`), sending `com.zte.theme.ICON_SHAPE_CHANGE` (`androidzte.permission.ZTE_THEME_CHANGE`).
6. `IconPackHelper.translateToShapeIcon` masks unthemed apps with `theme_mask_icon` + brightness-matched `theme_bg_icon-*`.
7. **Translucent `_back` unsupported (confirmed NX733J):** partial alpha on variable-shape `_back` layers blends against black instead of wallpaper; all stock `_back` interiors are opaque.

## 4. Source mappings (used by `:core-porter`)

### MIUI `.mtz` → Studio / Nebula
- `description.xml` → metadata; `wallpaper/default_[lock_]wallpaper.jpg` → wallpapers (MIUI MAML lockscreens do not port).
- Nested `icons` ZIP → `res/drawable-xxhdpi/<pkg>.png` (168–224 px), mapped via launcher activities, `ZteSystemApps` aliases, and stock stems.
- `icon_mask` / `icon_pattern` / `icon_border` / `icon_folder` → mask / fallback plates / top overlay / folder icon.
- `fancy_icons/com.android.calendar/*` & `com.android.deskclock/{bg,hour,minute}.png` → calendar strip & clock strip (+90° hand rotation).

### Icon pack APK → Studio / Nebula
- `appfilter.xml` `<item component="ComponentInfo{pkg/cls}" drawable="…"/>` → component + installed launcher activity + `ZteSystemApps` aliases.
- `<iconback>` / `<iconmask>` / `<iconupon>` / `<calendar prefix="…">` → plates, mask, overlay, calendar days.
- Drawables resolve via `resources.arsc` (supports obfuscated packs; vector-only packs unsupported). Wallpapers ≥ 480×480 under `wallpaper*` are discoverable.
