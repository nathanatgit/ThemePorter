package dev.nebula.glass.hook

import android.app.Application

/** The host process's [Application] (replaces API 82's `AndroidAppHelper.currentApplication()`). */
internal object HookContext {
    private val current by lazy {
        Class.forName("android.app.ActivityThread").getDeclaredMethod("currentApplication").apply { isAccessible = true }
    }

    fun application(): Application? = try { current.invoke(null) as? Application } catch (_: Throwable) { null }
}
