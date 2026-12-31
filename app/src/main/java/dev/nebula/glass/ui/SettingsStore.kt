package dev.nebula.glass.ui

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.util.Log
import dev.nebula.glass.GlassConfig
import dev.nebula.glass.GlassSettings
import dev.nebula.glass.GlobalStyle
import dev.nebula.glass.IconStyle
import dev.nebula.glass.LockLayout
import dev.nebula.glass.Shapes
import dev.nebula.glass.StatusBarStyle
import dev.nebula.glass.Surface
import dev.nebula.glass.ThemePreset
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper

import org.json.JSONObject

/**
 * Settings-app side of [GlassSettings]: keeps the editable map (with separate Light and Dark theme
 * presets), saves it in the app's own prefs, mirrors it into the module's remote preferences through
 * LSPosed / Vector's [XposedService] (what the hooks read at start, libxposed API 102) and pushes every
 * change live by broadcast.
 */
class SettingsStore(private val ctx: Context) {
    /** The framework's service; it arrives (binder sent to our XposedProvider) only while the module is enabled. */
    @Volatile private var service: XposedService? = null

    /** False until LSPosed / Vector has connected to the app, i.e. while the module is not active. */
    val hooksCanRead get() = service != null

    private val prefs: SharedPreferences = ctx.getSharedPreferences(LOCAL_PREFS, Context.MODE_PRIVATE)
    var config: GlassConfig = GlassConfig.parse(prefs.getString(GlassSettings.KEY, null))
        private set

    private val main = Handler(Looper.getMainLooper())
    private val push = Runnable { persistAndBroadcast() }
    private val statusListeners = java.util.concurrent.CopyOnWriteArrayList<(Boolean) -> Unit>()

    init {
        XposedServiceHelper.registerListener(object : XposedServiceHelper.OnServiceListener {
            override fun onServiceBind(s: XposedService) {
                service = s
                // Vector retains previously granted scope after scope.list changes.
                try {
                    if (!prefs.getBoolean(PALM_SCOPE_MIGRATED, false)) {
                        val palm = "com.xinshuru.inputmethod"
                        if (palm in s.scope) s.removeScope(listOf(palm))
                        if (palm !in s.scope) prefs.edit().putBoolean(PALM_SCOPE_MIGRATED, true).apply()
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "Could not remove Palm from scope", t)
                }
                try {
                    Log.i(TAG, "Xposed service bound: ${s.frameworkName} ${s.frameworkVersion} API ${s.apiVersion}")
                } catch (t: Throwable) {
                    Log.w(TAG, "Xposed service info unavailable", t)
                }
                writeRemote(config.toJson())
                main.post { for (l in statusListeners) l(true) }
            }

            override fun onServiceDied(s: XposedService) {
                if (service === s) service = null
                main.post { for (l in statusListeners) l(hooksCanRead) }
            }
        })
    }

    /** Called on the main thread when the module's active state ([hooksCanRead]) changes. */
    fun addStatusListener(l: (Boolean) -> Unit) { statusListeners += l }

    fun removeStatusListener(l: (Boolean) -> Unit) { statusListeners -= l }

    fun isOn(s: Surface) = config.isOn(s)

    /** Of [pkgs], those not in the module's Vector scope; empty when the framework is not bound (unknown). */
    fun missingScope(pkgs: List<String>): List<String> {
        val s = service ?: return emptyList()
        return try { val scope = s.scope.toSet(); pkgs.filter { it !in scope } } catch (t: Throwable) {
            Log.w(TAG, "scope unavailable", t); emptyList()
        }
    }

    /**
     * Asks the framework to add [pkgs] to the module's scope; Vector shows the user a prompt for each. [done] runs on
     * the main thread with whether the framework approved (false also when it is not bound).
     */
    fun requestScope(pkgs: List<String>, done: (Boolean) -> Unit) {
        val s = service ?: return done(false)
        try {
            s.requestScope(pkgs, object : XposedService.OnScopeEventListener {
                override fun onScopeRequestApproved(approved: List<String>) { main.post { done(true) } }
                override fun onScopeRequestFailed(message: String) {
                    Log.w(TAG, "scope request failed: $message"); main.post { done(false) }
                }
            })
        } catch (t: Throwable) {
            Log.w(TAG, "scope request failed", t); done(false)
        }
    }

    fun setOn(surfaces: List<Surface>, on: Boolean) = commit(config.copy(on = config.on + surfaces.associateWith { on }))

    fun resetGlobal(night: Boolean) = commit(config.withPreset(night, ThemePreset.ios(night)))

    /** Copy one theme preset's parameters into the other (e.g. start Dark from Light). */
    fun copyPreset(fromNight: Boolean, toNight: Boolean) =
        commit(config.withPreset(toNight, config.preset(fromNight)))

    /** Update both Light and Dark global styles together (used by StudioPaletteSync). */
    fun setGlobalPresets(light: GlobalStyle, dark: GlobalStyle) {
        val next = config
            .withPreset(false, config.preset(false).copy(global = light))
            .withPreset(true, config.preset(true).copy(global = dark))
        commit(next)
    }

    /** The look being edited in [night] mode: [scope]'s own, or [scope] == null for All surfaces. */
    fun look(scope: Surface?, night: Boolean) = if (scope == null) config.preset(night).global else config.look(scope, night)

    /** Panel [s] uses the shared look ("Follow all surfaces") in [night] mode. */
    fun follows(s: Surface, night: Boolean) = config.follows(s, night)

    /** Edit a look in [night] mode: the shared one, or a panel's own (it stops following). */
    fun setLook(scope: Surface?, night: Boolean, g: GlobalStyle) {
        val p = config.preset(night)
        val next = if (scope == null) p.copy(global = g)
        else p.copy(own = p.own + (scope to g), follow = p.follow - scope)
        commit(config.withPreset(night, next))
    }

    /** A dimming part's own Dim in [night] mode; kept whether the part follows the shared look or not. */
    fun setDim(s: Surface, night: Boolean, dim: Int) {
        val p = config.preset(night)
        commit(config.withPreset(night, p.copy(dims = p.dims + (s.lookKey to dim.coerceIn(0, GlobalStyle.MAX_DIM)))))
    }

    /** Follow the shared look, or stop, in [night] mode. */
    fun setFollow(s: Surface, night: Boolean, follow: Boolean) {
        val p = config.preset(night)
        val next = if (follow) p.copy(follow = p.follow + s)
        else p.copy(own = p.own + (s to (p.own[s] ?: p.global)), follow = p.follow - s)
        commit(config.withPreset(night, next))
    }

    val shapes get() = config.shapes

    fun setShapes(sh: Shapes) = commit(config.copy(shapes = sh))

    val lock get() = config.lock

    fun setLock(layout: LockLayout) = commit(config.copy(lock = layout))

    /** From the lock-screen editor ([LayoutProvider]): no debounce, the process may not live long. */
    fun saveEditorNow(edited: LockLayout) {
        config = config.copy(lock = config.lock.withEditorFields(edited))
        persistAndBroadcast()
    }

    /** From the launcher's widget menu ([LayoutProvider]). */
    fun saveWidgetsNow(widgets: Map<Int, dev.nebula.glass.WidgetTweak>) {
        config = config.copy(widgets = widgets)
        persistAndBroadcast()
    }

    /** From the launcher's dock editor ([LayoutProvider]): only the dock's place and size are taken. */
    fun saveDockNow(edited: Shapes) {
        config = config.copy(shapes = config.shapes.copy(
            dockWidth = edited.dockWidth, dockPad = edited.dockPad,
            dockOffsetX = edited.dockOffsetX, dockOffsetY = edited.dockOffsetY, dockCorner = edited.dockCorner,
        ))
        persistAndBroadcast()
        for (l in listeners) main.post { l(config) }
    }

    /** From the launcher's shape editor ([LayoutProvider]): only the folder and widget container fields are taken. */
    fun saveShapesNow(edited: Shapes) {
        config = config.copy(shapes = config.shapes.copy(
            folderCorner = edited.folderCorner, folderWidth = edited.folderWidth, folderHeight = edited.folderHeight,
            widgetWidth = edited.widgetWidth, widgetTop = edited.widgetTop, widgetBottom = edited.widgetBottom,
            widgetCorner = edited.widgetCorner,
        ))
        persistAndBroadcast()
        for (l in listeners) main.post { l(config) }
    }

    val icons get() = config.icons

    fun setIcons(style: IconStyle) = commit(config.copy(icons = style))

    /** From the launcher's icon editor ([LayoutProvider]). The source is the app's to set, so it is kept. */
    fun saveIconsNow(edited: IconStyle) {
        config = config.copy(icons = edited.copy(source = config.icons.source))
        persistAndBroadcast()
    }

    val statusBar get() = config.statusBar

    fun setStatusBar(s: StatusBarStyle) = commit(config.copy(statusBar = s))

    /** Pick up what the editor saved meanwhile, unless a change of our own is still waiting to be written. */
    fun reload() {
        if (!main.hasCallbacks(push)) config = GlassConfig.parse(prefs.getString(GlassSettings.KEY, null))
    }

    /**
     * Exports ALL configuration (Light & Dark presets, all per-surface looks & follow flags, all
     * surface switches, Shapes, and Lock screen layout including clock/date/text boxes, weights,
     * and wallpaper filters) as formatted JSON.
     */
    fun exportJson(): String = JSONObject(config.toJson())
        .put("exportApp", GlassSettings.PKG)
        .put("exportVersion", 1)
        .toString(2)

    /**
     * Validates and imports a full configuration JSON string, persisting and broadcasting live to
     * SystemUI, Launcher, and MiBoard immediately.
     */
    fun importJson(raw: String): Boolean = try {
        val obj = JSONObject(raw.trim())
        if (!obj.has("global") && !obj.has("lockLayout") && !obj.has("shapes") && !obj.has("widgets") && !obj.has(IconStyle.KEY) && !obj.has(StatusBarStyle.KEY)) {
            false
        } else {
            main.removeCallbacks(push)
            config = GlassConfig.parse(obj.toString())
            persistAndBroadcast()
            true
        }
    } catch (e: Exception) {
        Log.w(TAG, "settings import failed", e)
        false
    }

    /** Screens that mirror other screens' edits (the icon preview follows the glass look). Main thread. */
    private val listeners = java.util.concurrent.CopyOnWriteArrayList<(GlassConfig) -> Unit>()

    fun addListener(l: (GlassConfig) -> Unit) { listeners += l }

    fun removeListener(l: (GlassConfig) -> Unit) { listeners -= l }

    /** Saving and broadcasting are coalesced so slider drags stay cheap. */
    private fun commit(c: GlassConfig) {
        config = c
        main.removeCallbacks(push)
        main.postDelayed(push, 120)
        for (l in listeners) l(c)
    }

    /** Mirror [json] into the remote preferences the hooks load at process start. No-op while inactive. */
    private fun writeRemote(json: String) {
        val s = service ?: return
        try {
            s.getRemotePreferences(GlassSettings.PREFS).edit().putString(GlassSettings.KEY, json).apply()
        } catch (t: Throwable) {
            Log.w(TAG, "remote preferences write failed", t)
        }
    }

    private fun persistAndBroadcast() {
        val json = config.toJson()
        prefs.edit().putString(GlassSettings.KEY, json).apply()
        writeRemote(json)
        for (pkg in GlassSettings.TARGETS) {
            ctx.sendBroadcast(Intent(GlassSettings.ACTION)
                .setPackage(pkg)
                .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                .putExtra(GlassSettings.EXTRA, json))
        }
    }

    companion object {
        private const val TAG = "NebulaGlass"
        /**
         * App-private settings file. The API 82 world-readable file ([GlassSettings.PREFS]) lived in Vector's folder,
         * which Vector does not serve to API 102 modules: v1.1.1 users carry settings over with Backup / Restore.
         */
        private const val LOCAL_PREFS = "studio"
        private const val PALM_SCOPE_MIGRATED = "palm_scope_migrated"
        @Volatile private var shared: SettingsStore? = null

        /** The one store the app's screens share, so their edits never overwrite each other. */
        fun of(ctx: Context): SettingsStore = shared ?: synchronized(this) {
            shared ?: SettingsStore(ctx.applicationContext).also { shared = it }
        }
    }
}
