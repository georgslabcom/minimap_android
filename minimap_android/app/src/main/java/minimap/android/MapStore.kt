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
 *
 * A copy is made in files/maps/tmp under a name of its own, so that two imports never write
 * one file; a copy that fails or is given up is deleted, and what a process that ended left
 * there goes at the next start (clearLeftovers).
 */
class MapStore(private val ctx: Context) {
    val dir = File(ctx.filesDir, "maps").apply { mkdirs() }
    private val tmpDir = File(dir, "tmp")

    data class Info(val file: File, val ok: Boolean, val region: String, val features: String, val error: String)

    fun files(): List<File> =
        (dir.listFiles { f -> f.isFile && f.name.endsWith(".mmap") } ?: emptyArray()).sortedBy { it.name }

    private fun parse(f: File, r: String): Info {
        val p = r.split(Native.SEP)
        return if (p[0] == "ok") Info(f, true, p.getOrElse(1) { "" }, p.getOrElse(2) { "" }, "")
        else Info(f, false, "", "", p.getOrElse(1) { r })
    }

    /** driver thread: close all maps and open every file again */
    fun openAll(): List<Info> {
        Native.nCloseMaps()
        return files().map { parse(it, Native.nOpenMap(it.path.toByteArray())) }
    }

    /** the files as they lie there, none of them opened: the maps are held back */
    fun unopened(): List<Info> = files().map { Info(it, false, "", "", ctx.getString(R.string.map_not_opened)) }

    /** at the start of the process, before any import: copies that an ended process left */
    fun clearLeftovers() {
        tmpDir.listFiles()?.forEach { it.delete() }
        dir.listFiles { f -> f.isFile && f.name.startsWith(".import-") }?.forEach { it.delete() }   // of earlier versions
    }

    /** the name of a picked file as its provider gives it; the provider is another app, and
     *  one that fails must not end this one */
    fun displayName(uri: Uri): String {
        try {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val s = c.getString(0)
                    if (!s.isNullOrBlank()) return File(s).name
                }
            }
        } catch (e: Exception) {
            // the name from the address, below
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "map.mmap"
    }

    /** Any thread but the main one: copy a picked file to a temporary file of its own. A file
     *  larger than a map can be, a copy that fails or one that is given up (givenUp is asked
     *  with every piece) leaves nothing behind and throws; the message is for the user. */
    fun copyIn(uri: Uri, givenUp: () -> Boolean): File {
        tmpDir.mkdirs()
        val tmp = File.createTempFile("import-", ".tmp", tmpDir)
        try {
            ctx.contentResolver.openInputStream(uri).use { input ->
                requireNotNull(input) { ctx.getString(R.string.import_cannot_open) }
                tmp.outputStream().use { out ->
                    val buf = ByteArray(1 shl 16)
                    var total = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        total += n
                        require(total <= MAX_MAP_BYTES) { ctx.getString(R.string.import_too_large) }
                        if (givenUp()) throw InterruptedException()
                        out.write(buf, 0, n)
                    }
                }
            }
            return tmp
        } catch (e: Throwable) {
            tmp.delete()
            throw e
        }
    }

    /**
     * driver thread: check the copied files and put the good ones in place (replacing files
     * of the same name), then open all maps again. Returns one line per file.
     */
    fun install(items: List<Pair<File, String>>): Pair<List<String>, List<Info>> {
        val report = ArrayList<String>()
        val good = ArrayList<Pair<File, String>>()
        for ((tmp, name) in items) {
            val r = Native.nCheckFile(tmp.path.toByteArray()).split(Native.SEP)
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
        return report to files().map { parse(it, Native.nOpenMap(it.path.toByteArray())) }
    }

    /** driver thread; maps that are held back stay closed */
    fun delete(f: File): List<Info> {
        Native.nCloseMaps()
        f.delete()
        return if (heldBack) unopened() else files().map { parse(it, Native.nOpenMap(it.path.toByteArray())) }
    }

    companion object {
        /** the largest file the map format and the driver take: sizes and places in it are
         *  32-bit numbers (map_file in app_core.c refuses a longer one) */
        const val MAX_MAP_BYTES = 0xFFFFFFFFL

        /** main thread: the maps as the native part has them open; null = not opened yet in
         *  this process. An activity built again finds them here. */
        var opened: List<Info>? = null

        /** The last start did not finish, so this one did not open the maps: 'opened' lists
         *  the files, the Maps page offers to delete one or to open them after all. */
        @Volatile var heldBack = false
    }
}
