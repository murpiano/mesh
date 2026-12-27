package com.mesh.ui

import android.app.AlertDialog
import android.app.Dialog
import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.MimeTypeMap
import android.widget.ArrayAdapter
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.lifecycleScope
import com.mesh.R
import com.mesh.core.AndroidDownloads
import com.mesh.core.DownloadsTree
import com.mesh.core.DocumentTreeStore
import com.mesh.core.ExplorerBackend
import com.mesh.core.ExplorerEntry
import com.mesh.core.ExplorerEndpoint
import com.mesh.core.ExplorerFiles
import com.mesh.core.SharedFolder
import com.mesh.core.ExplorerStorage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** TV-only directory navigation. Opening a file grants a viewer read access to that file only. */
class TvFolderDialog : DialogFragment() {
    companion object {
        fun open(manager: FragmentManager, deviceName: String, peerUuid: String? = null) {
            if (manager.findFragmentByTag("tv-folder") != null) return
            TvFolderDialog().apply { arguments = Bundle().apply { putString("device", deviceName); putString("peer", peerUuid) } }
                .show(manager, "tv-folder")
        }
    }

    private lateinit var tree: DownloadsTree
    private lateinit var access: AndroidDownloads
    private lateinit var backend: ExplorerBackend
    private lateinit var endpoint: ExplorerEndpoint
    private lateinit var root: String
    private lateinit var directory: String
    private lateinit var list: ListView
    private var entries = emptyList<ExplorerEntry>()
    private var load: Job? = null
    private var polling: Job? = null
    private var displayed = emptyList<String>()

    override fun onCreateDialog(state: Bundle?): Dialog {
        access = AndroidDownloads(requireContext())
        tree = DownloadsTree(access, SharedFolder.folderName(requireArguments().getString("device")!!))
        root = "/${tree.folderName}"
        backend = requireNotNull(ExplorerStorage.folder(requireContext(), requireArguments().getString("device")!!)).store()
        endpoint = ExplorerEndpoint { backend.execute(it) }
        directory = state?.getString("directory")?.takeIf { it == root || it.startsWith("$root/") } ?: root
        val themed = android.view.ContextThemeWrapper(requireContext(), R.style.DarkAlertDialog)
        list = ListView(themed).apply {
            setSelector(R.drawable.popup_item_background)
            setOnItemClickListener { _, _, position, _ ->
                val file = entries.getOrNull(position) ?: return@setOnItemClickListener
                if (file.directory) { directory = file.path; refresh() } else openFile(file)
            }
        }
        val dialog = AlertDialog.Builder(themed)
            .setTitle(tree.location.trimEnd('/'))
            .setView(list)
            .setNegativeButton(R.string.close, null)
            .setNeutralButton(R.string.tv_folder_up, null)
            .setPositiveButton(R.string.tv_folder_refresh, null)
            .create()
        dialog.setOnShowListener {
            DarkPopup.colorDialogButtons(dialog, "Refresh", "Close")
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setTextColor(themed.getColor(R.color.text_muted))
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { up() }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { refresh() }
            refresh()
        }
        dialog.setOnKeyListener { _, key, event ->
            if (key == KeyEvent.KEYCODE_BACK && directory != root) {
                if (event.action == KeyEvent.ACTION_UP) up()
                true
            } else false
        }
        return dialog
    }

    override fun onStart() {
        super.onStart()
        dialog?.window?.setLayout((resources.displayMetrics.widthPixels * .85).toInt(),
            (resources.displayMetrics.heightPixels * .8).toInt())
        polling?.cancel()
        polling = lifecycleScope.launch {
            while (isActive) { delay(2_000); if (load?.isActive != true) refresh(background = true) }
        }
    }

    private fun up() {
        if (directory != root) { directory = directory.substringBeforeLast('/'); refresh() }
    }

    private fun refresh(background: Boolean = false) {
        load?.cancel()
        val target = directory
        val alert = dialog as? AlertDialog ?: return
        alert.getButton(AlertDialog.BUTTON_NEUTRAL).isEnabled = target != root
        if (!background) {
            entries = emptyList()
            showRows(listOf(getString(R.string.tv_folder_loading)))
        }
        alert.setTitle("Download/Mesh$target")
        load = lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { ExplorerFiles.list(endpoint, target).entries } }
            if (directory != target) return@launch
            val selected = list.selectedItemPosition
            entries = result.getOrDefault(emptyList())
            val syncError = arguments?.getString("peer")?.let { (activity as? MainActivity)?.folderSyncError(it) }
            val labels = when {
                result.isFailure -> listOf(getString(R.string.folder_sync_failed, result.exceptionOrNull()?.message.orEmpty()))
                entries.isEmpty() && syncError != null -> listOf(getString(R.string.folder_sync_failed, syncError))
                entries.isEmpty() -> listOf(getString(R.string.tv_folder_empty))
                else -> entries.map { if (it.directory) "${it.name}/" else it.name }
            }
            if (labels != displayed) {
                showRows(labels)
                if (background && selected >= 0) list.setSelection(selected.coerceAtMost(labels.lastIndex))
            }
            if (!background) list.requestFocus()
        }
    }

    private fun showRows(labels: List<String>) {
        displayed = labels
        list.adapter = object : ArrayAdapter<String>(list.context, android.R.layout.simple_list_item_1, labels) {
            override fun isEnabled(position: Int) = entries.isNotEmpty()
            override fun areAllItemsEnabled() = entries.isNotEmpty()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
                (super.getView(position, convertView, parent) as TextView).apply {
                    setTextColor(context.getColor(R.color.text_primary))
                    textSize = 15f
                    minHeight = (48 * resources.displayMetrics.density).toInt()
                }
        }
    }

    private fun openFile(file: ExplorerEntry) {
        try {
            // Version is opaque outside the storage adapter; resolve the file by its path.
            var doc = tree.stat(tree.rootId)
            for (part in com.mesh.core.TreeStorePath.parts(root, file.path))
                doc = tree.children(doc.id).single { it.name == part }
            val uri = access.uri(tree.fileId(doc.id))
            val type = MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.name.substringAfterLast('.', "").lowercase())
                ?: "application/octet-stream"
            startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, type)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (_: Exception) {
            Toast.makeText(requireContext(), R.string.tv_file_viewer_missing, Toast.LENGTH_LONG).show()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("directory", directory)
        super.onSaveInstanceState(outState)
    }

    override fun onStop() { polling?.cancel(); load?.cancel(); super.onStop() }
    override fun onDestroyView() { polling?.cancel(); load?.cancel(); if (::backend.isInitialized) backend.close(); super.onDestroyView() }
}
