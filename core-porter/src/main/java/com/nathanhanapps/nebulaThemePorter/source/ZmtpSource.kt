package com.nathanhanapps.nebulaThemePorter.source

import android.content.Context
import android.net.Uri
import android.os.Environment
import com.nathanhanapps.nebulaThemePorter.R
import com.nathanhanapps.nebulaThemePorter.core.SourceIcon
import java.io.File
import java.util.zip.ZipFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * A Nubia theme (.zmtp). Launcher icons live in the nested `icons_cur.zip`, named by stem
 * (`<package>-<activity>`, dots as underscores, or package only) - see docs/NEBULA_THEME_FORMAT.md section 4.
 *
 * Fixed-shape themes ship one flat `<stem>.png`. Variable-shape themes ship `<stem>_back.png` + `<stem>_front.png`,
 * drawn as an adaptive icon (only the middle 2/3 of each layer shows); [layers] exposes those pairs so the
 * front can be used as the glyph.
 *
 * [icons] carry the stem as [SourceIcon.key]; there is no [SourceIcon.component] because a stem cannot be turned
 * back into a package name reliably.
 */
class ZmtpSource private constructor(
    private val temporaryFiles: List<File>,
    private val inner: ZipFile,
    override val fileName: String,
    override val suggestedLabel: String,
    override val icons: List<SourceIcon>,
    /** Stem to (back image id, front image id) for layered icons. */
    val layers: Map<String, Pair<String, String>>,
) : ThemeSource {
    override val kind = SourceKind.ZMTP
    override val author = ""
    override val description = ""
    override val extras = SourceExtras()

    override fun readBytes(imageId: String): ByteArray? {
        val entry = inner.getEntry(imageId) ?: return null
        return SourceFiles.read(inner, entry, SourceFiles.MAX_IMAGE_BYTES)
    }

    override fun close() {
        runCatching { inner.close() }
        temporaryFiles.forEach(File::delete)
    }

    companion object {
        const val ICONS_ENTRY = "overlays/com.zte.mifavor.launcher.resource/raw/icons_cur.zip"
        private val layer = Regex("^(.+)_(back|front)$")

        suspend fun open(context: Context, uri: Uri): ZmtpSource = withContext(Dispatchers.IO) {
            val name = SourceFiles.displayName(context, uri) ?: "theme.zmtp"
            val copy = SourceFiles.copyToCache(context, uri, "theme.zmtp")
            try {
                create(context, copy, name, deleteOuter = true)
            } catch (error: Throwable) {
                copy.delete()
                throw error
            }
        }

        suspend fun open(context: Context, file: File): ZmtpSource = withContext(Dispatchers.IO) {
            create(context, file, file.name, deleteOuter = false)
        }

        private fun create(context: Context, outerFile: File, name: String, deleteOuter: Boolean): ZmtpSource {
            val innerFile = SourceFiles.tempFile(context, "zmtp-icons.zip")
            val outer = try {
                SourceFiles.openZip(context, outerFile, context.getString(R.string.archive_nubia_theme))
            } catch (error: Throwable) {
                innerFile.delete()
                throw error
            }
            val inner = try {
                val entry = outer.getEntry(ICONS_ENTRY)
                    ?: throw IllegalArgumentException(context.getString(R.string.zmtp_no_icons, name))
                outer.getInputStream(entry).use { SourceFiles.copyLimited(context, it, innerFile, SourceFiles.MAX_INPUT_BYTES) }
                ZipFile(innerFile)
            } catch (error: Throwable) {
                innerFile.delete()
                throw error
            } finally {
                outer.close()
            }
            try {
                val flat = HashMap<String, String>()
                val backs = HashMap<String, String>()
                val fronts = HashMap<String, String>()
                for (entry in SourceFiles.fileNames(inner)) {
                    if (!entry.endsWith(".png", ignoreCase = true) || '/' in entry) continue
                    val stem = entry.dropLast(4)
                    if (stem.startsWith("theme_")) continue
                    val m = layer.matchEntire(stem)
                    when {
                        m == null -> if (!stem.endsWith("_square")) flat[stem] = entry
                        m.groupValues[2] == "back" -> backs[m.groupValues[1]] = entry
                        else -> fronts[m.groupValues[1]] = entry
                    }
                }
                val layers = fronts.keys.filter { it in backs }.associateWith { backs.getValue(it) to fronts.getValue(it) }
                // A layered stem's own flat PNG (theme-card "_square" style) is redundant; the layers win.
                val icons = (flat.filterKeys { it !in layers }.map { (stem, id) -> SourceIcon(id, stem) } +
                    layers.map { (stem, pair) -> SourceIcon(pair.second, stem) })
                require(icons.isNotEmpty()) { context.getString(R.string.zmtp_no_icons, name) }
                return ZmtpSource(
                    temporaryFiles = if (deleteOuter) listOf(outerFile, innerFile) else listOf(innerFile),
                    inner = inner,
                    fileName = name,
                    suggestedLabel = name.substringBeforeLast('.'),
                    icons = icons,
                    layers = layers,
                )
            } catch (error: Throwable) {
                runCatching { inner.close() }
                innerFile.delete()
                throw error
            }
        }
    }
}

/**
 * Nubia themes already on the device. The Themes app keeps its own downloads in private storage, but imported
 * and exported themes sit in shared storage; this lists every `.zmtp` in the folders it uses.
 * Needs all-files access.
 */
object NubiaThemes {
    data class Installed(val file: File, val label: String)

    private val roots = listOf("Theme", "Themes", "MyTheme", ".theme", "Download", "Documents", "nubia/theme", "zte/theme")

    fun list(): List<Installed> {
        val base = Environment.getExternalStorageDirectory()
        val seen = HashSet<String>()
        val out = ArrayList<Installed>()
        fun visit(dir: File, depth: Int) {
            val files = runCatching { dir.listFiles() }.getOrNull() ?: return
            for (f in files) {
                if (f.isDirectory) {
                    if (depth > 0 && !f.name.startsWith(".")) visit(f, depth - 1)
                } else if (f.name.endsWith(".zmtp", ignoreCase = true) && seen.add(f.canonicalPath)) {
                    out += Installed(f, f.name.substringBeforeLast('.'))
                }
            }
        }
        for (r in roots) visit(File(base, r), depth = 2)
        return out.sortedBy { it.label.lowercase() }
    }
}
