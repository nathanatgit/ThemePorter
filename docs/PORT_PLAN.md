# Device baseline and original lock-screen plan

This page is background. For the current state, see [HANDOFF.md](HANDOFF.md).

## NX733J baseline, 2026-11-20

- **Build and access:** NebulaAIOS2.0.14MR2_NX733J, SDK 36. ADB and KernelSU root work. Vector v2.2 (3080) is installed under KernelSU.
- **HOME:** `com.zte.mifavor.launcher/com.android.launcher3.uioverrides.QuickstepLauncher`.
- **Lock screen:** SystemUI binds `com.zte.mfvkeyguard/.AidlService`, but SystemUI draws the visible lock screen itself; see the trace in [LIQUID_GLASS_PORT.md](LIQUID_GLASS_PORT.md#3-trace-findings). The `com.zte.lockscreen.base.*` clock classes in `MFVKeyguard_MFV.apk` are not attached on the physical lock screen. The swipe-left magazine is the exception: SystemUI loads it from its own plugin `files/MFVKeyguardPlayer.apk` (classes `com.zte.mfvkeyguard.lockView.*`), and those views are attached.
- **Wallpapers:** the home and lock screens have separate static wallpaper records, both rendered by `ImageWallpaper`. A ZTE live-wallpaper package is installed; its behaviour is untested.
- **Logging:** logcat is muted by default (`log.tag` empty or `S`); see the logging rule in [HANDOFF.md](HANDOFF.md#build--nx733j-device).
- **Reference donor:** `StockRom/PYB110-full` in the OnePlus7Port tree, build `PYB110_11.A.44` (ColorOS 17.0.1.201, CN01, 2026-10-30). The live reference phone is a GM1910 running the port; see [coloros17/](reference/coloros17/README.md).

## Original plan (superseded)

The first plan targeted a ColorOS-style lock-screen clock and editor:

1. a visual reference from the donor ROM
2. an attachment trace to find the live clock
3. one reversible donor-style clock
4. independent lock/home wallpaper composition
5. unlock-to-HOME continuity

**Outcome:** step 2 showed that SystemUI draws the clock, so the editor-based approach was retired on 2026-11-20 and archived in `attic/clock/`. The project moved to Liquid Glass surfaces, and the lock clock returned as glass text on the host TextViews.

**Still relevant if revisited:**
- **Wallpaper composition:** changing one destination (lock or home) must preserve the other. Use a disposable wallpaper pair, or back up the originals first.
- **Unlock continuity:** record stock wake → unlock → HOME frame by frame before changing anything. Add a launcher callback only if measurements require one.
- **Safety:** before any SystemUI experiment, verify that the module can be disabled over ADB.
