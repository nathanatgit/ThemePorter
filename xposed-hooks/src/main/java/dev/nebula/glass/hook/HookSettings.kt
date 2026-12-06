package dev.nebula.glass.hook

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.util.Log
import io.github.libxposed.api.XposedInterface
import dev.nebula.glass.GlassSettings

/**
 * Hook-process side of [GlassSettings]: loads the saved settings at hook time from the module's remote
 * preferences (libxposed API 102, written by the settings app through XposedService), then follows live
 * changes broadcast by the settings app.
 * Kept out of [GlassSettings] because the settings app has no Xposed classes at runtime.
 */
object HookSettings {
    private const val TAG = "NebulaGlass"
    private var loaded = false
    private var attached = false

    /** Set by [NebulaModule] when the framework loads the module into this process. */
    @Volatile var module: XposedInterface? = null

    /** Load saved settings once per process. Safe to call from every hook's handleLoadPackage. */
    fun load() {
        if (loaded) return
        loaded = true
        try {
            val m = module ?: run { Log.w(TAG, "settings load: module not attached, using defaults"); return }
            val json = m.getRemotePreferences(GlassSettings.PREFS).getString(GlassSettings.KEY, null)
            GlassSettings.update(json)
            Log.i(TAG, "settings loaded: saved=${json != null}")
        } catch (t: Throwable) {
            Log.w(TAG, "settings load failed, using defaults", t)
        }
    }

    /** Start following live changes. Needs a Context, so hooks call it on first use. Main thread. */
    fun attach(ctx: Context) {
        if (attached) return
        attached = true
        try {
            ctx.applicationContext.registerReceiver(object : BroadcastReceiver() {
                override fun onReceive(c: Context, i: Intent) {
                    GlassSettings.update(i.getStringExtra(GlassSettings.EXTRA))
                    Log.i(TAG, "settings updated")
                }
            }, IntentFilter(GlassSettings.ACTION), GlassSettings.PERMISSION, null, Context.RECEIVER_EXPORTED)
            ctx.applicationContext.registerReceiver(object : BroadcastReceiver() {
                override fun onReceive(c: Context, i: Intent) {
                    GlassSettings.notifyListeners()
                }
            }, IntentFilter(Intent.ACTION_CONFIGURATION_CHANGED), Context.RECEIVER_NOT_EXPORTED)
            // "Follow device tilt": the sensor runs only while some look wants it and the screen is on.
            dev.nebula.glass.LightSourceController.start(ctx) { GlassSettings.config.anySensor() }
            GlassSettings.addListener { dev.nebula.glass.LightSourceController.update() }
        } catch (t: Throwable) {
            attached = false
            Log.e(TAG, "settings receiver failed", t)
        }
    }
}
