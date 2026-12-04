package minimap.android

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File

/**
 * The map files of the app: *.mmap in the app's own storage (files/maps). Imported files are
 * copied in, checked by the driver (header and CRC) and only then put in place of a file of
 * the same name. The driver has its files memory-mapped, so they are closed before one is
 * replaced or deleted.
 */
class MapStore(private val ctx: Context) {
    val dir = File(ctx.filesDir, "maps").apply { mkdirs() }

    data class Info(val file: File, val ok: Boolean, val region: String, val features: String, val error: String)

    fun files(): List<File> =
        (dir.listFiles { f -> f.isFile && f.name.endsWith(".mmap") } ?: emptyArray()).sortedBy { it.name }

    private fun parse(f: File, r: String): Info {
        val p = r.split('|')
        return if (p[0] == "ok") Info(f, true, p.getOrElse(1) { "" }, p.getOrElse(2) { "" }, "")
        else Info(f, false, "", "", p.getOrElse(1) { r })
    }

    /** driver thread: close all maps and open every file again */
    fun openAll(): List<Info> {
        Native.nCloseMaps()
        return files().map { parse(it, Native.nOpenMap(it.path)) }
    }

    fun displayName(uri: Uri): String {
        ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val s = c.getString(0)
                if (!s.isNullOrBlank()) return File(s).name
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "map.mmap"
    }

    /** any thread but the main one: copy a picked file to a temporary file in the maps folder */
    fun copyIn(uri: Uri, index: Int): File {
        val tmp = File(dir, ".import-$index.tmp")
        ctx.contentResolver.openInputStream(uri).use { input ->
            requireNotNull(input) { ctx.getString(R.string.import_cannot_open) }
            tmp.outputStream().use { input.copyTo(it, 1 shl 16) }
        }
        return tmp
    }

    /**
     * driver thread: check the copied files and put the good ones in place (replacing files
     * of the same name), then open all maps again. Returns one line per file.
     */
    fun install(items: List<Pair<File, String>>): Pair<List<String>, List<Info>> {
        val report = ArrayList<String>()
        val good = ArrayList<Pair<File, String>>()
        for ((tmp, name) in items) {
            val r = Native.nCheckFile(tmp.path).split('|')
            if (r[0] == "ok") good.add(tmp to name)
            else {
                report.add(ctx.getString(R.string.import_not_imported, name,
                    r.getOrElse(1) { ctx.getString(R.string.import_error) }))
                tmp.delete()
            }
        }
        Native.nCloseMaps()
        for ((tmp, name) in good) {
            val dest = File(dir, name)
            val replaced = dest.exists()
            if (tmp.renameTo(dest))
                report.add(ctx.getString(if (replaced) R.string.import_replaced else R.string.import_imported, name))
            else { report.add(ctx.getString(R.string.import_not_stored, name)); tmp.delete() }
        }
        return report to files().map { parse(it, Native.nOpenMap(it.path)) }
    }

    /** driver thread */
    fun delete(f: File): List<Info> {
        Native.nCloseMaps()
        f.delete()
        return files().map { parse(it, Native.nOpenMap(it.path)) }
    }

    companion object {
        /** main thread: the maps as the native part has them open; null = not opened yet in
         *  this process. An activity built again finds them here. */
        var opened: List<Info>? = null
    }
}
