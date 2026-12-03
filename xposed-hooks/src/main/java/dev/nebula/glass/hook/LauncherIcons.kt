package dev.nebula.glass.hook

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import dev.nebula.glass.GlassSettings
import dev.nebula.glass.GlassSkin
import dev.nebula.glass.IconAppearance
import dev.nebula.glass.IconStyle
import dev.nebula.glass.LensGlass
import dev.nebula.glass.LightSourceController
import dev.nebula.glass.Looks
import dev.nebula.glass.Shapes
import dev.nebula.glass.Surface
import dev.nebula.glass.WallpaperBackdrop
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.WeakHashMap

/**
 * iOS-style home-screen icons ([IconStyle]: Default · Dark · Clear · Tinted, optional icon source), restyled live
 * inside Nubia's launcher.
 *
 * - `BubbleTextView.setIcon(FastBitmapDrawable)` (named) tells which app each icon bitmap belongs to.
 * - `FastBitmapDrawable`'s protected `drawInternal(Canvas, Rect)` (obfuscated, found by signature) draws the
 *   restyled bitmap instead. Folder previews, drag views and the app-launch animation reuse the same bitmap,
 *   so they follow without hooks of their own. Nothing in the launcher's icon cache is modified.
 * - Clear icons get a Liquid Glass plate behind them: refractive `LensGlass` sampling the pre-blurred wallpaper
 *   on the workspace and dock, featherweight `GlassSkin` elsewhere (look: [Surface.APP_ICONS]).
 * - The empty-workspace long-press menu gains "Home screen icons", which opens [IconEditor] over the home screen.
 *
 * Every callback is guarded and falls back to the stock icon.
 */
class LauncherIcons : IXposedHookLoadPackage {
    private var restyler: IconRestyler? = null
    private var attached = false

    private var bitmapInfoField: Field? = null
    private var bitmapField: Field? = null
    private var paintField: Field? = null
    private var getTargetComponent: Method? = null
    private var getDisplayMethod: Method? = null
    private var folderIconClass: Class<*>? = null
    private var transformFolderClass: Class<*>? = null

    /** Icon bitmap (identity) to the app it belongs to; recorded whenever an icon view receives it. */
    private val owners = WeakHashMap<Bitmap, ComponentName>()
    private val views: MutableSet<TextView> = Collections.newSetFromMap(WeakHashMap())
    /** The drawable most recently passed to each view's setIcon (its compound drawable may be applied later). */
    private val lastIcon = WeakHashMap<TextView, Any>()
    private val recordedAt = WeakHashMap<View, Long>()
    private val roots: MutableSet<View> = Collections.newSetFromMap(WeakHashMap())
    private val lenses = WeakHashMap<View, LensGlass>()
    private val skin = GlassSkin()
    private var blurred: WallpaperBackdrop? = null
    private var launcher: WeakReference<Activity>? = null
    /** Editor asked for while the home screen was not in front ([ACTION_EDIT] / [ACTION_EDIT_DOCK]); opened on resume. */
    private var pendingEditor: String? = null
    private var dockEditor: DockEditor? = null
    private var shapeEditor: ShapeEditor? = null

    /** Whether any of the home-screen editors is open (only one at a time). */
    private fun editing() = editor?.isAttachedToWindow == true || dockEditor?.isAttachedToWindow == true ||
        shapeEditor?.isAttachedToWindow == true
    private var editor: IconEditor? = null

    /** The drawable whose glass plate the current BubbleTextView.onDraw already painted. */
    private var plated: Any? = null

    private val rect = RectF()
    private val skinRect = RectF()
    private val visible = Rect()
    private val loc = IntArray(2)

    override fun handleLoadPackage(app: XC_LoadPackage.LoadPackageParam) {
        if (app.packageName != LAUNCHER || app.processName != LAUNCHER) return
        try {
            install(app.classLoader)
        } catch (t: Throwable) {
            Log.e(TAG, "icon hooks failed", t)
        }
    }

    private fun install(cl: ClassLoader) {
        val bubble = XposedHelpers.findClassIfExists("com.android.launcher3.BubbleTextView", cl)
        if (bubble == null || !TextView::class.java.isAssignableFrom(bubble)) {
            Log.w(TAG, "icons: BubbleTextView not found")
            return
        }
        val setIcon = bubble.declaredMethods.firstOrNull { it.name == "setIcon" && it.parameterTypes.size == 1 && Drawable::class.java.isAssignableFrom(it.parameterTypes[0]) }
        val fbd = setIcon?.parameterTypes?.get(0)
        val drawInternal = fbd?.declaredMethods?.firstOrNull {
            !Modifier.isStatic(it.modifiers) && it.returnType == Void.TYPE &&
                it.parameterTypes.contentEquals(arrayOf(Canvas::class.java, Rect::class.java))
        }
        bitmapInfoField = fbd?.let { c -> allFields(c).firstOrNull { f -> !Modifier.isStatic(f.modifiers) && instanceBitmapField(f.type) != null } }
        bitmapField = bitmapInfoField?.let { instanceBitmapField(it.type) }
        paintField = fbd?.let { c -> allFields(c).firstOrNull { !Modifier.isStatic(it.modifiers) && it.type == Paint::class.java } }
        listOf(bitmapInfoField, bitmapField, paintField).forEach { it?.isAccessible = true }
        getDisplayMethod = runCatching { bubble.getMethod("getIconDisplay") }.getOrNull()
        transformFolderClass = XposedHelpers.findClassIfExists("com.android.launcher3.streamer.transformfolder.TransformFolderIcon", cl)
        folderIconClass = XposedHelpers.findClassIfExists("com.android.launcher3.folder.FolderIcon", cl)
        Log.i(TAG, "icons: setIcon=${setIcon != null} fbd=${fbd?.name} drawInternal=${drawInternal?.name} " +
            "info=${bitmapInfoField?.name} bitmap=${bitmapField?.name} paint=${paintField?.name}")
        if (setIcon == null || drawInternal == null || bitmapField == null) return

        HookSettings.load()
        GlassSettings.addListener { guard { onSettingsChanged() } }
        LightSourceController.addRedraw { guard { invalidateVisible() } }

        XposedBridge.hookMethod(setIcon, object : XC_MethodHook() {
            override fun afterHookedMethod(p: MethodHookParam) {
                guard {
                    val tv = p.thisObject as TextView
                    p.args[0]?.let { lastIcon[tv] = it }
                    // Nubia calls setIcon *before* setItemInfo(info): the tag may still be the recycled view's previous
                    // app. Only fill gaps here; newIcon and setItemInfo below record the true owner.
                    remember(tv, p.args[0], tv.tag, overwrite = false)
                }
            }
        })
        bubble.declaredMethods.firstOrNull { it.name == "setItemInfo" && it.parameterTypes.size == 1 }?.let { m ->
            XposedBridge.hookMethod(m, object : XC_MethodHook() {
                override fun afterHookedMethod(p: MethodHookParam) {
                    guard {
                        val tv = p.thisObject as TextView
                        remember(tv, lastIcon[tv] ?: tv.compoundDrawables[1], p.args[0], overwrite = true)
                    }
                }
            })
        } ?: Log.w(TAG, "icons: setItemInfo not found")
        // ItemInfoWithIcon.newIcon(Context, int): every icon drawable (folder previews, all apps, drag) is made here.
        val itemInfo = bubble.declaredMethods.firstOrNull { it.name == "setNonPendingIcon" && it.parameterTypes.size == 1 }?.parameterTypes?.get(0)
        val newIcon = itemInfo?.let { c ->
            generateSequence(c) { it.superclass }.flatMap { it.declaredMethods.asSequence() }.firstOrNull {
                !Modifier.isStatic(it.modifiers) && fbd.isAssignableFrom(it.returnType) &&
                    it.parameterTypes.contentEquals(arrayOf(Context::class.java, Int::class.javaPrimitiveType))
            }
        }
        Log.i(TAG, "icons: itemInfo=${itemInfo?.name} newIcon=${newIcon?.name}")
        if (newIcon != null) XposedBridge.hookMethod(newIcon, object : XC_MethodHook() {
            override fun afterHookedMethod(p: MethodHookParam) {
                guard {
                    val d = p.result ?: return@guard
                    val cn = ownerOf(p.thisObject) ?: return@guard
                    bitmapOf(d)?.let { owners[it] = cn }
                }
            }
        })
        XposedBridge.hookMethod(drawInternal, object : XC_MethodHook() {
            override fun beforeHookedMethod(p: MethodHookParam) {
                guard { if (drawStyled(p.thisObject, p.args[0] as Canvas, p.args[1] as Rect)) p.result = null }
            }
        })
        XposedHelpers.findAndHookMethod(bubble, "onDraw", Canvas::class.java, object : XC_MethodHook() {
            override fun beforeHookedMethod(p: MethodHookParam) {
                guard { drawPlate(p.thisObject as TextView, p.args[0] as Canvas) }
            }

            override fun afterHookedMethod(p: MethodHookParam) { plated = null }
        })
        XposedHelpers.findClassIfExists("com.android.launcher3.Workspace", cl)?.let { workspace ->
            XposedHelpers.findAndHookMethod(View::class.java, "onScrollChanged",
                Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(p: MethodHookParam) {
                        if (workspace.isInstance(p.thisObject) && clearActive()) guard { invalidateVisible() }
                    }
                })
        }
        XposedHelpers.findAndHookMethod(Activity::class.java, "onResume", object : XC_MethodHook() {
            override fun afterHookedMethod(p: MethodHookParam) {
                val a = p.thisObject as Activity
                if (launcher?.get()?.javaClass != a.javaClass) return
                launcher = WeakReference(a)
                val pending = pendingEditor ?: return
                pendingEditor = null
                a.window.decorView.post { guard { openByAction(a, pending) } }
            }
        })
        hookOptionsMenu(cl)
        hookEditMenu(cl)
        hookRecents(cl)
        Log.i(TAG, "icon hooks installed")
    }

    private val mainHandler by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }

    /**
     * Recents: TaskIconCache.getCacheEntry(Task) builds each task's icon (a FastBitmapDrawable) on a background
     * thread, cached per task. Recording which app owns its bitmap lets the styled draw above restyle it, so the
     * recents cards show the same icons as the home screen. Runs on cache hits too, so restyles follow edits.
     */
    private fun hookRecents(cl: ClassLoader) {
        val cache = XposedHelpers.findClassIfExists("com.android.quickstep.TaskIconCache", cl) ?: run {
            Log.w(TAG, "icons: TaskIconCache not found (recents keep stock icons)"); return
        }
        val m = cache.declaredMethods.firstOrNull { it.name == "getCacheEntry" && it.parameterTypes.size == 1 } ?: run {
            Log.w(TAG, "icons: TaskIconCache.getCacheEntry not found"); return
        }
        XposedBridge.hookMethod(m, object : XC_MethodHook() {
            override fun afterHookedMethod(p: MethodHookParam) {
                guard {
                    val entry = p.result ?: return@guard
                    val icon = entry.javaClass.getMethod("getIcon").invoke(entry) ?: return@guard
                    val task = p.args[0] ?: return@guard
                    val key = task.javaClass.getField("key").get(task) ?: return@guard
                    val cn = key.javaClass.getMethod("getComponent").invoke(key) as? ComponentName ?: return@guard
                    val bmp = bitmapOf(icon) ?: return@guard
                    mainHandler.post { guard { if (!owners.containsKey(bmp)) owners[bmp] = cn } }
                }
            }
        })
        Log.i(TAG, "icons: recents hook on ${cache.simpleName}.${m.name}")
    }

    // ---- Which app is this bitmap? ----

    private fun remember(tv: TextView, drawable: Any?, info: Any?, overwrite: Boolean) {
        drawable ?: return
        ensureAttached(tv.context)
        if (launcher == null) activityOf(tv.context)?.let { launcher = WeakReference(it) }
        views.add(tv)
        val bmp = bitmapOf(drawable) ?: return
        if (!overwrite && owners.containsKey(bmp)) return
        val cn = ownerOf(info ?: return) ?: return
        owners[bmp] = cn
    }

    /** The app an item belongs to, or [STOCK] for Nubia's pseudo items (folder 添加 tile) that must stay untouched. */
    private fun ownerOf(info: Any): ComponentName? {
        val cn = componentOfInfo(info) ?: return null
        if (cn.packageName in PSEUDO_PACKAGES) return STOCK
        // Pinned / deep shortcuts point at another component (Vector's manager opens through a shell package whose
        // own icon is empty): a distinct owner, so they restyle from their own art and never share an app's caches.
        val type = itemTypeOf(info)
        return if (type != null && type != ITEM_TYPE_APPLICATION) ComponentName(cn.packageName, cn.className + SHORTCUT_SUFFIX) else cn
    }

    private var itemTypeField: Field? = null

    /** ItemInfo's public `itemType` (0 = application, 1 = shortcut, 6 = deep shortcut), or null if unreadable. */
    private fun itemTypeOf(info: Any): Int? = try {
        val f = itemTypeField?.takeIf { it.declaringClass.isInstance(info) }
            ?: info.javaClass.getField("itemType").also { itemTypeField = it }
        f.getInt(info)
    } catch (_: Throwable) { null }

    /** ItemInfo is obfuscated; its public getTargetComponent() is not. */
    private fun componentOfInfo(info: Any): ComponentName? {
        val m = getTargetComponent?.takeIf { it.declaringClass.isInstance(info) }
            ?: runCatching { info.javaClass.getMethod("getTargetComponent") }.getOrNull()?.also { getTargetComponent = it }
            ?: return null
        return runCatching { m.invoke(info) as? ComponentName }.getOrNull()
    }

    private fun bitmapOf(drawable: Any): Bitmap? = try {
        bitmapInfoField?.get(drawable)?.let { bitmapField?.get(it) as? Bitmap }
    } catch (_: Throwable) { null }

    private fun componentOf(tv: TextView): ComponentName? {
        val icon = tv.compoundDrawables[1] ?: return null
        return bitmapOf(icon)?.let { owners[it] }?.takeIf { it !== STOCK }
    }

    // ---- Drawing ----

    private fun style(): IconStyle = GlassSettings.config.icons

    private fun clearActive() = style().appearance == IconAppearance.CLEAR

    private fun drawStyled(drawable: Any, canvas: Canvas, bounds: Rect): Boolean {
        val style = style()
        if (!style.isActive) return false
        // Software canvases are Nubia snapshotting icons into new bitmaps (folder previews). Let them capture the
        // original art: that snapshot becomes an icon of its own and is restyled once when drawn. Drawing the styled
        // icon here would restyle glass on glass, over the snapshot's black backing (black icons while swiping).
        if (!canvas.isHardwareAccelerated && folderSnapshot()) return false
        val bmp = bitmapOf(drawable) ?: return false
        if (bmp.isRecycled) return false
        val cn = owners[bmp]?.takeIf { it !== STOCK } ?: return false
        val r = restyler ?: return false
        val night = GlassSettings.systemNight()
        val out = r.styled(cn, bmp, style, night) ?: return false
        // Folders, previews, drag and launch animations: the veil and Liquid Glass bezel are baked into the bitmap,
        // so nothing extra is drawn here (no live glass, no extra render work).
        drawIconOutline(canvas, bmp, bounds, style, night)
        val paint = paintField?.get(drawable) as? Paint
        canvas.drawBitmap(out, null, bounds, paint)
        return true
    }

    /**
     * Whether this software draw is Nubia snapshotting a folder preview (a stack frame in a folder class). Those
     * must capture the original art; anything else drawn in software (the long-press drag preview) gets the
     * restyled icon, or the dragged icon flashed back to its stock art.
     */
    private fun folderSnapshot(): Boolean =
        Throwable().stackTrace.any { f -> f.className.contains(".folder.", ignoreCase = true) || f.className.contains("Folder") }

    private val outlineRect = RectF()

    /** [GlassOutline] around the icon's outline (where the plate sits in the bitmap), in the App icons look. */
    private fun drawIconOutline(canvas: Canvas, bmp: Bitmap, bounds: Rect, style: IconStyle, night: Boolean) {
        val st = GlassSettings[Surface.APP_ICONS, style.tone.dark(night)]
        if (st.outline <= 0.01f) return
        val frac = restyler?.frameOf(bmp)
        frameIn(frac, bounds.left.toFloat(), bounds.top.toFloat(), bounds.width().toFloat(), bounds.height().toFloat(), outlineRect)
        val shape = style.shape
        val k = frac?.let { dev.nebula.glass.IconComposer.scaleFactor(it, 1, shape) } ?: (shape.scale / 100f)
        if (k != 1f) {
            val cx = outlineRect.centerX(); val cy = outlineRect.centerY()
            outlineRect.set(cx - outlineRect.width() * k / 2f, cy - outlineRect.height() * k / 2f,
                cx + outlineRect.width() * k / 2f, cy + outlineRect.height() * k / 2f)
        }
        // Bitmap px per dp: the icon is about 56 dp wide on the home screen.
        val pxPerDp = canvasDensity(bounds)
        dev.nebula.glass.GlassOutline.draw(canvas, shape.path(outlineRect), st.outline, st.outlineWidthDp * pxPerDp)
    }

    /** The visible icon inside a drawable at (l, t, w, h): [frame] fractions (launcher padding), less the plate inset. */
    private val rimSoft = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val rimLine = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val rimMatrix = android.graphics.Matrix()
    private var rimDark: Boolean? = null

    /**
     * Icon-shaped specular rim, no plate: bright at the top, fading down, over a faint wide halo. Two strokes and one
     * cached shader (re-mapped per icon), so folders full of icons cost almost nothing.
     */
    private fun drawRim(c: Canvas, r: RectF, radius: Float, dark: Boolean, dp: Float) {
        if (rimDark != dark) {
            rimDark = dark
            val top = if (dark) 0xD9FFFFFF.toInt() else 0xF2FFFFFF.toInt()
            val bottom = if (dark) 0x33FFFFFF else 0x59FFFFFF
            rimLine.shader = android.graphics.LinearGradient(0f, 0f, 0f, 1f, intArrayOf(top, bottom, top and 0x66FFFFFF),
                floatArrayOf(0f, 0.65f, 1f), android.graphics.Shader.TileMode.CLAMP)
            rimSoft.color = if (dark) 0x24FFFFFF else 0x30FFFFFF
        }
        rimMatrix.setScale(1f, r.height())
        rimMatrix.postTranslate(0f, r.top)
        rimLine.shader?.setLocalMatrix(rimMatrix)
        rimSoft.strokeWidth = 3.2f * dp
        rimLine.strokeWidth = 1.1f * dp
        c.drawRoundRect(r, radius, radius, rimSoft)
        c.drawRoundRect(r, radius, radius, rimLine)
    }

    private fun frameIn(frame: RectF?, l: Float, t: Float, w: Float, h: Float, out: RectF) {
        if (frame != null) out.set(l + frame.left * w, t + frame.top * h, l + frame.right * w, t + frame.bottom * h)
        else out.set(l, t, l + w, t + h)
        val inset = minOf(out.width(), out.height()) * dev.nebula.glass.IconComposer.PLATE_INSET
        out.inset(inset, inset)
    }

    private fun canvasDensity(bounds: Rect): Float = (bounds.width() / 56f).coerceIn(1f, 4f)

    /** Liquid Glass plate behind a workspace / dock / folder icon in the Clear appearance. */
    private fun drawPlate(tv: TextView, canvas: Canvas) {
        val style = style()
        if (style.appearance != IconAppearance.CLEAR) return
        if (tv.width <= 0 || tv.height <= 0) return
        if (transformFolderClass?.isInstance(tv) == true || folderIconClass?.isInstance(tv) == true) return
        val icon = tv.compoundDrawables[1] ?: return
        if (componentOf(tv) == null) return
        val b = icon.bounds
        if (b.width() <= 8 || b.height() <= 8) return
        val display = displayOf(tv)
        if (display >= 0 && display !in SUPPORTED_DISPLAYS) return
        // Folders (open, or Nubia's large folders that show real, scaled icon views and report "workspace") get only
        // the baked glass: the live lens would sample the wallpaper at the wrong place inside a scaled container and
        // render dark discs, and skipping it saves the render work.
        if (display == DISPLAY_OPEN_FOLDER || insideFolder(tv)) return

        val night = style.tone.dark(GlassSettings.isNight(tv.context))
        val st = GlassSettings[Surface.APP_ICONS, night]
        val hspace = tv.width - tv.compoundPaddingLeft - tv.compoundPaddingRight
        val left = tv.compoundPaddingLeft + (hspace - b.width()) / 2f + b.left
        // TextView draws a top compound drawable at paddingTop; extendedPaddingTop adds the text gravity offset (dock cells).
        val top = tv.paddingTop + b.top.toFloat()
        val frac = bitmapOf(icon)?.let { restyler?.frameOf(it) }
        frameIn(frac, left, top, b.width().toFloat(), b.height().toFloat(), rect)
        // Same size and outline as the baked icon: scaled about its centre, cut to the icon shape (G2 or Nubia's).
        val shape = style.shape
        val k = frac?.let { dev.nebula.glass.IconComposer.scaleFactor(it, 1, shape) } ?: (shape.scale / 100f)
        if (k != 1f) {
            val cx = rect.centerX(); val cy = rect.centerY()
            rect.set(cx - rect.width() * k / 2f, cy - rect.height() * k / 2f, cx + rect.width() * k / 2f, cy + rect.height() * k / 2f)
        }
        val dp = tv.resources.displayMetrics.density
        val side = minOf(rect.width(), rect.height())
        val defaultRadius = shape.radius(side)
        val radius = defaultRadius
        val sx = tv.scrollX.toFloat()
        val sy = tv.scrollY.toFloat()
        val moved = sx != 0f || sy != 0f
        canvas.save()
        if (moved) canvas.translate(sx, sy)
        try {
            plated = icon
            // G2 corners differ from the lens's circular-arc rounded rect: clip to the exact outline.
            if (shape.smoothing > 0f) canvas.clipPath(shape.path(rect))
            val skinOnly = GlassSettings.config.shapes.iconSkinOnly || display == DISPLAY_OPEN_FOLDER
            if (!skinOnly && canvas.isHardwareAccelerated) {
                val source = backdrop(tv.context)
                if (!source.isLive && source.bitmap != null) {
                    val root = tv.rootView
                    if (root.width > 0 && root.height > 0) source.layoutTo(root.width, root.height)
                    tv.getLocationOnScreen(loc)
                    recordedAt[tv] = (loc[0].toLong() shl 32) or (loc[1].toLong() and 0xffffffffL)
                    watch(root)
                    val lens = lenses.getOrPut(tv) { Looks.base(Surface.APP_ICONS, tv.context, night) }
                    val preBlurred = st.blur <= 100
                    Looks.style(lens = lens, s = Surface.APP_ICONS, density = dp, originalCornerPx = defaultRadius,
                        night = night, preBlurred = preBlurred, st = st)
                    if (!preBlurred) lens.blurRadiusOverride = (((st.blur - 100) / 100f) * 14f).coerceIn(0f, 18f)
                    lens.cornerRadius = radius
                    lens.outline = 0f
                    if (lens.draw(canvas, tv, source, rect)) return
                }
            }
            skin.draw(canvas, rect, GlassSkin.uniform(radius), Looks.body(Surface.APP_ICONS, st, night),
                Looks.specular(Surface.APP_ICONS) * st.glow, dp, st = st)
        } finally {
            canvas.restore()
        }
    }

    private val folderParent = WeakHashMap<View, Boolean>()

    /** Whether [tv] sits inside a folder container (any ancestor class named like a folder), cached per view. */
    private fun insideFolder(tv: TextView): Boolean = folderParent.getOrPut(tv) {
        var p = tv.parent
        var depth = 0
        while (p is View && depth < 8) {
            if (p.javaClass.name.contains("folder", ignoreCase = true)) return@getOrPut true
            p = p.parent
            depth++
        }
        false
    }

    private fun displayOf(tv: TextView): Int {
        val m = getDisplayMethod ?: return -1
        return runCatching { (m.invoke(tv) as? Int) ?: -1 }.getOrDefault(-1)
    }

    // ---- Redraw ----

    private var lastStyle: IconStyle? = null

    private fun onSettingsChanged() {
        val s = style()
        if (s != lastStyle) {
            lastStyle = s
            restyler?.invalidate(s.isActive)
        }
        redrawAll()
    }

    /** Icons are drawn from cached display lists: every view showing one (folder previews too) must re-record. */
    private fun redrawAll() {
        for (tv in views) tv.invalidate()
        for (root in roots) invalidateTree(root)
        launcher?.get()?.window?.decorView?.let { invalidateTree(it) }
        editor?.refreshPreviews()
    }

    private fun invalidateTree(v: View) {
        v.invalidate()
        if (v is ViewGroup) for (i in 0 until v.childCount) invalidateTree(v.getChildAt(i))
    }

    private fun watch(root: View) {
        if (!roots.add(root)) return
        root.viewTreeObserver.addOnPreDrawListener {
            if (clearActive()) guard {
                for (tv in views) {
                    if (!tv.isAttachedToWindow || !tv.getGlobalVisibleRect(visible)) continue
                    tv.getLocationOnScreen(loc)
                    val now = (loc[0].toLong() shl 32) or (loc[1].toLong() and 0xffffffffL)
                    if (recordedAt[tv] != null && recordedAt[tv] != now) tv.invalidate()
                }
            }
            true
        }
    }

    private fun invalidateVisible() {
        for (tv in views) if (tv.isAttachedToWindow && tv.getGlobalVisibleRect(visible)) tv.invalidate()
    }

    private fun ensureAttached(context: Context) {
        if (attached) return
        attached = true
        HookSettings.attach(context)
        lastStyle = style()
        restyler = IconRestyler(context.applicationContext) { guard { redrawAll() } }
        context.applicationContext.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                guard {
                    val action = i.action ?: return@guard
                    val a = launcher?.get()
                    if (a != null && a.hasWindowFocus()) openByAction(a, action) else pendingEditor = action
                }
            }
        }, IntentFilter(ACTION_EDIT).apply { addAction(ACTION_EDIT_DOCK); addAction(GlassSettings.ACTION_EDIT_SHAPES) },
            GlassSettings.PERMISSION, null, Context.RECEIVER_EXPORTED)
    }

    private fun backdrop(context: Context): WallpaperBackdrop =
        blurred ?: WallpaperBackdrop.sharedBlurred(context).also { b ->
            blurred = b
            b.addListener { guard { invalidateVisible() } }
        }

    // ---- Editor entry: Nubia's empty-workspace long-press menu ----

    /**
     * Nubia's edit mode (long-press empty home): `MenuContainer`'s bottom bar of 壁纸 / 组件 / 效果 / 桌面设置. Each button is
     * set up by a method shaped (iconSize: Int, color: Int, OnLongClickListener); after any of them, make sure the bar
     * also has our "Icons" button, styled like 桌面设置 and placed before it.
     */
    private fun hookEditMenu(cl: ClassLoader) {
        val menu = XposedHelpers.findClassIfExists("com.android.launcher3.menu.MenuContainer", cl) ?: return
        val setups = menu.declaredMethods.filter {
            it.parameterTypes.contentEquals(arrayOf(Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, View.OnLongClickListener::class.java))
        }
        for (m in setups) XposedBridge.hookMethod(m, object : XC_MethodHook() {
            override fun afterHookedMethod(p: MethodHookParam) {
                guard { addEditButton(p.thisObject as ViewGroup, p.args[0] as Int, p.args[1] as Int) }
            }
        })
        Log.i(TAG, "icons: edit menu setups=${setups.size}")
    }

    private fun addEditButton(menu: ViewGroup, iconSize: Int, color: Int) {
        val id = menu.resources.getIdentifier("settings_button", "id", LAUNCHER)
        val settings = (if (id != 0) menu.findViewById<View>(id) else null) as? TextView ?: return
        val bar = settings.parent as? android.widget.LinearLayout ?: return
        editButton(menu, bar, settings, iconSize, EDIT_BUTTON, "Icons", "Home screen icons",
            IconEditor.menuButtonIcon(menu.context, color, settings.compoundDrawables[1])) { a -> openEditor(a) }
        editButton(menu, bar, settings, iconSize, DOCK_BUTTON, "Dock", "Dock panel",
            dockButtonIcon(menu.context, color)) { a -> openDockEditor(a) }
        editButton(menu, bar, settings, iconSize, SHAPES_BUTTON, "Shapes", "Folder and widget shapes",
            ShapeEditor.menuIcon(menu.context, color)) { a -> openShapeEditor(a) }
        makeBarScrollable(bar)
    }

    /**
     * With our three buttons the bar holds seven, squeezed to fit (user report: too crowded). Wraps Nubia's bar
     * (`home_menu`, alone in a FrameLayout, so nothing is laid out relative to it) in a horizontal scroller and gives
     * each button an equal cell of [BAR_VISIBLE_CELLS] per screen width, so the cut-off last one shows it scrolls.
     */
    private fun makeBarScrollable(bar: android.widget.LinearLayout) {
        val parent = bar.parent as? ViewGroup ?: return
        val scroller = parent as? android.widget.HorizontalScrollView
        if (scroller == null) {
            if (parent !is android.widget.FrameLayout) return
            val lp = bar.layoutParams as? ViewGroup.MarginLayoutParams ?: return
            val index = parent.indexOfChild(bar)
            val wrap = android.widget.HorizontalScrollView(bar.context).apply {
                tag = BAR_SCROLLER
                isHorizontalScrollBarEnabled = false
                overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
                clipToPadding = false
                clipChildren = false
                // The bar's side margins become padding, so buttons scroll out to the screen edges.
                setPadding(lp.leftMargin, 0, lp.rightMargin, 0)
            }
            val wrapLp = android.widget.FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, lp.height).apply {
                topMargin = lp.topMargin
                bottomMargin = lp.bottomMargin
                gravity = (lp as? android.widget.FrameLayout.LayoutParams)?.gravity ?: android.view.Gravity.NO_GRAVITY
            }
            parent.removeViewAt(index)
            wrap.addView(bar, android.widget.FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, lp.height))
            parent.addView(wrap, index, wrapLp)
        }
        val sc = bar.parent as? View ?: return
        val outer = sc.parent as? View
        val visible = bar.resources.displayMetrics.widthPixels - sc.paddingLeft - sc.paddingRight -
            (outer?.paddingLeft ?: 0) - (outer?.paddingRight ?: 0)
        val cell = (visible / BAR_VISIBLE_CELLS).toInt()
        for (i in 0 until bar.childCount) {
            val c = bar.getChildAt(i)
            val clp = c.layoutParams as? android.widget.LinearLayout.LayoutParams ?: continue
            if (clp.width == cell && clp.weight == 0f && clp.leftMargin == 0 && clp.rightMargin == 0) continue
            clp.width = cell
            clp.weight = 0f
            clp.leftMargin = 0
            clp.rightMargin = 0
            c.layoutParams = clp
        }
    }

    /** One edit-mode bar button, styled like 桌面设置 and placed before it. */
    private fun editButton(menu: ViewGroup, bar: android.widget.LinearLayout, settings: TextView, iconSize: Int, tag: String,
                           label: String, description: String, icon: Drawable, open: (Activity) -> Unit) {
        val existing = bar.findViewWithTag<TextView>(tag)
        val b = existing ?: TextView(menu.context).apply {
            this.tag = tag
            text = dev.nebula.glass.ui.L(label)
            contentDescription = dev.nebula.glass.ui.L(description)
            isClickable = true
            setOnClickListener { v ->
                val a = activityOf(v.context) ?: return@setOnClickListener
                // Leave edit mode first so the editor works on the real, full-size home screen.
                a.onBackPressed()
                v.postDelayed({ guard { open(a) } }, 380)
            }
            bar.addView(this, bar.indexOfChild(settings), android.widget.LinearLayout.LayoutParams(settings.layoutParams as android.widget.LinearLayout.LayoutParams))
        }
        b.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, settings.textSize)
        b.typeface = settings.typeface
        b.setTextColor(settings.textColors)
        b.gravity = settings.gravity
        b.compoundDrawablePadding = settings.compoundDrawablePadding
        b.setPadding(settings.paddingLeft, settings.paddingTop, settings.paddingRight, settings.paddingBottom)
        b.setShadowLayer(settings.shadowRadius, settings.shadowDx, settings.shadowDy, settings.shadowColor)
        val size = settings.compoundDrawables[1]?.bounds?.width()?.takeIf { it > 0 } ?: iconSize
        b.setCompoundDrawables(null, icon.apply { setBounds(0, 0, size, size) }, null, null)
        b.visibility = settings.visibility
    }

    private fun openByAction(a: Activity, action: String) {
        when (action) {
            ACTION_EDIT_DOCK -> openDockEditor(a)
            GlassSettings.ACTION_EDIT_SHAPES -> openShapeEditor(a)
            else -> openEditor(a)
        }
    }

    private fun openDockEditor(a: Activity) {
        if (editing()) return
        dockEditor = DockEditor.open(a) { dockEditor = null }
    }

    private fun openShapeEditor(a: Activity) {
        if (editing()) return
        shapeEditor = ShapeEditor.open(a) { shapeEditor = null }
    }

    /** Edit-mode bar button for the dock editor: Nubia's translucent disc with a dock bar and three dots. */
    private fun dockButtonIcon(ctx: Context, color: Int): Drawable {
        val dp = ctx.resources.displayMetrics.density
        return object : Drawable() {
            private val disc = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = (color and 0xFFFFFF) or 0x38000000 }
            private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color; style = Paint.Style.STROKE; strokeWidth = 1.8f * dp }
            private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }
            override fun draw(c: Canvas) {
                val b = bounds
                val r = minOf(b.width(), b.height()) / 2f
                val cx = b.exactCenterX(); val cy = b.exactCenterY()
                c.drawCircle(cx, cy, r, disc)
                val w = r * 1.12f; val h = r * 0.5f
                c.drawRoundRect(cx - w / 2, cy - h / 2, cx + w / 2, cy + h / 2, h / 2, h / 2, p)
                for (i in -1..1) c.drawCircle(cx + i * w * 0.27f, cy, h * 0.16f, dot)
            }
            override fun setAlpha(alpha: Int) { disc.alpha = alpha * 0x38 / 255; p.alpha = alpha; dot.alpha = alpha }
            override fun setColorFilter(cf: android.graphics.ColorFilter?) { p.colorFilter = cf; disc.colorFilter = cf; dot.colorFilter = cf }
            @Deprecated("Deprecated in Java")
            override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
        }
    }

    private fun hookOptionsMenu(cl: ClassLoader) {
        val popup = XposedHelpers.findClassIfExists("com.android.launcher3.views.OptionsPopupView", cl) ?: return
        val build = popup.declaredMethods.firstOrNull {
            Modifier.isStatic(it.modifiers) && java.util.List::class.java.isAssignableFrom(it.returnType) &&
                it.parameterTypes.size == 1 && Activity::class.java.isAssignableFrom(it.parameterTypes[0])
        }
        if (build == null) {
            Log.w(TAG, "icons: options list builder not found")
            return
        }
        XposedBridge.hookMethod(build, object : XC_MethodHook() {
            override fun afterHookedMethod(p: MethodHookParam) {
                guard {
                    @Suppress("UNCHECKED_CAST")
                    val list = p.result as? MutableList<Any?> ?: return@guard
                    val a = p.args[0] as Activity
                    launcher = WeakReference(a)
                    menuItem(list.firstOrNull() ?: return@guard, a, popup)?.let { list.add(1.coerceAtMost(list.size), it) }
                }
            }
        })
        Log.i(TAG, "icons: options menu ${build.name}")
    }

    /** A copy of Nubia's own option item (same class) with our label, icon and action. */
    private fun menuItem(template: Any, a: Activity, popupClass: Class<*>): Any? {
        val cls = template.javaClass
        val ctor = cls.declaredConstructors.firstOrNull { it.parameterTypes.size == 5 } ?: return null
        val fields = allFields(cls).filter { !Modifier.isStatic(it.modifiers) }.onEach { it.isAccessible = true }
        val stats = fields.firstOrNull { it.type == ctor.parameterTypes[3] }?.get(template)
        val listener = View.OnLongClickListener { v ->
            var p: View? = v
            while (p != null && !popupClass.isInstance(p)) p = p.parent as? View
            p?.let { runCatching { XposedHelpers.callMethod(it, "close", true) } }
            guard { openEditor(a) }
            true
        }
        ctor.isAccessible = true
        val item = ctor.newInstance(a, android.R.string.untitled, android.R.drawable.ic_menu_edit, stats, listener)
        fields.firstOrNull { it.type == CharSequence::class.java }?.set(item, dev.nebula.glass.ui.L("Home screen icons"))
        fields.firstOrNull { it.type == Drawable::class.java }?.set(item, IconEditor.menuIcon(a))
        return item
    }

    private fun openEditor(a: Activity) {
        if (editing()) return
        val r = restyler ?: return
        val sample = views.filter { it.isAttachedToWindow && it.isShown }
            .mapNotNull { tv -> componentOf(tv)?.let { cn -> bitmapOf(tv.compoundDrawables[1]!!)?.let { cn to it } } }
            .take(IconEditor.SAMPLES)
        editor = IconEditor.open(a, r, sample) { editor = null }
    }

    private fun activityOf(c: Context?): Activity? {
        var x = c
        while (x is ContextWrapper) {
            if (x is Activity) return x
            x = x.baseContext
        }
        return null
    }

    companion object {
        private const val TAG = "NebulaGlass"
        private const val LAUNCHER = "com.zte.mifavor.launcher"
        /** Sent by the settings app ("Edit on home screen"); the sender must hold the module's signature permission. */
        const val ACTION_EDIT = GlassSettings.ACTION_EDIT_ICONS
        private const val EDIT_BUTTON = "nebula.iconsButton"
        private const val DOCK_BUTTON = "nebula.dockButton"
        private const val SHAPES_BUTTON = "nebula.shapesButton"
        private const val BAR_SCROLLER = "nebula.barScroller"
        /** Buttons visible at once in the edit-mode bar; the half one shows that it scrolls. */
        private const val BAR_VISIBLE_CELLS = 4.5f
        const val ACTION_EDIT_DOCK = GlassSettings.ACTION_EDIT_DOCK

        /** Nubia's fake components: the folder "添加" (batch add) tile is `theme.folder.add/theme.folder.add.`. */
        private val PSEUDO_PACKAGES = setOf("theme.folder.add")
        private const val ITEM_TYPE_APPLICATION = 0
        /** Marks a shortcut's owner: no activity has this class name, so its own art is always used. */
        const val SHORTCUT_SUFFIX = "#shortcut"
        /** Owner marker for bitmaps that belong to a pseudo item: always drawn stock. */
        private val STOCK = ComponentName("nebula.stock", "nebula.stock.Stock")

        private const val DISPLAY_WORKSPACE = 0
        private const val DISPLAY_OPEN_FOLDER = 2
        private const val DISPLAY_HOTSEAT = 5
        private val SUPPORTED_DISPLAYS = setOf(DISPLAY_WORKSPACE, DISPLAY_OPEN_FOLDER, DISPLAY_HOTSEAT)

        private fun allFields(c: Class<*>): List<Field> {
            val out = ArrayList<Field>()
            var k: Class<*>? = c
            while (k != null && k != Any::class.java) { out += k.declaredFields; k = k.superclass }
            return out
        }

        private fun instanceBitmapField(type: Class<*>): Field? =
            if (type.isPrimitive || type.isArray || type.name.startsWith("java.") || type.name.startsWith("android.")) null
            else allFields(type).firstOrNull { !Modifier.isStatic(it.modifiers) && it.type == Bitmap::class.java }

        private inline fun guard(block: () -> Unit) {
            try { block() } catch (t: Throwable) { Log.e(TAG, "icons", t) }
        }
    }
}
