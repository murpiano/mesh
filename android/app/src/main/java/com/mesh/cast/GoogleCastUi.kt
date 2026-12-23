package com.mesh.cast

import android.app.AlertDialog
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.cast.framework.CastSession
import com.mesh.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.DatagramSocket

/** Native UI + document picker. Cast SDK owns the TV session; the local server exposes only
 * the file explicitly picked by the user, and is closed on replacement, stop or disconnect. */
class GoogleCastUi(private val activity: AppCompatActivity, private val changed: () -> Unit) : AutoCloseable {
    private var server: CastMediaServer? = null
    private var pickerSession: CastSession? = null
    private var dialog: AlertDialog? = null
    private var generation = 0
    private var closed = false
    var fileStatus: String = ""
        private set
    val hasActiveMedia: Boolean get() = server != null
    val controller = GoogleCastController(activity, changed, { showControls() }, { clearMedia() })
    private val picker = activity.registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val expected = pickerSession; pickerSession = null
        if (uri != null && expected != null) share(uri, expected)
    }

    fun open(routeId: String) {
        fileStatus = ""
        if (controller.selectedRouteId == routeId) showControls() else controller.connect(routeId)
    }

    private fun showControls() {
        if (closed || activity.isFinishing || activity.isDestroyed) return
        val active = controller.session ?: return
        dialog?.dismiss()
        val actions = arrayOf("Choose photo or video", "Pause / resume", "Stop playback", "Disconnect")
        dialog = AlertDialog.Builder(activity, R.style.DarkAlertDialog)
            .setTitle("${active.castDevice?.friendlyName ?: "TV"} (Google Cast)")
            .setItems(actions) { _, which ->
                if (controller.session !== active) return@setItems
                when (which) {
                    0 -> { pickerSession = active; picker.launch(arrayOf("image/*", "video/*")) }
                    1 -> controller.pauseOrPlay()
                    2 -> controller.stopPlayback()
                    3 -> controller.disconnect()
                }
            }.setNegativeButton("Close", null).show()
    }

    private fun share(uri: Uri, expected: CastSession) {
        if (closed || controller.session !== expected) return
        clearMedia()
        val request = generation
        fileStatus = "Preparing selected media…"; changed()
        activity.lifecycleScope.launch {
            var prepared: CastMediaServer? = null
            try {
                val receiver = expected.castDevice?.ipAddress ?: throw IOException("The TV address is unavailable. Reconnect it.")
                val info = withContext(Dispatchers.IO) {
                    val resolver = activity.contentResolver
                    val mime = resolver.getType(uri) ?: throw IOException("Cannot determine the media type.")
                    if (!mime.startsWith("image/") && !mime.startsWith("video/")) throw IOException("Choose a photo or video.")
                    var name = "Shared media"
                    var size = -1L
                    resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                        if (cursor.moveToFirst()) {
                            val nameColumn = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                            val sizeColumn = cursor.getColumnIndex(OpenableColumns.SIZE)
                            if (nameColumn >= 0) name = cursor.getString(nameColumn) ?: name
                            if (sizeColumn >= 0 && !cursor.isNull(sizeColumn)) size = cursor.getLong(sizeColumn)
                        }
                    }
                    if (size < 0) size = resolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1
                    if (size <= 0) throw IOException("Choose a non-empty local file. Download cloud files first.")
                    val local = DatagramSocket().use { socket -> socket.connect(receiver, 8009); socket.localAddress }
                    if (local.isAnyLocalAddress || local.isLoopbackAddress) throw IOException("No local route to the TV.")
                    prepared = CastMediaServer(local, receiver, size, mime) {
                        resolver.openInputStream(uri) ?: throw IOException("The selected file is no longer available.")
                    }
                    Triple(name, mime, prepared!!)
                }
                if (closed || request != generation || controller.session !== expected) { prepared?.close(); return@launch }
                server = info.third
                info.third.start()
                fileStatus = ""; changed()
                controller.load(info.third.url, info.second, info.first) {
                    if (request == generation) clearMedia()
                }
            } catch (e: CancellationException) {
                prepared?.close(); throw e
            } catch (e: Exception) {
                prepared?.close()
                if (!closed && request == generation) {
                    fileStatus = "Cannot share media: ${e.message ?: "try another local file"}"
                    changed()
                }
            }
        }
    }

    private fun clearMedia() {
        generation++
        server?.close(); server = null
        fileStatus = ""
    }

    override fun close() {
        closed = true; dialog?.dismiss(); dialog = null
        controller.close(); clearMedia()
    }
}
