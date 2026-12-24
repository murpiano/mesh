package com.mesh.ui

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.content.ComponentName
import android.content.ActivityNotFoundException
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.FileObserver
import android.os.StrictMode
import android.provider.DocumentsContract
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import android.webkit.MimeTypeMap
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.Fragment
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import com.mesh.R
import com.mesh.core.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** The same public Mesh folder visible in the phone's normal file manager. */
class ExplorerFragment : Fragment(R.layout.fragment_explorer) {
    companion object {
        fun newInstance(uuid: String) = ExplorerFragment().apply {
            arguments = Bundle().apply { putString("peerUuid", uuid) }
        }
    }
    private var root: File? = null
    private var folder = ""
    private var store: ExplorerStore? = null
    private var endpoint: ExplorerEndpoint? = null
    private var entries = emptyList<ExplorerEntry>()
    private var watcher: FileObserver? = null
    private var watchedPath = ""
    private var pendingRefresh = false
    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { refresh() }

    override fun onViewCreated(view: View, state: Bundle?) {
        super.onViewCreated(view, state)
        folder = state?.getString("folder").orEmpty()
        val peerUuid = requireArguments().getString("peerUuid").orEmpty()
        view.findViewById<TextView>(R.id.localFolderName).apply {
            text = "../" + SharedFolder.folderName((requireActivity() as MainActivity).deviceName)
            setOnClickListener { openLocalFolder() }
        }
        val shareButton = view.findViewById<Switch>(R.id.shareFolderButton)
        fun updateShareButton() {
            shareButton.isChecked = (requireActivity() as MainActivity).sharingEnabled(peerUuid)
        }
        updateShareButton()
        shareButton.setOnClickListener {
            try {
                val host = requireActivity() as MainActivity
                host.setSharing(peerUuid, shareButton.isChecked)
            } catch (e: Exception) {
                updateShareButton()
                Toast.makeText(requireContext(), e.message ?: "Cannot change sharing", Toast.LENGTH_SHORT).show()
            }
        }
        view.findViewById<Button>(R.id.explorerPermission).setOnClickListener {
            if (Build.VERSION.SDK_INT >= 30)
                startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:${requireContext().packageName}")))
            else permissions.launch(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE))
        }
        val list = view.findViewById<ListView>(R.id.explorerList)
        list.setOnItemClickListener { _, _, position, _ ->
            if (hasParent() && position == 0) {
                folder = File(folder).parent ?: root?.path.orEmpty(); refresh()
            } else {
                val entry = entries[position - if (hasParent()) 1 else 0]
                if (entry.directory) { folder = entry.path; refresh() } else openFile(entry)
            }
        }
        list.setOnItemLongClickListener { _, _, position, _ ->
            if (hasParent() && position == 0) return@setOnItemLongClickListener true
            val entry = entries[position - if (hasParent()) 1 else 0]
            AlertDialog.Builder(requireContext(), R.style.DarkAlertDialog)
                .setTitle(entry.name).setItems(arrayOf("Rename", "Delete", "Delete all")) { _, choice ->
                    when (choice) {
                        0 -> rename(entry)
                        1 -> delete(entry)
                        else -> confirmDeleteAll()
                    }
                }.setNegativeButton("Close", null).show()
            true
        }
    }
    override fun onResume() { super.onResume(); refresh() }
    fun onDeviceNameChanged() {
        view?.findViewById<TextView>(R.id.localFolderName)?.text =
            "../" + SharedFolder.folderName((requireActivity() as MainActivity).deviceName)
        watcher?.stopWatching(); watcher = null; watchedPath = ""
        store?.close(); store = null; endpoint = null
        folder = ""
        refresh()
    }
    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("folder", folder); super.onSaveInstanceState(outState)
    }
    override fun onDestroyView() {
        watcher?.stopWatching(); watcher = null; watchedPath = ""
        store?.close(); store = null; endpoint = null
        super.onDestroyView()
    }
    private fun hasParent() = root?.let { folder != it.path && folder.startsWith(it.path + File.separator) } == true
    private fun openLocalFolder() {
        val localRoot = root ?: run {
            Toast.makeText(requireContext(), "Allow file access to open Shared.", Toast.LENGTH_SHORT).show()
            return
        }
        val selected = File(folder).takeIf {
            it.path == localRoot.path || it.path.startsWith(localRoot.path + File.separator)
        } ?: localRoot
        try {
            // Xiaomi's stock File Manager accepts the selected folder as a file URI.
            val ordinaryManager = Intent(Intent.ACTION_VIEW)
                .setDataAndType(Uri.fromFile(selected), "resource/folder")
                .setComponent(ComponentName("com.mi.android.globalFileexplorer",
                    "com.android.fileexplorer.FileExplorerTabActivity"))
            val previousPolicy = StrictMode.getVmPolicy()
            val opened = try {
                StrictMode.setVmPolicy(StrictMode.VmPolicy.Builder().build())
                try { startActivity(ordinaryManager); true }
                catch (_: ActivityNotFoundException) { false }
            } finally { StrictMode.setVmPolicy(previousPolicy) }
            if (!opened) {
                val relativePath = selected.path.removePrefix(localRoot.path)
                    .trimStart(File.separatorChar)
                val documentId = "primary:${localRoot.name}" +
                    (if (relativePath.isEmpty()) "" else "/$relativePath")
                val uri = DocumentsContract.buildDocumentUri(
                    "com.android.externalstorage.documents", documentId)
                startActivity(Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, DocumentsContract.Document.MIME_TYPE_DIR)
                    .setPackage("com.google.android.documentsui"))
            }
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(requireContext(), "Нет проводника для открытия папки", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(requireContext(), e.message ?: "Не удалось открыть папку", Toast.LENGTH_SHORT).show()
        }
    }
    private fun openFile(entry: ExplorerEntry) {
        try {
            val uri = FileProvider.getUriForFile(requireContext(), "${requireContext().packageName}.files", File(entry.path))
            val extension = entry.name.substringAfterLast('.', "").lowercase()
            val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: "*/*"
            val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            startActivity(if (mime == "*/*") Intent.createChooser(intent, "Open with") else intent)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(requireContext(), "Нет приложения для открытия файла", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(requireContext(), e.message ?: "Не удалось открыть файл", Toast.LENGTH_SHORT).show()
        }
    }
    private fun refresh() {
        val view = view ?: return
        val allowed = ExplorerStorage.permitted(requireContext())
        view.findViewById<Button>(R.id.explorerPermission).visibility = if (allowed) View.GONE else View.VISIBLE
        if (!allowed) { entries = emptyList(); showEntries("Allow file access to open Shared."); return }
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val shared = withContext(Dispatchers.IO) { SharedFolder.openVisible(Environment.getExternalStorageDirectory(), (requireActivity() as MainActivity).deviceName) }
                root = shared
                if (folder != shared.path && !folder.startsWith(shared.path + File.separator)) folder = shared.path
                if (endpoint == null) {
                    val app = requireContext().applicationContext
                    val local = ExplorerStore(listOf(shared)) { ExplorerStorage.permitted(app) }
                    store = local; endpoint = ExplorerEndpoint { local.execute(it) }
                }
                val result = ExplorerFiles.list(endpoint!!, folder)
                folder = result.path; entries = result.entries
                watchFolder(folder)
                showEntries(if (entries.isEmpty()) "Folder is empty." else "")
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { entries = emptyList(); showEntries(e.message ?: "Cannot open Shared.") }
        }
    }
    @Suppress("DEPRECATION")
    private fun watchFolder(path: String) {
        if (watchedPath == path) return
        watcher?.stopWatching()
        watchedPath = path
        watcher = object : FileObserver(path, FileObserver.CREATE or FileObserver.DELETE or
            FileObserver.MOVED_FROM or FileObserver.MOVED_TO or FileObserver.CLOSE_WRITE or FileObserver.ATTRIB) {
            override fun onEvent(event: Int, filename: String?) {
                val target = view ?: return
                target.post {
                    if (pendingRefresh) return@post
                    pendingRefresh = true
                    target.postDelayed({ pendingRefresh = false; if (view === target) refresh() }, 250)
                }
            }
        }.also { it.startWatching() }
    }
    private fun showEntries(message: String) {
        val view = view ?: return
        view.findViewById<TextView>(R.id.explorerEmpty).apply {
            text = message; visibility = if (message.isEmpty()) View.GONE else View.VISIBLE
        }
        view.findViewById<ListView>(R.id.explorerList).adapter = object : BaseAdapter() {
            override fun getCount() = entries.size + if (hasParent()) 1 else 0
            override fun getItem(position: Int): Any = if (hasParent() && position == 0) ".." else entries[position - if (hasParent()) 1 else 0]
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, recycled: View?, parent: ViewGroup): View {
                val item = getItem(position)
                val row = recycled as? LinearLayout ?: LinearLayout(requireContext()).apply {
                    orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                    val pad = (16 * resources.displayMetrics.density).toInt()
                    val vertical = (8 * resources.displayMetrics.density).toInt()
                    setPadding(pad, vertical, pad, vertical)
                    addView(TextView(context).apply { textSize = 14f; setTextColor(context.getColor(R.color.text_primary)); maxLines = 1 },
                        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    addView(TextView(context).apply { textSize = 12f; setTextColor(context.getColor(R.color.text_secondary)) },
                        LinearLayout.LayoutParams((120 * resources.displayMetrics.density).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT))
                }
                (row.getChildAt(0) as TextView).text = if (item == "..") "Back" else (item as ExplorerEntry).name
                (row.getChildAt(1) as TextView).text = if (item == "..") "" else
                    SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault()).format(Date((item as ExplorerEntry).modified))
                return row
            }
        }
    }
    private fun rename(entry: ExplorerEntry) {
        val input = EditText(requireContext()).apply { setText(entry.name); selectAll(); isSingleLine = true; textSize = 20f }
        val dialog = AlertDialog.Builder(requireContext(), R.style.DarkAlertDialog)
            .setTitle("Rename").setView(input).setPositiveButton("Save", null)
            .setNegativeButton("Cancel", null).create()
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val name = input.text.toString().trim()
            if (name.isBlank() || name == "." || name == ".." || name.any { it in "/\\\u0000" }) {
                input.error = "Enter a valid name."; return@setOnClickListener
            }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = false
            viewLifecycleOwner.lifecycleScope.launch {
                try {
                    endpoint!!.request(ExplorerPacket(op = ExplorerOp.RENAME, path = entry.path, target = name, version = entry.version))
                    dialog.dismiss(); refresh()
                } catch (e: Exception) {
                    input.error = e.message ?: "Rename failed."
                    dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = true
                }
            }
        }
    }
    private fun delete(entry: ExplorerEntry) {
        AlertDialog.Builder(requireContext(), R.style.DarkAlertDialog)
            .setTitle("Delete ${entry.name}?")
            .setMessage(if (entry.directory) "The folder and its contents will be deleted." else null)
            .setPositiveButton("Delete") { _, _ ->
                viewLifecycleOwner.lifecycleScope.launch {
                    try {
                        endpoint!!.request(ExplorerPacket(op = ExplorerOp.DELETE, path = entry.path,
                            size = if (entry.directory) 1 else 0, version = entry.version))
                        refresh()
                    } catch (e: Exception) {
                        Toast.makeText(requireContext(), e.message ?: "Delete failed.", Toast.LENGTH_LONG).show()
                        refresh()
                    }
                }
            }.setNegativeButton("Cancel", null).show()
    }

    private fun confirmDeleteAll() {
        val localRoot = root ?: return
        val localEndpoint = endpoint ?: return
        val targetFolder = folder.takeIf { it == localRoot.path || it.startsWith(localRoot.path + File.separator) } ?: return
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val items = ExplorerFiles.list(localEndpoint, targetFolder).entries
                if (items.isEmpty()) {
                    Toast.makeText(requireContext(), "Shared folder is already empty.", Toast.LENGTH_SHORT).show()
                    return@launch
                }
                AlertDialog.Builder(requireContext(), R.style.DarkAlertDialog)
                    .setTitle("Delete all?")
                    .setMessage("Delete ${items.size} ${if (items.size == 1) "item" else "items"} in ${File(targetFolder).name} and its contents? This cannot be undone.")
                    .setPositiveButton("Delete all") { _, _ ->
                        viewLifecycleOwner.lifecycleScope.launch {
                            var deleted = 0
                            try {
                                for (item in items) {
                                    localEndpoint.request(ExplorerPacket(op = ExplorerOp.DELETE, path = item.path,
                                        size = if (item.directory) 1 else 0, version = item.version))
                                    deleted++
                                }
                            } catch (e: CancellationException) { throw e }
                            catch (e: Exception) {
                                Toast.makeText(requireContext(), "Deleted $deleted of ${items.size} items. ${e.message ?: "Delete failed."}", Toast.LENGTH_LONG).show()
                            }
                            refresh()
                        }
                    }.setNegativeButton("Cancel", null).show()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                Toast.makeText(requireContext(), e.message ?: "Cannot open Shared.", Toast.LENGTH_LONG).show()
            }
        }
    }
}
