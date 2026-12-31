package dev.nebula.glass.hook

import android.util.Log
import dev.nebula.glass.ClockFonts
import dev.nebula.glass.hook.xp.IXposedHookLoadPackage
import dev.nebula.glass.hook.xp.XC_LoadPackage
import dev.nebula.glass.hook.xp.XposedBridge
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam

/**
 * The module's only libxposed (API 102) entry point, listed in `META-INF/xposed/java_init.list`.
 * Attaches the framework to the [XposedBridge] shim and hands every ready package to each hook group,
 * the way API 82 called `handleLoadPackage` on each class in `assets/xposed_init`.
 */
class NebulaModule : XposedModule() {
    private var processName = ""

    /** One instance per hook group per process. Order matters only for log readability. */
    private val groups: List<IXposedHookLoadPackage> by lazy {
        listOf(
            LauncherDock(), LauncherFolders(), LauncherIcons(), LauncherPopup(), LauncherWidgets(),
            KeyguardGlass(), SystemUiPanels(), KeyguardText(), LockArrange(), LauncherClock(),
            BoardGlass(), BoardBackdrop(), SystemAppIcons(), StatusBarIcons(), ZSoundPanels(), AppGlass(), GboardGlass(), ImeGlass(),
        )
    }

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        processName = param.processName
        XposedBridge.attach(this)
        HookSettings.module = this
        try {
            ClockFonts.apkPath = moduleApplicationInfo.sourceDir
        } catch (t: Throwable) {
            Log.w(TAG, "module path unavailable", t)
        }
        Log.i(TAG, "module loaded in $processName ($frameworkName $frameworkVersion, API $apiVersion)")
    }

    override fun onPackageReady(param: PackageReadyParam) {
        val lp = XC_LoadPackage.LoadPackageParam(
            param.packageName, processName, param.classLoader, param.applicationInfo, param.isFirstPackage,
        )
        for (g in groups) {
            try {
                g.handleLoadPackage(lp)
            } catch (t: Throwable) {
                Log.e(TAG, "${g.javaClass.simpleName} failed for ${param.packageName}", t)
            }
        }
    }

    private companion object {
        const val TAG = Host.TAG
    }
}
