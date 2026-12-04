package minimap.android

import android.app.Activity
import android.content.Intent
import android.net.Uri
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Menu → Advanced → Maps: the list of the map files, a page for each (what it holds, and
 * deleting it), and the import of .mmap files picked with the system's file chooser, with its
 * pages (replace?, importing, the report). The files are the MapStore's; they are copied on a
 * thread of their own, and checked and opened on the driver thread.
 */
class MapsPage(private val act: Activity, private val card: MenuCard, private val store: MapStore,
               private val screen: Screen, private val back: () -> Unit) {
    private val io = Executors.newSingleThreadExecutor()
    private val maps get() = MapStore.opened ?: emptyList()

    fun show(): Unit = card.page(String.format(Locale.US, act.getString(R.string.maps_title), maps.size), back) {
        if (maps.isEmpty()) note(act.getString(R.string.maps_none))
        for (i in maps) opens(i.file.name, details(i)) { mapPage(i) }
        action(act.getString(R.string.maps_import)) { pickFiles() }
    }

    private fun details(i: MapStore.Info): String {
        val mb = String.format(Locale.US, act.getString(R.string.map_size_mb), i.file.length() / 1e6)
        return if (i.ok) "${i.region} · $mb · ${i.features}" else "$mb · ${i.error}"
    }

    /** one map: what it is, and the line that deletes it */
    private fun mapPage(i: MapStore.Info): Unit = card.page(i.file.name, { show() }) {
        note(details(i))
        action(act.getString(R.string.map_delete), warn = true) { delete(i.file) }
    }

    private fun delete(f: File) {
        Driver.call({ Pair(store.delete(f), AppState.read()) }) { (infos, s) ->
            MapStore.opened = infos
            screen.applyState(s)
            screen.redrawMap()
            screen.notice(act.getString(R.string.map_deleted, f.name))
            if (card.isOpen) show()
        }
    }

    @Suppress("DEPRECATION")
    private fun pickFiles() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
        act.startActivityForResult(i, REQ_IMPORT)
    }

    /** the activity's onActivityResult: the files picked for import */
    fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode != REQ_IMPORT || resultCode != Activity.RESULT_OK || data == null) return
        val uris = ArrayList<Uri>()
        data.clipData?.let { c -> for (k in 0 until c.itemCount) uris.add(c.getItemAt(k).uri) }
        if (uris.isEmpty()) data.data?.let { uris.add(it) }
        val named = uris.map { it to store.displayName(it) }
        val wrong = named.filter { !it.second.endsWith(".mmap", true) }
        val ok = named.filter { it.second.endsWith(".mmap", true) }
            .map { it.first to it.second.substringBeforeLast('.') + ".mmap" }
        if (wrong.isNotEmpty()) screen.notice(act.getString(R.string.import_not_mmap, wrong.joinToString { it.second }))
        if (ok.isEmpty()) return
        val existing = ok.filter { File(store.dir, it.second).exists() }
        if (existing.isEmpty()) importFiles(ok)
        else card.page(act.getString(R.string.import_replace_title), { show() }) {
            note(existing.joinToString("\n") { it.second })
            action(act.getString(R.string.import_replace), warn = true) { importFiles(ok) }
        }
    }

    private fun importFiles(files: List<Pair<Uri, String>>) {
        card.busy(act.getString(R.string.import_running), files.joinToString("\n") { it.second })
        val hadMaps = maps.any { it.ok }
        io.execute {
            val copied = ArrayList<Pair<File, String>>()
            val failed = ArrayList<String>()
            files.forEachIndexed { k, (uri, name) ->
                try { copied.add(store.copyIn(uri, k) to name) } catch (e: Exception) { failed.add("$name: ${e.message}") }
            }
            Driver.call({
                val (report, infos) = store.install(copied)
                val c = DoubleArray(2)
                Triple(failed + report, infos, if (Native.nDataCentre(c)) c else null)
            }) { (report, infos, centre) ->
                MapStore.opened = infos
                if (!hadMaps && centre != null) screen.showMapAt(centre[0], centre[1]) else screen.redrawMap()
                card.page(act.getString(R.string.import_title), { show() }) { note(report.joinToString("\n")) }
            }
        }
    }

    /** the activity ends */
    fun close() {
        io.shutdown()
    }

    private companion object {
        const val REQ_IMPORT = 2
    }
}
