# Static analysis of the scoped system APKs

> Draft. Written for: whoever picks up hook work on the NX733J (nebulaAiOS) build and needs the class names, versions and manifest facts without re-pulling the APKs.

## Purpose

The Xposed/Vector module hooks four packages (the Vector scope, listed in `app/src/main/res/values/scope.xml`). The hook code refers to their classes by string name, and those names are only valid for the exact build on the device. This document records the build identities, decompiled-source locations and the status of every class the hooks look up, so a hook can be checked against the APK before it is run on the phone.

## Build under analysis

Device `320146880841`, model NX733J, product `CN_PQ84A01`. All four APKs are versioned `16.0.x` with `targetSdkVersion` 36. The SystemUI manifest carries the build string `MiFavor 16.0.010.001 2026-07-27 11:32`.

| Package | APK on device | Version | MD5 | Size | minSdk / targetSdk | Decompiled `.java` |
|---|---|---|---|---|---|---|
| `com.zte.mifavor.launcher` | `/system_ext/priv-app/Launcher_MFV/Launcher_MFV.apk` | 16.0.010.000.2608051737 | `1360fc1f4715c8fe928abff625cc6a84` | 32,772,611 B | 31 / 36 | 4,556 |
| `com.zte.mfvkeyguard` | `/system/priv-app/MFVKeyguard_MFV/MFVKeyguard_MFV.apk` | 16.0.000.000.2607071608 | `1db5f990916357dc630da1deea2417c5` | 76,891,933 B | 26 / 36 | 5,878 |
| `com.zte.mifavor.miboard` | `/system/priv-app/MiBoard/MiBoard.apk` | 16.0.010.000.2607311623 | `4b6997a98f6ed64519a723e67448019c` | 26,944,253 B | 28 / 36 | 6,858 |
| `com.android.systemui` | `/system_ext/priv-app/SystemUI_MFV/SystemUI_MFV.apk` | 16.0.000.101.2608051725 | `be988183977cc2a36d02ffbdf1a3f847` | 287,213,844 B | 31 / 36 | 18,462 (13,225 classes) |

Hashes were checked against the device after the pull. If the package is updated, these values change and the hook checks below must be run again.

## Where things are

- APKs: `analysis/apk/` (gitignored)
- Decompiled sources: `analysis/work/<name>/sources/`
- jadx logs: `analysis/work/<name>.jadx.log`
- Hook class-name literals: `analysis/work/hook-class-literals.txt` (39 entries, generated from `xposed-hooks/src/main/java/dev/nebula/glass/hook/`)
- SystemUI manifest dump: `analysis/work/SystemUI_MFV.manifest.xmltree`

Both `analysis/apk/` and `analysis/work/` are in `.gitignore`. Nothing under `analysis/` is committed.

## Hook target check

Every `com.android.*` or `com.zte.*` literal in the hook code was looked up in the decompiled sources.

**SystemUI (`com.android.systemui`) — all present**
- `com.android.systemui.statusbar.KeyguardAffordanceView` (`KeyguardGlass.kt`)
- `com.android.systemui.statusbar.notification.row.NotificationBackgroundView` (`SystemUiPanels.kt`)
- `com.zte.controlcenter.view.ControlCenterMediaPlayerView`
- `com.zte.feature.dynamicisland.NotificationMediaPanelBackground`
- `com.zte.feature.dynamicisland.NotificationMediaPanelNoBlurBg`
- `com.zte.feature.keyguardwidget.KeyguardWidgetContainer`
- `com.zte.mifavor.qs.QSDetail`
- `com.zte.qs.tileimpl.QSTileViewCircle`
- `com.zte.qs.tileimpl.QSTileViewWide`

**Launcher (`com.zte.mifavor.launcher`) — all present**
- `com.android.launcher3.Hotseat`, `Workspace`, `folder.Folder`, `folder.FolderIcon`
- `com.android.launcher3.popup.PopupContainerWithArrow`, `views.OptionsPopupView`, `views.ScrimView`
- `com.android.launcher3.allapps.LauncherAllAppsContainerView`, `widget.WidgetsBottomSheet`
- `com.android.launcher3.oneshot.OneShotBlurLayout`, `pageindicators.PageIndicatorDots`, `hotseat.HotseatRecentCellLayout`

**Keyguard (`com.zte.mfvkeyguard`) — all present**
- `com.zte.lockscreen.base.clockView.{ClockView, SingleClockView, DoubleClockView, ClockStatusView}`
- `com.zte.lockscreen.base.clockView.single.DateView`
- `com.zte.lockscreen.base.lockView.{BaseLockView, ImageLockView, CustomImageView}`

**MiBoard (`com.zte.mifavor.miboard`) — all present**
- `com.zte.mifavor.miboard.contents.views.g` (`BoardGlass.kt`)
- `com.zte.mifavor.miboard.contents.express.ExpressCard` (`BoardGlass.kt`)

**Not targets (ignore)**
- `com.android.launcher3.blur.$suffix` is a template artifact left in the literal scan, not a class.
- The bare package names `com.zte.mifavor.launcher`, `com.zte.mifavor.miboard` and `com.zte.mfvkeyguard` are scope identifiers, not classes.
- `com.zte.mifavor.keyguard.personalclock.{MyLockScreenSettingsActivity, MyDepthLockScreenEditActivity}` resolve in the SystemUI sources. They are referenced by name in the hook code; check the hook call site to confirm whether they are targets or only launch intents.

## SystemUI manifest

- `sharedUserId="android.uid.systemui"`.
- 19 `<receiver>` entries. Examples of ZTE receivers (not yet checked against the hook code): `com.zte.mifavor.keyguard.DepthInternalBroadcastReceiver`, `com.zte.feature.dynamicisland.IslandCodeBroadcastReceiver`, `com.zte.feature.notification.widget.NotifWidgetProvider`, `com.zte.toolsdk.producer.{ToolsReceiver, RemoteViewsReceiver}`.
- Providers with ZTE authorities: `com.android.systemui.zte`, `com.zte.feature.doze`, `com.zte.feature.doze.notification`, `com.zte.feature.dynamicisland.settings`, `com.zte.feature.dynamicisland.settings.fullscreen`, `com.zte.mifavor.keyguard.settings`, `com.zte.toolsdk.consumer.SharedPrefsContentProvider`.
- Permissions used by ZTE components: `zte.permission.START_GESTURE_GUIDE`, `com.zte.systemui.permission.SHELL_PROXY_SERVICE`.

The module's settings broadcast is protected by a signature permission (see `docs/HANDOFF.md`). The receivers above are the ZTE side of that surface; check their `android:exported` and `android:permission` values before sending any broadcast from the settings app.

## Decompile notes

- jadx 1.5.7 (`bin/jadx`, not the `.bat`, which exits silently on this machine).
- SystemUI only decompiles with one thread and a capped heap:
  `JAVA_OPTS="-Xmx3g" jadx -j 1 -r --no-debug-info -v -d analysis/work/SystemUI_MFV analysis/apk/SystemUI_MFV.apk`
  Runs with `-j 2`, `-j 6` or a 2 GB heap failed with DOS errno 1455 (commit memory) or exited with no log.
- Exit code 3 on all four is normal: some methods fail to decompile (for example `androidx.exifinterface` and `material.carousel` in SystemUI). Check the `.jadx.log` for the failing methods before trusting a particular method body.
- `-r` skips resources, so layouts and XML are absent from `analysis/work/`. Use `aapt2 dump xmltree` on the APK for those.
- aapt2 is a Windows binary: pass it Windows paths (`cygpath -w`). Bash-built `\\` paths break silently.

## Open items

- Method-level checks are not done. The hooks rely on method names and signatures too, not only class names; those need checking against the decompiled sources before each hook change.
- Resource-level checks (layout IDs the hooks read by name) are not done.
- The decompiled code is the release build. Verify any hook point with a live `log.tag I` capture (remember to restore `log.tag S` afterwards) before depending on it.
- Rerun the whole check whenever a scoped package updates. The version and MD5 table above identifies the build the notes apply to.

## Reproducing

1. `adb -s <serial> pull <device path> analysis/apk/` for each row above; compare MD5 with `md5sum`.
2. Get jadx 1.5.7 from the `skylot/jadx` GitHub releases and run it per the decompile notes.
3. Rebuild the literal list: `grep -rhoE '"(com\.(android|zte)\.[A-Za-z0-9_.$]+)"' xposed-hooks/src/main/java/dev/nebula/glass/hook | tr -d '"' | sort -u`
4. For each literal, check that `<source>/<path>.java` exists in the APK whose package owns it.
