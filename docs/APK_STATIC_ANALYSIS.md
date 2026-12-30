# Static analysis of scoped system APKs

Reference of NX733J (`CN_PQ84A01`, MiFavor `16.0.010.001 2026-07-27`) APK builds, decompile steps, and verified hook class names (listed in `app/src/main/res/values/scope.xml`).

## Build identities

| Package | Device APK | Version | MD5 | SDK | `.java` |
|---|---|---|---|---|---|
| `com.zte.mifavor.launcher` | `/system_ext/priv-app/Launcher_MFV/Launcher_MFV.apk` | `16.0.010.000.2608051737` | `1360fc1f4715c8fe928abff625cc6a84` | 31/36 | 4,556 |
| `com.zte.mfvkeyguard` | `/system/priv-app/MFVKeyguard_MFV/MFVKeyguard_MFV.apk` | `16.0.000.000.2607071608` | `1db5f990916357dc630da1deea2417c5` | 26/36 | 5,878 |
| `com.zte.mifavor.miboard` | `/system/priv-app/MiBoard/MiBoard.apk` | `16.0.010.000.2607311623` | `4b6997a98f6ed64519a723e67448019c` | 28/36 | 6,858 |
| `com.android.systemui` | `/system_ext/priv-app/SystemUI_MFV/SystemUI_MFV.apk` | `16.0.000.101.2608051725` | `be988183977cc2a36d02ffbdf1a3f847` | 31/36 | 18,462 |

Local artifacts (all gitignored under `analysis/`): `analysis/apk/`, `analysis/work/<name>/sources/`, `analysis/work/<name>.jadx.log`, `analysis/work/hook-class-literals.txt`, `analysis/work/SystemUI_MFV.manifest.xmltree`.

## Verified hook targets (all present)

- **SystemUI:** `com.android.systemui.statusbar.KeyguardAffordanceView`, `com.android.systemui.statusbar.notification.row.NotificationBackgroundView`, `com.zte.controlcenter.view.ControlCenterMediaPlayerView`, `com.zte.feature.dynamicisland.{NotificationMediaPanelBackground,NotificationMediaPanelNoBlurBg}`, `com.zte.feature.keyguardwidget.KeyguardWidgetContainer`, `com.zte.mifavor.qs.QSDetail`, `com.zte.qs.tileimpl.{QSTileViewCircle,QSTileViewWide}`.
- **Launcher:** `com.android.launcher3.{Hotseat,Workspace}`, `folder.{Folder,FolderIcon}`, `popup.PopupContainerWithArrow`, `views.{OptionsPopupView,ScrimView}`, `allapps.LauncherAllAppsContainerView`, `widget.WidgetsBottomSheet`, `oneshot.OneShotBlurLayout`, `pageindicators.PageIndicatorDots`, `hotseat.HotseatRecentCellLayout`.
- **Keyguard:** `com.zte.lockscreen.base.clockView.{ClockView,SingleClockView,DoubleClockView,ClockStatusView}`, `clockView.single.DateView`, `lockView.{BaseLockView,ImageLockView,CustomImageView}`.
- **MiBoard:** `com.zte.mifavor.miboard.contents.views.g`, `com.zte.mifavor.miboard.contents.express.ExpressCard`.
- **Non-targets in literal scan:** `com.android.launcher3.blur.$suffix` (template string), bare package scope IDs, and `com.zte.mifavor.keyguard.personalclock.{MyLockScreenSettingsActivity,MyDepthLockScreenEditActivity}` (resolve in SystemUI; verify call site before hooking).

## SystemUI manifest highlights

- `sharedUserId="android.uid.systemui"`.
- Notable ZTE receivers (19 total): `DepthInternalBroadcastReceiver`, `IslandCodeBroadcastReceiver`, `NotifWidgetProvider`, `ToolsReceiver`, `RemoteViewsReceiver`.
- ZTE provider authorities: `com.android.systemui.zte`, `com.zte.feature.doze[.notification]`, `com.zte.feature.dynamicisland.settings[.fullscreen]`, `com.zte.mifavor.keyguard.settings`, `com.zte.toolsdk.consumer.SharedPrefsContentProvider`.
- ZTE permissions: `zte.permission.START_GESTURE_GUIDE`, `com.zte.systemui.permission.SHELL_PROXY_SERVICE`. Check `exported`/`permission` before sending broadcasts from `:app`.

## Decompile & reproduce

- Use `jadx 1.5.7` (`bin/jadx`, not `.bat`). SystemUI requires single-thread + 3 GB heap:
  `JAVA_OPTS="-Xmx3g" jadx -j 1 -r --no-debug-info -v -d analysis/work/SystemUI_MFV analysis/apk/SystemUI_MFV.apk`
- Exit code 3 is expected (partial method failures); check `.jadx.log` before trusting a method body.
- `-r` skips resources; use `aapt2 dump xmltree` on the APK (pass Windows paths via `cygpath -w` on Windows).
- Rebuild hook class list:
  `grep -rhoE '"(com\.(android|zte)\.[A-Za-z0-9_.$]+)"' xposed-hooks/src/main/java/dev/nebula/glass/hook | tr -d '"' | sort -u`

## Open items

- Method signatures and layout resource IDs still need per-change verification against decompiled code and live `log.tag I` runs (restore `log.tag S` after).
- Re-verify MD5s and targets after any system APK update.
