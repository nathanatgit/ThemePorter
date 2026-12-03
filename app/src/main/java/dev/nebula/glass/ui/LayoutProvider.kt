package dev.nebula.glass.ui

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.Process
import dev.nebula.glass.GlassSettings
import dev.nebula.glass.IconStyle
import dev.nebula.glass.LockLayout
import dev.nebula.glass.WidgetTweak
import java.io.File
import java.io.FileNotFoundException

/**
 * The hooks' way back into the module's settings, so its prefs stay the one store:
 * - SystemUI's lock-screen editor saves the clock, date and custom text boxes;
 * - the launcher saves per-widget settings and the home-screen icon editor's result;
 * - the launcher reads imported icon sets (`content://<authority>/iconset/<id>/<file>`, read-only).
 * Each call is accepted from its own caller only; anyone else gets a SecurityException.
 */
class LayoutProvider : ContentProvider() {
    override fun onCreate() = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val ctx = context ?: return null
        val callers = callers()
        extras ?: return null
        val save: SettingsStore.() -> Unit = when (method) {
            LockLayout.CALL_SAVE_LAYOUT -> {
                if (SYSTEMUI !in callers) throw SecurityException("only System UI may change the lock layout")
                val json = extras.getString(LockLayout.KEY_LAYOUT) ?: return null
                ({ saveEditorNow(LockLayout.fromJson(org.json.JSONObject(json))) })
            }
            WidgetTweak.CALL_SAVE -> {
                if (LAUNCHER !in callers) throw SecurityException("only the launcher may change widget settings")
                val json = extras.getString(WidgetTweak.KEY) ?: return null
                ({ saveWidgetsNow(WidgetTweak.mapFromJson(org.json.JSONObject(json))) })
            }
            IconStyle.CALL_SAVE -> {
                if (LAUNCHER !in callers) throw SecurityException("only the launcher may change the icon style")
                val json = extras.getString(IconStyle.KEY) ?: return null
                ({ saveIconsNow(IconStyle.fromJson(org.json.JSONObject(json))) })
            }
            dev.nebula.glass.Shapes.CALL_SAVE_DOCK -> {
                if (LAUNCHER !in callers) throw SecurityException("only the launcher may change the dock")
                val json = extras.getString(dev.nebula.glass.Shapes.KEY_DOCK) ?: return null
                ({ saveDockNow(dev.nebula.glass.Shapes.fromJson(org.json.JSONObject(json))) })
            }
            dev.nebula.glass.Shapes.CALL_SAVE_SHAPES -> {
                if (LAUNCHER !in callers) throw SecurityException("only the launcher may change folder and widget shapes")
                val json = extras.getString(dev.nebula.glass.Shapes.KEY_SHAPES) ?: return null
                ({ saveShapesNow(dev.nebula.glass.Shapes.fromJson(org.json.JSONObject(json))) })
            }
            else -> return null
        }
        val token = Binder.clearCallingIdentity()
        try {
            SettingsStore.of(ctx).save()
        } finally {
            Binder.restoreCallingIdentity(token)
        }
        return Bundle.EMPTY
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val ctx = context ?: throw FileNotFoundException()
        if (Binder.getCallingUid() != Process.myUid() && callers().none { it in ICON_READERS }) {
            throw SecurityException("only the launcher, System UI and Settings may read icon sets")
        }
        if (mode != "r") throw SecurityException("read-only")
        val seg = uri.pathSegments
        if (seg.size != 3 || seg[0] != "iconset" || !ID.matches(seg[1]) || !FILE.matches(seg[2])) throw FileNotFoundException(uri.path)
        val file = File(File(File(ctx.filesDir, GlassSettings.ICONSET_DIR), seg[1]), seg[2])
        if (!file.isFile) throw FileNotFoundException(uri.path)
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    private fun callers(): List<String> =
        context?.packageManager?.getPackagesForUid(Binder.getCallingUid())?.toList().orEmpty()

    override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, s: String?, a: Array<out String>?) = 0
    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<out String>?) = 0

    private companion object {
        const val SYSTEMUI = "com.android.systemui"
        const val LAUNCHER = "com.zte.mifavor.launcher"
        /** Icon sets are drawn by the launcher and, for app lists and notifications, by System UI and Settings. */
        val ICON_READERS = setOf(LAUNCHER, SYSTEMUI, "com.android.settings")
        val ID = Regex("[A-Za-z0-9_-]{1,64}")
        val FILE = Regex("index\\.json|[0-9]{1,6}(\\.fg)?\\.png")
    }
}
