package dev.nebula.glass.hook

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.RectF
import android.util.Log
import android.view.View
import android.widget.TextView
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import dev.nebula.glass.GlassSettings
import dev.nebula.glass.GlassSkin
import dev.nebula.glass.GlassStyle
import dev.nebula.glass.LensGlass
import dev.nebula.glass.LightSourceController
import dev.nebula.glass.Looks
import dev.nebula.glass.Shapes
import dev.nebula.glass.Surface
import dev.nebula.glass.WallpaperBackdrop
import java.lang.reflect.Method
import java.util.Collections
import java.util.WeakHashMap

/**
 * Live Liquid Glass icon backing behind Nubia launcher app icons (`Surface.APP_ICONS`).
 *
 * Hooks `com.android.launcher3.BubbleTextView.onDraw(Canvas)` before the icon drawable renders,
 * drawing either:
 * - **Refractive `LensGlass`** sampling `WallpaperBackdrop.sharedBlurred` (`blurRadiusOverride = 0f`
 *   at <= 100 % blur so 20–28 visible icons stay well within the 120 fps frame budget), or
 * - **Featherweight `GlassSkin`** (Canvas-only translucent frost + directional two-lobe specular rim,
 *   zero extra `RenderNode`s) when `Shapes.iconSkinOnly` is enabled, inside open folders, or when a
 *   live wallpaper prevents static backdrop sampling.
 *
 * Designed to pair seamlessly with ThemePorter's `.zmtp` **Xposed Live Glass** export (foreground-only
 * glyphs) as well as stock launcher icons.
 *
 * Shell override (requires DUMP):
 *   adb shell am broadcast -a com.nathanhanapps.nebulathemestudio.ICONS --es mode glass|skin|stock|settings
 */
class LauncherIcons : IXposedHookLoadPackage {
    private var blurred: WallpaperBackdrop? = null
    private var attached = false
    private var mode = MODE_SETTINGS

    private val lenses = WeakHashMap<View, LensGlass>()
    private val skin = GlassSkin()
    private val tracked: MutableSet<View> = Collections.newSetFromMap(WeakHashMap())
    private val recordedAt = WeakHashMap<View, Long>()
    private val roots: MutableSet<View> = Collections.newSetFromMap(WeakHashMap())

    private val rect = RectF()
    private val visible = Rect()
    private val loc = IntArray(2)

    private var getDisplayMethod: Method? = null
    private var folderIconClass: Class<*>? = null
    private var transformFolderClass: Class<*>? = null

    override fun handleLoadPackage(app: XC_LoadPackage.LoadPackageParam) {
        if (app.packageName != LAUNCHER || app.processName != LAUNCHER) return
        val bubble = XposedHelpers.findClassIfExists("com.android.launcher3.BubbleTextView", app.classLoader)
        if (bubble == null || !TextView::class.java.isAssignableFrom(bubble)) {
            Log.w(TAG, "BubbleTextView not found or not TextView: $bubble")
            return
        }
        transformFolderClass = XposedHelpers.findClassIfExists(
            "com.android.launcher3.streamer.transformfolder.TransformFolderIcon", app.classLoader,
        )
        folderIconClass = XposedHelpers.findClassIfExists("com.android.launcher3.folder.FolderIcon", app.classLoader)
        val workspace = XposedHelpers.findClassIfExists("com.android.launcher3.Workspace", app.classLoader)
        getDisplayMethod = runCatching { bubble.getMethod("getIconDisplay") }.getOrNull()

        HookSettings.load()
        GlassSettings.addListener { guard { invalidateAll() } }
        LightSourceController.addRedraw { guard { invalidateVisible() } }

        try {
            XposedHelpers.findAndHookMethod(bubble, "onDraw", Canvas::class.java, object : XC_MethodHook() {
                override fun beforeHookedMethod(p: MethodHookParam) {
                    if (mode == MODE_STOCK) return
                    val tv = p.thisObject as? TextView ?: return
                    val canvas = p.args[0] as? Canvas ?: return
                    guard { drawBacking(tv, canvas) }
                }
            })
            if (workspace != null) {
                XposedHelpers.findAndHookMethod(
                    View::class.java,
                    "onScrollChanged",
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    object : XC_MethodHook() {
                        override fun afterHookedMethod(p: MethodHookParam) {
                            if (mode != MODE_STOCK && workspace.isInstance(p.thisObject)) {
                                guard { invalidateVisible() }
                            }
                        }
                    },
                )
            }
            Log.i(TAG, "icon glass hooks installed")
        } catch (t: Throwable) {
            Log.e(TAG, "icon glass hooks failed", t)
        }
    }

    private fun drawBacking(tv: TextView, canvas: Canvas) {
        if (tv.width <= 0 || tv.height <= 0) return
        if (transformFolderClass?.isInstance(tv) == true || folderIconClass?.isInstance(tv) == true) return
        // Workspace, dock, and open-folder grid icons put their glyph in compoundDrawables[1] (top).
        // Horizontal rows (search/list/popup shortcuts) use start/end drawables -> skip cleanly.
        val icon = tv.compoundDrawables[1] ?: return
        val iconBounds = icon.bounds
        if (iconBounds.width() <= 8 || iconBounds.height() <= 8) return

        val display = displayOf(tv)
        // Skip All Apps drawer (1) and popup/widget rows (7); cover Workspace (0), Folder (2), Hotseat (5).
        if (display >= 0 && display !in SUPPORTED_DISPLAYS) return

        ensureAttached(tv.context)
        val night = GlassSettings.isNight(tv.context)
        val style = GlassSettings[Surface.APP_ICONS, night]
        val active = when (mode) {
            MODE_GLASS, MODE_SKIN -> true
            MODE_STOCK -> false
            else -> style.enabled
        }
        if (!active) return

        val hspace = tv.width - tv.compoundPaddingLeft - tv.compoundPaddingRight
        val left = tv.compoundPaddingLeft + (hspace - iconBounds.width()) / 2f + iconBounds.left
        val top = tv.extendedPaddingTop + iconBounds.top.toFloat()
        rect.set(left, top, left + iconBounds.width(), top + iconBounds.height())
        val inset = minOf(rect.width(), rect.height()) * 0.02f
        if (rect.width() > inset * 4f && rect.height() > inset * 4f) {
            rect.inset(inset, inset)
        }

        val dp = tv.resources.displayMetrics.density
        val minSide = minOf(rect.width(), rect.height())
        val defaultRadius = minSide * 0.24f
        val skinRadius = when {
            style.cornerDp >= Shapes.PILL -> minSide / 2f
            style.cornerDp >= 0 -> minOf(style.cornerDp * dp, minSide / 2f)
            else -> defaultRadius
        }

        val skinOnly = mode == MODE_SKIN ||
            (mode == MODE_SETTINGS && GlassSettings.config.shapes.iconSkinOnly) ||
            display == DISPLAY_OPEN_FOLDER

        val sx = tv.scrollX.toFloat()
        val sy = tv.scrollY.toFloat()
        if (sx != 0f || sy != 0f) {
            canvas.save()
            canvas.translate(sx, sy)
        }
        try {
            if (!skinOnly && canvas.isHardwareAccelerated) {
                val source = backdrop(tv.context)
                if (!source.isLive && source.bitmap != null) {
                    val root = tv.rootView
                    if (root.width > 0 && root.height > 0) source.layoutTo(root.width, root.height)
                    tracked.add(tv)
                    tv.getLocationOnScreen(loc)
                    recordedAt[tv] = (loc[0].toLong() shl 32) or (loc[1].toLong() and 0xffffffffL)
                    watch(root)

                    val lens = lenses.getOrPut(tv) { Looks.base(Surface.APP_ICONS, tv.context, night) }
                    val preBlurred = style.blur <= 100
                    Looks.style(
                        lens = lens,
                        s = Surface.APP_ICONS,
                        density = dp,
                        originalCornerPx = defaultRadius,
                        night = night,
                        preBlurred = preBlurred,
                        st = style,
                    )
                    if (!preBlurred) {
                        lens.blurRadiusOverride = (((style.blur - 100) / 100f) * 14f).coerceIn(0f, 18f)
                    }
                    if (lens.draw(canvas, tv, source, rect)) return
                }
            }
            skin.draw(
                c = canvas,
                rect = rect,
                radii = GlassSkin.uniform(skinRadius),
                tint = Looks.body(Surface.APP_ICONS, style, night),
                specular = Looks.specular(Surface.APP_ICONS) * style.glow,
                density = dp,
                st = style,
            )
        } finally {
            if (sx != 0f || sy != 0f) canvas.restore()
        }
    }

    private fun displayOf(tv: TextView): Int {
        val m = getDisplayMethod ?: return -1
        return runCatching { (m.invoke(tv) as? Int) ?: -1 }.getOrDefault(-1)
    }

    private fun watch(root: View) {
        if (!roots.add(root)) return
        root.viewTreeObserver.addOnPreDrawListener {
            if (mode != MODE_STOCK && GlassSettings[Surface.APP_ICONS].enabled) {
                guard {
                    for (tv in tracked) {
                        if (!tv.isAttachedToWindow || !tv.getGlobalVisibleRect(visible)) continue
                        tv.getLocationOnScreen(loc)
                        val now = (loc[0].toLong() shl 32) or (loc[1].toLong() and 0xffffffffL)
                        if (recordedAt[tv] != now) tv.invalidate()
                    }
                }
            }
            true
        }
    }

    private fun invalidateVisible() {
        for (tv in tracked) {
            if (tv.isAttachedToWindow && tv.getGlobalVisibleRect(visible)) tv.invalidate()
        }
    }

    private fun invalidateAll() {
        for (tv in tracked) tv.invalidate()
    }

    private fun ensureAttached(context: Context) {
        if (attached) return
        attached = true
        HookSettings.attach(context)
        registerSwitch(context.applicationContext)
    }

    private fun backdrop(context: Context): WallpaperBackdrop {
        ensureAttached(context)
        return blurred ?: WallpaperBackdrop.sharedBlurred(context).also { b ->
            blurred = b
            b.addListener { guard { invalidateAll() } }
        }
    }

    private fun registerSwitch(ctx: Context) {
        ctx.registerReceiver(
            object : BroadcastReceiver() {
                override fun onReceive(c: Context, i: Intent) {
                    val next = i.getStringExtra("mode") ?: return
                    if (next !in listOf(MODE_GLASS, MODE_SKIN, MODE_STOCK, MODE_SETTINGS)) return
                    mode = next
                    invalidateAll()
                    Log.i(TAG, "icons mode=$mode")
                }
            },
            IntentFilter(SWITCH),
            android.Manifest.permission.DUMP,
            null,
            Context.RECEIVER_EXPORTED,
        )
    }

    companion object {
        private const val TAG = "NebulaGlass"
        private const val LAUNCHER = "com.zte.mifavor.launcher"
        const val SWITCH = "${GlassSettings.PKG}.ICONS"

        private const val MODE_SETTINGS = "settings"
        private const val MODE_GLASS = "glass"
        private const val MODE_SKIN = "skin"
        private const val MODE_STOCK = "stock"

        private const val DISPLAY_WORKSPACE = 0
        private const val DISPLAY_OPEN_FOLDER = 2
        private const val DISPLAY_HOTSEAT = 5
        private val SUPPORTED_DISPLAYS = setOf(DISPLAY_WORKSPACE, DISPLAY_OPEN_FOLDER, DISPLAY_HOTSEAT)

        private inline fun guard(block: () -> Unit) {
            try {
                block()
            } catch (t: Throwable) {
                Log.e(TAG, "icons", t)
            }
        }
    }
}
