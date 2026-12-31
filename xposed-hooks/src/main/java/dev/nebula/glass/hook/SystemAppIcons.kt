package dev.nebula.glass.hook

import android.content.ComponentName
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageItemInfo
import android.content.pm.PackageManager
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.InsetDrawable
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.LruCache
import dev.nebula.glass.hook.xp.IXposedHookLoadPackage
import dev.nebula.glass.hook.xp.XC_MethodHook
import dev.nebula.glass.hook.xp.XposedBridge
import dev.nebula.glass.hook.xp.XC_LoadPackage
import dev.nebula.glass.GlassSettings

/**
 * App icons outside the launcher in the home screen's style: Settings' app lists (all apps, notifications, battery…)
 * and SystemUI (notification headers, media player, privacy chips). Every app-icon lookup goes through
 * `ApplicationPackageManager.loadUnbadgedItemIcon` (PackageItemInfo.loadIcon, getApplicationIcon, getActivityIcon),
 * so its result is replaced with the same render the launcher draws ([IconRestyler]: same icon source, appearance,
 * shape and size), and the work-profile badge is still added after it.
 *
 * Renders are cached per app and style. A lookup on any thread waits at most [WAIT_MS] for a new render; when that is
 * not enough the original is returned this once and the finished render serves the next lookup.
 */
class SystemAppIcons : IXposedHookLoadPackage {
    override fun handleLoadPackage(app: XC_LoadPackage.LoadPackageParam) {
        if (app.packageName !in PACKAGES || app.processName != app.packageName) return
        try {
            install()
        } catch (t: Throwable) {
            Log.e(TAG, "system icon hook failed", t)
        }
    }

    private val main by lazy { Handler(Looper.getMainLooper()) }
    @Volatile private var restyler: IconRestyler? = null
    private var attached = false

    /** Finished renders per app + style key; [NONE] = keep the original. */
    private val cache = object : LruCache<String, Bitmap>(12 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = if (value === NONE) 1 else value.allocationByteCount
    }

    /** Launcher activity per package (packages without one are matched by package). */
    private val launchers = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** Set while this hook itself asks the package manager, so it never restyles its own lookups. */
    private val inside = ThreadLocal<Boolean>()

    private fun install() {
        HookSettings.load()
        GlassSettings.addListener { cache.evictAll(); restyler?.invalidate(GlassSettings.config.icons.isActive) }
        val apm = Class.forName("android.app.ApplicationPackageManager")
        val m = apm.getDeclaredMethod("loadUnbadgedItemIcon", PackageItemInfo::class.java, ApplicationInfo::class.java)
        XposedBridge.hookMethod(m, object : XC_MethodHook() {
            override fun afterHookedMethod(p: MethodHookParam) {
                if (inside.get() == true || bypass.get() == true) return
                try {
                    val original = p.result as? Drawable ?: return
                    styled(p.thisObject as PackageManager, p.args[0] as PackageItemInfo, original)?.let { p.result = it }
                } catch (t: Throwable) {
                    Log.e(TAG, "system icon", t)   // the original icon stays
                }
            }
        })
        Log.i(TAG, "system icon hook installed")
    }

    private fun styled(pm: PackageManager, info: PackageItemInfo, original: Drawable): Drawable? {
        val style = GlassSettings.config.icons
        if (!style.isActive) return null
        val ctx = context() ?: return null
        val r = restyler ?: synchronized(this) {
            restyler ?: IconRestyler(ctx) {}.also { restyler = it }
        }
        val pkg = info.packageName ?: return null
        val cn = if (info is ActivityInfo) ComponentName(pkg, info.name) else ComponentName(pkg, launcherOf(pm, pkg))
        val night = GlassSettings.systemNight()
        val render = style.render(night)
        val key = "${cn.flattenToShortString()}|${style.renderKey(night)}|${r.haloKeyOf(style, night)}"
        val hit = cache.get(key)
        val out = when {
            hit === NONE -> return null
            hit != null -> hit
            else -> {
                val raster = rasterize(original) ?: return null
                val wait = if (Looper.myLooper() == Looper.getMainLooper()) WAIT_MAIN_MS else WAIT_MS
                val done = r.renderBlocking(cn, raster, style, render, wait) { late -> cache.put(key, late ?: NONE) }
                    ?: return null
                cache.put(key, done)
                done
            }
        }
        return wrap(ctx.resources, out, original)
    }

    /** The app's launcher activity, or its package name (icon sources also match by package). */
    private fun launcherOf(pm: PackageManager, pkg: String): String = launchers.getOrPut(pkg) {
        inside.set(true)
        try { pm.getLaunchIntentForPackage(pkg)?.component?.className ?: pkg } catch (_: Throwable) { pkg } finally { inside.set(false) }
    }

    /** [d] drawn at [SIZE] px (adaptive icons in the system's own mask, as other apps show them). */
    private fun rasterize(d: Drawable): Bitmap? {
        val out = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        val old = d.copyBounds()
        try {
            d.setBounds(0, 0, SIZE, SIZE)
            d.draw(c)
        } finally {
            d.bounds = old
        }
        return out
    }

    /**
     * The render in a drawable the caller treats like the original: adaptive (so lists keep sizing and masking it
     * like every other icon) when the original was, else a bitmap drawable of the original's size.
     */
    private fun wrap(res: Resources, bmp: Bitmap, original: Drawable): Drawable {
        val face = BitmapDrawable(res, bmp)
        if (original is AdaptiveIconDrawable) {
            // Adaptive layers are drawn 1.5x the icon's bounds; inset by 1/6 per side so the render fills the bounds.
            val extra = AdaptiveIconDrawable.getExtraInsetFraction()
            val inset = extra / (1f + 2f * extra)
            return AdaptiveIconDrawable(ColorDrawable(0), InsetDrawable(face, inset))
        }
        val w = original.intrinsicWidth.takeIf { it > 0 } ?: bmp.width
        val h = original.intrinsicHeight.takeIf { it > 0 } ?: bmp.height
        return object : BitmapDrawable(res, bmp) {
            override fun getIntrinsicWidth() = w
            override fun getIntrinsicHeight() = h
        }
    }

    private fun context(): Context? {
        val app = try { HookContext.application() } catch (_: Throwable) { null } ?: return null
        if (!attached) {
            attached = true
            main.post { try { HookSettings.attach(app) } catch (t: Throwable) { Log.w(TAG, "system icon settings", t) } }
        }
        return app
    }

    internal companion object {
        private const val TAG = Host.TAG
        private const val SIZE = 192
        private const val WAIT_MS = 250L
        /** On the main thread a frame matters more than one styled icon: wait less, show it next time. */
        private const val WAIT_MAIN_MS = 60L
        private val PACKAGES = setOf("com.android.settings", "com.android.systemui")
        private val NONE: Bitmap = Bitmap.createBitmap(1, 1, Bitmap.Config.ALPHA_8)
        /** Set while another hook fetches an unstyled native icon (e.g. status bar app icons). */
        internal val bypass = ThreadLocal<Boolean>()

        internal inline fun <T> runUnstyled(block: () -> T): T {
            val prev = bypass.get()
            bypass.set(true)
            return try { block() } finally { if (prev == null) bypass.remove() else bypass.set(prev) }
        }
    }
}
