package minimap.android

import android.app.Activity
import android.content.Intent
import android.net.Uri
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Menu → Settings → Maps: the list of the map files, a page for each (what it holds, and
 * deleting it), and the import of .mmap files picked with the system's file chooser, with its
 * pages (replace?, importing, the report). The files are the MapStore's; they are copied on a
 * thread of their own (one per import: the bytes come from another app, which may never
 * deliver them, so "Cancel" on the page ends the waiting), and checked and opened on the
 * driver thread.
 */
class MapsPage(private val act: Activity, private val card: MenuCard, private val store: MapStore,
               private val screen: Screen, private val settings: Settings, private val back: () -> Unit) {
    private val maps get() = MapStore.opened ?: emptyList()

    fun show(): Unit = card.page(String.format(Locale.US, act.getString(R.string.maps_title), maps.size), back) {
        // held back after a start that did not finish: delete the map that did it, or open them
        if (MapStore.heldBack) {
            note(act.getString(R.string.maps_held_back))
            if (maps.isNotEmpty()) action(act.getString(R.string.maps_open)) { openHeldBack() }
        } else if (maps.isEmpty()) note(act.getString(R.string.maps_none))
        for (i in maps) opens(i.file.name, details(i)) { mapPage(i) }
        if (!MapStore.heldBack) action(act.getString(R.string.maps_import)) { pickFiles() }
    }

    /** The maps are opened after all. The start's marker is set again first: if that ends
     *  the app once more, the next start holds them back again. */
    private fun openHeldBack() {
        settings.starting = true
        Driver.call({ Pair(store.openAll(), AppState.read()) }) { (infos, s) ->
            // only now: a frame that was on its way before the maps were open clears no marker
            MapStore.heldBack = false
            MapStore.opened = infos
            screen.applyState(s)
            screen.redrawMap()                      // its frame clears the marker
            if (card.isOpen) show()
        }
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
            // the last map that was held back is gone: nothing is held back any more
            if (MapStore.heldBack && infos.isEmpty()) { MapStore.heldBack = false; settings.starting = false }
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
        val givenUp = AtomicBoolean(false)
        card.busy(act.getString(R.string.import_running), files.joinToString("\n") { it.second },
            act.getString(R.string.import_cancel)) {
            // the copy sees it at its next piece and deletes what it has; the page is free at once
            givenUp.set(true)
            screen.notice(act.getString(R.string.import_cancelled))
            show()
        }
        val hadMaps = maps.any { it.ok }
        thread(name = "minimap-import", isDaemon = true) {
            val copied = ArrayList<Pair<File, String>>()
            val failed = ArrayList<String>()
            for ((uri, name) in files) {
                if (givenUp.get()) break
                try { copied.add(store.copyIn(uri) { givenUp.get() } to name) }
                catch (e: InterruptedException) { break }
                catch (e: Exception) { failed.add("$name: ${e.message ?: e.javaClass.simpleName}") }
            }
            if (givenUp.get()) {
                copied.forEach { it.first.delete() }
                return@thread
            }
            Driver.call({
                val (report, infos) = store.install(copied)
                val c = DoubleArray(2)
                Triple(failed + report, infos, if (!hadMaps && Native.nDataCentre(c)) c else null)
            }, failed = { t ->
                copied.forEach { it.first.delete() }
                card.page(act.getString(R.string.import_title), { show() }) {
                    note(act.getString(R.string.driver_failed, t.javaClass.simpleName))
                }
            }) { (report, infos, centre) ->
                MapStore.opened = infos
                if (!hadMaps && centre != null) screen.showMapAt(centre[0], centre[1]) else screen.redrawMap()
                // (a page that was left with "Cancel" just before the copy ended stays as it is)
                if (!givenUp.get()) card.page(act.getString(R.string.import_title), { show() }) { note(report.joinToString("\n")) }
            }
        }
    }

    private companion object {
        const val REQ_IMPORT = 2
    }
}
