package dev.nebula.glass.hook

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.ViewParent
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import dev.nebula.glass.GlassSettings

/**
 * Helpers every hook group shares (one copy instead of one per hook file).
 * Framework-only: runs inside the host processes.
 */
internal object Host {
    const val TAG = "NebulaGlass"
    const val SYSTEMUI = "com.android.systemui"
    const val LAUNCHER = "com.zte.mifavor.launcher"
    const val BOARD = "com.zte.mifavor.miboard"
}

/**
 * Runs [block] and logs instead of throwing: a throw inside a host draw, layout or attach path must never escape
 * (SystemUI crash loops trigger RescueParty). `return@guard` leaves the block early.
 */
internal inline fun guard(where: String, block: () -> Unit) {
    try { block() } catch (t: Throwable) { Log.e(Host.TAG, where, t) }
}

/** The view's id entry name (`R.id.<name>` in its own package), or null when it has none. */
internal fun idName(v: View): String? =
    if (v.id == View.NO_ID) null else try { v.resources.getResourceEntryName(v.id) } catch (_: Throwable) { null }

/** True when the view's own configuration is in dark mode. */
/** A system property (hidden `SystemProperties.get`), for `debug.nebula.*` switches; null when unreadable. */
internal fun sysProp(k: String): String? = try {
    Class.forName("android.os.SystemProperties").getMethod("get", String::class.java).invoke(null, k) as? String
} catch (_: Throwable) { null }

internal fun isNight(v: View): Boolean = GlassSettings.isNight(v.context)

/** True when any parent of [v] is an instance of [cls]. */
internal fun hasAncestor(v: View, cls: Class<*>): Boolean {
    var p: ViewParent? = v.parent
    while (p != null) { if (cls.isInstance(p)) return true; p = p.parent }
    return false
}

/** Invalidates every text, image (and optionally progress) view under [v], e.g. after an ink flip. */
internal fun redrawContent(v: View, progress: Boolean = false) {
    if (v is TextView || v is ImageView || (progress && v is ProgressBar)) v.invalidate()
    if (v is ViewGroup) for (i in 0 until v.childCount) redrawContent(v.getChildAt(i), progress)
}

private val modeReceivers = HashSet<String>()

/**
 * Registers the shell debug switch `adb shell am broadcast -a <action> --es mode glass|stock` once per process.
 * Only shell (DUMP permission) can send it. [onMode] gets the intent; it is called on the main thread.
 */
internal fun registerModeSwitch(ctx: Context, action: String, onMode: (Intent) -> Unit) {
    synchronized(modeReceivers) { if (!modeReceivers.add(action)) return }
    ctx.registerReceiver(object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) = guard(action) { onMode(i) }
    }, IntentFilter(action), android.Manifest.permission.DUMP, null, Context.RECEIVER_EXPORTED)
}

/** `mode` extra of a switch broadcast as glass (true) / stock (false), or null for anything else. */
internal fun Intent.glassMode(): Boolean? = when (getStringExtra("mode")) { "glass" -> true; "stock" -> false; else -> null }

/**
 * Lenses record their backdrop at the view's screen position. Launcher pages, the board and folders move views by
 * scroll or translation without redrawing them, so each frame this checks the views whose lens was recorded and
 * calls [onMoved] for any that moved. Only views that recorded are walked (not every icon ever seen).
 */
internal class MoveWatch(
    private val where: String,
    private val visibleOnly: Boolean = true,
    private val active: () -> Boolean = { true },
    private val onMoved: (View) -> Unit,
) {
    private val at = java.util.WeakHashMap<View, Long>()
    private val roots: MutableSet<View> = java.util.Collections.newSetFromMap(java.util.WeakHashMap())
    private val loc = IntArray(2)
    private val rect = android.graphics.Rect()

    /** The views recorded so far (live ones only). */
    val views: List<View> get() = at.keys.toList()

    /** Call right after [v]'s lens recorded: remembers where it is and watches its window. */
    fun recorded(v: View) {
        v.getLocationOnScreen(loc)
        at[v] = pack(loc)
        val root = v.rootView
        if (roots.add(root)) root.viewTreeObserver.addOnPreDrawListener { if (active()) check(); true }
    }

    fun forget(v: View) { at.remove(v) }

    private fun check() = guard(where) {
        if (at.isEmpty()) return@guard
        for ((v, prev) in at.entries) {
            if (!v.isAttachedToWindow || !v.isShown) continue
            if (visibleOnly && !v.getGlobalVisibleRect(rect)) continue
            v.getLocationOnScreen(loc)
            if (pack(loc) != prev) onMoved(v)
        }
    }

    companion object {
        fun pack(l: IntArray) = (l[0].toLong() shl 32) or (l[1].toLong() and 0xffffffffL)
    }
}
