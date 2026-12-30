package dev.nebula.glass

import android.app.WallpaperManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.drawable.BitmapDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.View
import org.json.JSONObject
import java.io.File

/**
 * Backdrop source 2: the static system or lock-screen wallpaper, painted in screen coordinates.
 * For `FLAG_LOCK` in SystemUI, prefers Nubia's exact screen-cropped lock wallpaper file from
 * `MY_CLOCK_STYLE` (`depth_background_wp_*`) and observes style changes live.
 */
class WallpaperBackdrop(
    context: Context,
    private val which: Int = WallpaperManager.FLAG_SYSTEM,
    private val preBlurPx: Float = 0f,
    private val downscale: Int = 1,
) : OffscreenView(context) {
    private val listeners = ArrayList<() -> Unit>()

    override val contentVersion: Long
        get() = if (bitmap?.isRecycled == false) currentVersion else LIVE

    fun addListener(l: () -> Unit) { if (l !in listeners) listeners.add(l) }

    private fun changed() {
        bumpVersion()
        for (l in listeners.toList()) l()
    }

    var bitmap: Bitmap? = null
        private set
    var isLive = false
        private set
    private var exactLockCrop = false

    private val xOffset get() = pageX
    private val yOffset get() = pageY
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val matrix = Matrix()
    private val main = Handler(Looper.getMainLooper())
    private val wm = WallpaperManager.getInstance(context)
    private val colorsListener = WallpaperManager.OnColorsChangedListener { _, flags ->
        if (flags and which != 0) reload()
    }
    private val styleObserver = object : ContentObserver(main) {
        override fun onChange(selfChange: Boolean) {
            if (which == WallpaperManager.FLAG_LOCK) reload()
        }
    }

    init {
        val dm = context.resources.displayMetrics
        layoutTo(dm.widthPixels, dm.heightPixels)
    }

    private var retries = 0
    private val unlockReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            if (bitmap == null && !isLive) { retries = 0; reload() }
        }
    }

    fun start() {
        try { wm.addOnColorsChangedListener(colorsListener, main) } catch (t: Throwable) { Log.w(TAG, "colors listener", t) }
        if (which == WallpaperManager.FLAG_LOCK) {
            try {
                context.contentResolver.registerContentObserver(
                    Settings.System.getUriFor("MY_CLOCK_STYLE"), false, styleObserver
                )
            } catch (_: Throwable) {}
        }
        try {
            val f = IntentFilter().apply {
                addAction(Intent.ACTION_USER_UNLOCKED); addAction(Intent.ACTION_USER_PRESENT); addAction(Intent.ACTION_SCREEN_ON)
            }
            context.registerReceiver(unlockReceiver, f)
        } catch (t: Throwable) { Log.w(TAG, "unlock receiver", t) }
        reload()
    }

    fun stop() {
        try { wm.removeOnColorsChangedListener(colorsListener) } catch (_: Throwable) {}
        try { context.contentResolver.unregisterContentObserver(styleObserver) } catch (_: Throwable) {}
        try { context.unregisterReceiver(unlockReceiver) } catch (_: Throwable) {}
    }

    fun setOffsets(x: Float, y: Float) = setPageOffsets(x, y)

    fun reload() {
        worker.execute {
            var result: Bitmap? = null
            var live = false
            var exactCrop = false
            // The pre-blurred copy ends at a quarter size anyway: decode at half (a quarter of the peak memory).
            val sample = if (preBlurPx > 0f) maxOf(2, downscale) else downscale
            try {
                if (which == WallpaperManager.FLAG_LOCK) {
                    val nubia = decodeNubiaLockCrop(sample)
                    if (nubia != null) {
                        live = nubia.first
                        if (!live && nubia.second != null) {
                            result = if (preBlurPx > 0f) preBlur(nubia.second!!, preBlurPx, sample) else nubia.second
                            exactCrop = true
                        }
                    }
                }
                if (result == null && !live) {
                    live = wm.wallpaperInfo != null && which != WallpaperManager.FLAG_LOCK
                    if (!live) {
                        val decoded = decodeFile(sample)
                        if (decoded != null) {
                            result = if (preBlurPx > 0f) preBlur(decoded, preBlurPx, sample).also { decoded.recycle() } else decoded
                        } else {
                            val shared = ((wm.getDrawable(which) ?: wm.drawable) as? BitmapDrawable)?.bitmap
                                ?.takeIf { !it.isRecycled }
                            if (shared != null) result = when {
                                preBlurPx > 0f -> preBlur(shared, preBlurPx)
                                downscale > 1 -> Bitmap.createScaledBitmap(shared, maxOf(1, shared.width / downscale),
                                    maxOf(1, shared.height / downscale), true)
                                else -> shared.copy(Bitmap.Config.ARGB_8888, false)
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "wallpaper unavailable", t)
            }
            Log.i(TAG, "wallpaper which=$which ${result?.width}x${result?.height} exact=$exactCrop live=$live")
            main.post {
                bitmap = result
                isLive = live
                exactLockCrop = exactCrop
                changed()
                if (result == null && !live && retries++ < 6) main.postDelayed({ reload() }, 2000L * retries)
                else if (result != null) retries = 0
            }
        }
    }

    /**
     * Reads Nubia's exact visible lock-screen crop saved by `MyDepthLockScreenEditActivity` in
     * `MY_CLOCK_STYLE` (`/data/user_de/0/com.android.systemui/files/depth_background_wp_*`).
     * Returns `(isLive, bitmap)`.
     */
    private fun decodeNubiaLockCrop(sample: Int): Pair<Boolean, Bitmap?>? = try {
        val raw = Settings.System.getString(context.contentResolver, "MY_CLOCK_STYLE")
        if (raw.isNullOrBlank()) null else {
            val json = JSONObject(raw)
            val wpType = json.optInt("wallpaperType", json.optInt("mWallpaperType", 0))
            if (wpType != 0) {
                true to null
            } else {
                val path = json.optString("wallpaperPath").ifBlank { json.optString("mWallpaperPath") }
                val f = if (path.isNotBlank()) File(path) else null
                if (f != null && f.isFile && f.canRead()) {
                    val opt = BitmapFactory.Options().apply {
                        inSampleSize = maxOf(1, sample)
                        inPreferredConfig = Bitmap.Config.ARGB_8888
                    }
                    val crop = BitmapFactory.decodeFile(f.absolutePath, opt)
                    // Nubia only rewrites this crop from its own lock-style editor: after a wallpaper is set
                    // elsewhere it keeps the previous picture (the glass showed an old sea photo over the new
                    // wallpaper). Trust it only while it still shows the real lock wallpaper.
                    if (crop != null && !matchesLockWallpaper(crop)) {
                        Log.i(TAG, "Nubia lock crop is stale (not the current lock wallpaper); using the wallpaper file")
                        null
                    } else false to crop
                } else null
            }
        }
    } catch (_: Throwable) { null }

    /**
     * Whether [crop] (a screen-sized crop) shows the current lock wallpaper: both centre-filled to the screen's
     * aspect, shrunk to a coarse thumbnail and compared by mean colour difference. Unreadable wallpaper = trust.
     */
    private fun matchesLockWallpaper(crop: Bitmap): Boolean {
        val wp = decodeFile(8) ?: return true
        val a = thumb(crop, crop.width.toFloat() / crop.height)
        val b = thumb(wp, crop.width.toFloat() / crop.height)
        var diff = 0L
        for (i in a.indices) {
            val x = a[i]; val y = b[i]
            diff += kotlin.math.abs(((x shr 16) and 255) - ((y shr 16) and 255)) +
                kotlin.math.abs(((x shr 8) and 255) - ((y shr 8) and 255)) +
                kotlin.math.abs((x and 255) - (y and 255))
        }
        val mean = diff / (a.size * 3f)
        return mean < STALE_CROP_DIFF
    }

    /** [b] centre-cropped to [aspect] (w / h) and shrunk to [THUMB_W] px wide. */
    private fun thumb(b: Bitmap, aspect: Float): IntArray {
        var w = b.width; var h = b.height
        if (w.toFloat() / h > aspect) w = (h * aspect).toInt().coerceAtLeast(1) else h = (w / aspect).toInt().coerceAtLeast(1)
        val tw = THUMB_W
        val th = (tw / aspect).toInt().coerceAtLeast(1)
        val src = Bitmap.createBitmap(b, (b.width - w) / 2, (b.height - h) / 2, w, h)
        val small = Bitmap.createScaledBitmap(src, tw, th, true)
        return IntArray(tw * th).also { small.getPixels(it, 0, tw, 0, 0, tw, th) }
    }

    private fun decodeFile(sample: Int): Bitmap? {
        for (flag in if (which == WallpaperManager.FLAG_LOCK) intArrayOf(WallpaperManager.FLAG_LOCK, WallpaperManager.FLAG_SYSTEM) else intArrayOf(which)) {
            try {
                wm.getWallpaperFile(flag)?.use { fd ->
                    val opt = BitmapFactory.Options().apply {
                        inSampleSize = maxOf(1, sample)
                        inPreferredConfig = Bitmap.Config.ARGB_8888
                    }
                    BitmapFactory.decodeFileDescriptor(fd.fileDescriptor, null, opt)?.let { return it }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "wallpaper file $flag", t)
            }
        }
        return null
    }

    override fun onDraw(canvas: Canvas) {
        val b = bitmap?.takeIf { !it.isRecycled } ?: return
        if (!mapTo(b, matrix)) return
        paint.colorFilter = if (which == WallpaperManager.FLAG_LOCK) lockColorFilter else null
        canvas.drawBitmap(b, matrix, paint)
        if (which == WallpaperManager.FLAG_LOCK) drawScenes(canvas)
    }

    /** [m] = how [b] is drawn at this view's size (centre-crop at the page offsets). False before layout. */
    private fun mapTo(b: Bitmap, m: Matrix): Boolean {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return false
        val scale = maxOf(w / b.width, h / b.height)
        val sw = b.width * scale
        val sh = b.height * scale
        // Lock-screen ImageWallpaper crops wide multi-screen bitmaps from x=0 (mCropHint 0..1216), not launcher scroll!
        val effX = when {
            exactLockCrop -> 0.5f
            which == WallpaperManager.FLAG_LOCK && b.width > b.height * 1.2f -> 0f
            else -> xOffset
        }
        val effY = if (which == WallpaperManager.FLAG_LOCK) 0.5f else yOffset
        m.setScale(scale, scale)
        m.postTranslate(-(sw - w) * effX, -(sh - h) * effY)
        return true
    }

    private val sampleMatrix = Matrix()
    private val sampleInverse = Matrix()
    private val samplePt = FloatArray(2)

    /**
     * Mean relative luminance (linear, 0..1) of the wallpaper as this view draws it, over [r] in its coordinates (the
     * screen, once laid out to it), from a 6 x 6 grid of samples; null when unknown (no bitmap yet, a hardware bitmap,
     * or not laid out). For choosing light or dark ink over glass. Main thread.
     */
    fun luminance(r: android.graphics.RectF): Float? {
        val b = bitmap?.takeIf { !it.isRecycled && it.config != Bitmap.Config.HARDWARE } ?: return null
        if (r.isEmpty || !mapTo(b, sampleMatrix) || !sampleMatrix.invert(sampleInverse)) return null
        var sum = 0f
        var n = 0
        for (iy in 0 until GRID) for (ix in 0 until GRID) {
            samplePt[0] = r.left + r.width() * (ix + 0.5f) / GRID
            samplePt[1] = r.top + r.height() * (iy + 0.5f) / GRID
            sampleInverse.mapPoints(samplePt)
            val x = samplePt[0].toInt().coerceIn(0, b.width - 1)
            val y = samplePt[1].toInt().coerceIn(0, b.height - 1)
            sum += android.graphics.Color.luminance(b.getPixel(x, y) or 0xFF000000.toInt())
            n++
        }
        return if (n == 0) null else sum / n
    }

    // ---- Nubia's lock-screen magazine: pictures SystemUI shows over the lock wallpaper ----

    /**
     * The magazine's page views (`com.zte.lockscreen` `wallpaper_view`). Swiping the lock screen left browses
     * pictures without setting the wallpaper, so the glass must refract what those views show, where they are now.
     */
    private val scenes: MutableSet<android.widget.ImageView> = java.util.Collections.newSetFromMap(java.util.WeakHashMap())
    private val sceneLoc = IntArray(2)
    private val sceneDst = android.graphics.RectF()
    private var sceneSig = 0L
    private var sceneFrame = -1L

    /** Main thread. Registers a magazine page view; the glass follows it from the next frame. */
    fun trackScene(v: android.widget.ImageView) {
        if (!scenes.add(v)) { checkScenes(); return }
        v.viewTreeObserver.addOnPreDrawListener { checkScenes(); true }
        checkScenes()
    }

    private inline fun forVisibleScene(block: (android.widget.ImageView, Bitmap, Float) -> Unit) {
        for (v in scenes) {
            if (!v.isAttachedToWindow || !v.isShown || v.width <= 0 || v.height <= 0) continue
            val bmp = (v.drawable as? BitmapDrawable)?.bitmap?.takeIf { !it.isRecycled } ?: continue
            var a = v.alpha
            var p = v.parent
            while (p is View && a > 0.02f) { a *= p.alpha; p = p.parent }
            if (a <= 0.02f) continue
            block(v, bmp, a)
        }
    }

    /** Redraws the glass when a page moved, faded or changed picture: once per frame at most. */
    private fun checkScenes() {
        val frame = android.view.animation.AnimationUtils.currentAnimationTimeMillis()
        if (frame == sceneFrame) return
        sceneFrame = frame
        var sig = 17L
        forVisibleScene { v, bmp, a ->
            v.getLocationOnScreen(sceneLoc)
            if (sceneLoc[0] < width && sceneLoc[0] + v.width > 0 && sceneLoc[1] < height && sceneLoc[1] + v.height > 0) {
                sig = sig * 31 + System.identityHashCode(bmp)
                sig = sig * 31 + sceneLoc[0]
                sig = sig * 31 + sceneLoc[1]
                sig = sig * 31 + (a * 64).toInt()
            }
        }
        if (sig != sceneSig) {
            sceneSig = sig
            changed()
        }
    }

    private fun drawScenes(canvas: Canvas) {
        if (scenes.isEmpty()) return
        val alpha = paint.alpha
        forVisibleScene { v, bmp, a ->
            val d = v.drawable ?: return@forVisibleScene
            v.getLocationOnScreen(sceneLoc)
            val save = canvas.save()
            canvas.translate(sceneLoc[0].toFloat(), sceneLoc[1].toFloat())
            canvas.clipRect(0, 0, v.width, v.height)
            canvas.translate(v.paddingLeft.toFloat(), v.paddingTop.toFloat())
            canvas.concat(v.imageMatrix)
            sceneDst.set(d.bounds)
            paint.alpha = (a * 255).toInt().coerceIn(0, 255)
            canvas.drawBitmap(bmp, null, sceneDst, paint)
            canvas.restoreToCount(save)
        }
        paint.alpha = alpha
    }

    companion object {
        private const val TAG = "NebulaGlass"
        /** [luminance] samples a GRID x GRID raster. */
        private const val GRID = 6
        private const val THUMB_W = 12
        /**
         * Mean per-channel difference (0..255) above which Nubia's crop is another picture. Measured on NX733J:
         * a stale crop (previous wallpaper) scored 63; screenshots of the right wallpaper, with clock, cards and
         * the dim veil on top, still scored 33–37.
         */
        private const val STALE_CROP_DIFF = 45f
        private var shared: WallpaperBackdrop? = null
        private var sharedBlurred: WallpaperBackdrop? = null
        private val blurredCache = LinkedHashMap<Int, WallpaperBackdrop>(4, 0.75f, true)
        private const val MAX_BLUR_CACHE = 3
        private var sharedLock: WallpaperBackdrop? = null
        @Volatile private var lockFilterMode = WallpaperFilter.NATURAL
        @Volatile private var lockFilterColor = WallpaperFilter.DEFAULT_COLOR
        @Volatile private var lockColorFilter: android.graphics.ColorMatrixColorFilter? = null

        @JvmStatic fun setLockFilter(mode: Int, color: Int) {
            val m = mode.coerceIn(0, WallpaperFilter.COUNT - 1)
            val c = color or 0xFF000000.toInt()
            if (m == lockFilterMode && c == lockFilterColor) return
            lockFilterMode = m
            lockFilterColor = c
            lockColorFilter = WallpaperFilter.filter(m, c)
            sharedLock?.let { it.main.post { it.changed() } }
        }

        @JvmStatic fun sharedLock(context: Context): WallpaperBackdrop =
            sharedLock ?: WallpaperBackdrop(context.applicationContext, WallpaperManager.FLAG_LOCK, downscale = 2).also { sharedLock = it; it.start() }

        @JvmStatic fun sharedBlurred(context: Context): WallpaperBackdrop =
            sharedBlurred ?: WallpaperBackdrop(context.applicationContext, preBlurPx = 40f).also { sharedBlurred = it; it.start() }

        /**
         * Pre-blurred wallpaper cached for any requested [radiusPx] (quantized to 4 px buckets),
         * so home-screen glass avoids per-view GPU blurs at every Blur slider setting (including
         * the default 30 %). Returns [shared] when blur is ~0 and [sharedBlurred] at 40 px.
         */
        @JvmStatic fun sharedBlurred(context: Context, radiusPx: Float): WallpaperBackdrop {
            val q = ((radiusPx.coerceIn(0f, 120f) + 2f).toInt() / 4) * 4
            if (q <= 0) return shared(context)
            if (q == 40) return sharedBlurred(context)
            synchronized(blurredCache) {
                blurredCache[q]?.let { return it }
                if (blurredCache.size >= MAX_BLUR_CACHE) {
                    val it = blurredCache.entries.iterator()
                    if (it.hasNext()) {
                        val oldest = it.next().value
                        it.remove()
                        oldest.stop()
                    }
                }
                return WallpaperBackdrop(context.applicationContext, preBlurPx = q.toFloat()).also {
                    blurredCache[q] = it
                    it.start()
                }
            }
        }

        /** [src] downscaled and box-blurred by [radiusPx] (full-size px); [srcScale] = how far [src] is already shrunk. */
        @JvmStatic fun preBlur(src: Bitmap, radiusPx: Float, srcScale: Int = 1): Bitmap {
            val targetScale = if (radiusPx < 16f) 2 else 4
            val w = maxOf(1, src.width * srcScale / targetScale)
            val h = maxOf(1, src.height * srcScale / targetScale)
            val scaled = Bitmap.createScaledBitmap(src, w, h, true)
            val small = if (scaled !== src && scaled.isMutable && scaled.config == Bitmap.Config.ARGB_8888) scaled
                else scaled.copy(Bitmap.Config.ARGB_8888, true).also { if (scaled !== src) scaled.recycle() }
            val px = IntArray(w * h)
            small.getPixels(px, 0, w, 0, 0, w, h)
            val r = maxOf(1, (radiusPx / targetScale.toFloat() / 1.73f).toInt())
            val tmp = IntArray(w * h)
            repeat(3) { boxH(px, tmp, w, h, r); boxV(tmp, px, w, h, r) }
            small.setPixels(px, 0, w, 0, 0, w, h)
            return small
        }

        private fun boxH(src: IntArray, dst: IntArray, w: Int, h: Int, r: Int) {
            val n = 2 * r + 1
            for (y in 0 until h) {
                var a = 0; var rr = 0; var g = 0; var b = 0
                val row = y * w
                for (i in -r..r) { val c = src[row + i.coerceIn(0, w - 1)]; a += c ushr 24; rr += (c shr 16) and 255; g += (c shr 8) and 255; b += c and 255 }
                for (x in 0 until w) {
                    dst[row + x] = ((a / n) shl 24) or ((rr / n) shl 16) or ((g / n) shl 8) or (b / n)
                    val o = src[row + (x - r).coerceIn(0, w - 1)]; val i = src[row + (x + r + 1).coerceIn(0, w - 1)]
                    a += (i ushr 24) - (o ushr 24); rr += ((i shr 16) and 255) - ((o shr 16) and 255)
                    g += ((i shr 8) and 255) - ((o shr 8) and 255); b += (i and 255) - (o and 255)
                }
            }
        }

        private fun boxV(src: IntArray, dst: IntArray, w: Int, h: Int, r: Int) {
            val n = 2 * r + 1
            for (x in 0 until w) {
                var a = 0; var rr = 0; var g = 0; var b = 0
                for (i in -r..r) { val c = src[i.coerceIn(0, h - 1) * w + x]; a += c ushr 24; rr += (c shr 16) and 255; g += (c shr 8) and 255; b += c and 255 }
                for (y in 0 until h) {
                    dst[y * w + x] = ((a / n) shl 24) or ((rr / n) shl 16) or ((g / n) shl 8) or (b / n)
                    val o = src[(y - r).coerceIn(0, h - 1) * w + x]; val i = src[(y + r + 1).coerceIn(0, h - 1) * w + x]
                    a += (i ushr 24) - (o ushr 24); rr += ((i shr 16) and 255) - ((o shr 16) and 255)
                    g += ((i shr 8) and 255) - ((o shr 8) and 255); b += (i and 255) - (o and 255)
                }
            }
        }

        @JvmStatic fun shared(context: Context): WallpaperBackdrop =
            shared ?: WallpaperBackdrop(context.applicationContext, downscale = 2).also { shared = it; it.start() }

        @Volatile private var pageX = 0.5f
        @Volatile private var pageY = 0.5f

        @JvmStatic fun setPageOffsets(x: Float, y: Float) {
            val nx = if (x.isNaN()) 0.5f else x.coerceIn(0f, 1f)
            val ny = if (y.isNaN()) 0.5f else y.coerceIn(0f, 1f)
            if (nx == pageX && ny == pageY) return
            pageX = nx; pageY = ny
            val extras = synchronized(blurredCache) { blurredCache.values.toList() }
            for (b in listOfNotNull(shared, sharedBlurred) + extras) b.changed()
        }
        private val worker = Workers.serial("NebulaWallpaper")
    }
}
