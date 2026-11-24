package com.mesh.ui

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.mesh.R
import com.mesh.core.*
import kotlinx.coroutines.*
import java.io.*
import java.util.Locale

class ExplorerFragment : Fragment(R.layout.fragment_explorer) {
    companion object {
        fun newInstance(uuid: String) = ExplorerFragment().apply { arguments = Bundle().apply { putString("peerUuid", uuid) } }
    }
    private val main get() = requireActivity() as MainActivity
    private val uuid get() = requireArguments().getString("peerUuid")!!
    private var local = false
    private var localPath = ""
    private var remotePath = ""
    private var folder: String get() = if (local) localPath else remotePath
        set(value) { if (local) localPath = value else remotePath = value }
    private var parent = ""
    private var entries = emptyList<ExplorerEntry>()
    private val selected = linkedSetOf<String>()
    private var clipboard = emptyList<ExplorerEntry>()
    private var clipboardSource: ExplorerEndpoint? = null
    private var cut = false
    private var job: Job? = null
    private var dialog: AlertDialog? = null
    private var lastProgress = 0L
    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { refreshPermission(); refresh() }
    private val uploads = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) runOperation { upload(uris) }
    }
    private fun <T : View> find(id: Int): T = requireView().findViewById(id)
    private fun endpoint(): ExplorerEndpoint = if (local) main.localExplorer else {
        if (!main.supportsExplorer(uuid)) throw IOException("Update Mesh on the connected device to browse files.")
        main.remoteExplorer(uuid) ?: throw IOException("Connect to this device first, then Refresh.")
    }
    override fun onViewCreated(view: View, state: Bundle?) {
        super.onViewCreated(view, state)
        localPath = state?.getString("localPath") ?: ""; remotePath = state?.getString("remotePath") ?: ""
        local = state?.getBoolean("local") ?: false
        find<RadioGroup>(R.id.explorerSources).check(if (local) R.id.explorerLocal else R.id.explorerRemote)
        find<RadioGroup>(R.id.explorerSources).setOnCheckedChangeListener { _, id -> local = id == R.id.explorerLocal; refresh() }
        find<Button>(R.id.explorerPermission).setOnClickListener {
            if (Build.VERSION.SDK_INT >= 30) startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${requireContext().packageName}")))
            else permissions.launch(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE))
        }
        find<Button>(R.id.explorerUp).setOnClickListener { runOperation { load(parent) } }
        find<Button>(R.id.explorerRefresh).setOnClickListener { refresh() }
        find<EditText>(R.id.explorerPath).setOnEditorActionListener { text, action, _ ->
            if (action == EditorInfo.IME_ACTION_GO) { runOperation { load(text.text.toString().trim()) }; true } else false
        }
        find<Button>(R.id.explorerCancel).setOnClickListener { job?.cancel() }
        find<Button>(R.id.explorerMore).setOnClickListener(::menu)
        find<ListView>(R.id.explorerList).setOnItemClickListener { _, _, position, _ ->
            val entry = entries[position]
            if (entry.directory) runOperation { load(entry.path) } else runOperation { edit(entry) }
        }
        find<ListView>(R.id.explorerList).setOnItemLongClickListener { _, _, position, _ ->
            val entry = entries[position]; if (!selected.add(entry.path)) selected.remove(entry.path)
            renderEntries(); true
        }
    }
    override fun onResume() { super.onResume(); refreshPermission(); refresh() }
    override fun onSaveInstanceState(outState: Bundle) { outState.putString("localPath", localPath); outState.putString("remotePath", remotePath); outState.putBoolean("local", local); super.onSaveInstanceState(outState) }
    override fun onDestroyView() { dialog?.dismiss(); dialog = null; job?.cancel(); super.onDestroyView() }
    private fun refreshPermission() { view?.findViewById<Button>(R.id.explorerPermission)?.visibility = if (ExplorerStorage.permitted(requireContext())) View.GONE else View.VISIBLE }
    private fun refresh() { if (view != null) runOperation { load(folder) } }
    private fun status(text: String) { view?.post { view?.findViewById<TextView>(R.id.explorerStatus)?.text = text } }
    private fun runOperation(action: suspend () -> Unit) {
        if (job?.isActive == true || view == null) return
        job = viewLifecycleOwner.lifecycleScope.launch {
            busy(true); status("Working...")
            try { withContext(Dispatchers.IO) { action() } }
            catch (_: CancellationException) { status("Stopped. Completed items are kept; Refresh to check the last operation.") }
            catch (e: Exception) { view?.findViewById<EditText>(R.id.explorerPath)?.setText(folder); status(e.message ?: "File operation failed.") }
            finally { if (view != null) busy(false) }
        }
    }
    private fun busy(value: Boolean) {
        find<ProgressBar>(R.id.explorerProgress).visibility = if (value) View.VISIBLE else View.GONE
        find<Button>(R.id.explorerCancel).visibility = if (value) View.VISIBLE else View.GONE
        find<ListView>(R.id.explorerList).isEnabled = !value
        find<RadioButton>(R.id.explorerLocal).isEnabled = !value; find<RadioButton>(R.id.explorerRemote).isEnabled = !value
        find<Button>(R.id.explorerMore).isEnabled = !value
        if (!value && find<TextView>(R.id.explorerStatus).text == "Working...") status("Ready.")
    }
    private suspend fun load(path: String) {
        val listing = ExplorerFiles.list(endpoint(), path)
        withContext(Dispatchers.Main) {
            folder = listing.path; parent = listing.parent; entries = listing.entries; selected.clear()
            find<EditText>(R.id.explorerPath).setText(folder); find<Button>(R.id.explorerUp).isEnabled = folder.isNotEmpty()
            renderEntries(); status(if (entries.isEmpty()) "Folder is empty." else "${entries.size} items · Check items, then use ⋮ for actions.")
        }
    }
    private fun renderEntries() {
        find<ListView>(R.id.explorerList).adapter = object : BaseAdapter() {
            override fun getCount() = entries.size
            override fun getItem(position: Int) = entries[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, recycled: View?, group: ViewGroup): View {
                val item = entries[position]
                val row = LinearLayout(requireContext()).apply { orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL; setPadding(4, 14, 4, 14) }
                val check = CheckBox(requireContext()).apply { isChecked = item.path in selected; contentDescription = "Select ${item.name}"; setOnCheckedChangeListener { _, checked -> if (checked) selected.add(item.path) else selected.remove(item.path); status("${selected.size} selected") } }
                row.addView(check)
                val labels = LinearLayout(requireContext()).apply { orientation = LinearLayout.VERTICAL }
                labels.addView(TextView(requireContext()).apply { text = item.name; textSize = 15f; setTextColor(requireContext().getColor(R.color.text_primary)); maxLines = 2 })
                labels.addView(TextView(requireContext()).apply { text = if (item.directory) "Folder" else "${size(item.size)} · ${java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT).format(java.util.Date(item.modified))}"; textSize = 12f; setTextColor(requireContext().getColor(R.color.text_secondary)) })
                row.addView(labels, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                row.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
                return row
            }
        }
    }
    private fun chosen(): List<ExplorerEntry> = entries.filter { it.path in selected }.also { if (it.isEmpty()) throw IOException("Check files or folders first.") }
    private fun one(): ExplorerEntry = chosen().singleOrNull() ?: throw IOException("Select exactly one file or folder.")
    private fun menu(anchor: View) {
        val names = listOf("New folder", "New file", "Copy", "Cut", "Paste", "Upload files", "Download to this phone", "Rename", "Edit text", "Delete")
        PopupMenu(requireContext(), anchor).apply {
            names.forEachIndexed { i, name -> menu.add(0, i, i, name) }
            setOnMenuItemClickListener { item ->
                if (item.itemId == 5) uploads.launch(arrayOf("*/*"))
                else runOperation {
                    when (item.itemId) {
                        0 -> { if (nameAction("New folder", "New folder") { name -> endpoint().request(ExplorerPacket(op = ExplorerOp.MKDIR, path = folder, target = name)) }) load(folder) }
                        1 -> { if (nameAction("New file", "New file.txt") { name -> ExplorerFiles.write(endpoint(), folder, name, 0, "missing", ByteArrayInputStream(byteArrayOf())) }) load(folder) }
                        2, 3 -> { clipboard = chosen(); clipboardSource = endpoint(); cut = item.itemId == 3; status("${clipboard.size} items ready to ${if (cut) "move" else "copy"}. Choose a folder, then Paste.") }
                        4 -> { val source = clipboardSource ?: throw IOException("Copy or cut files first."); for (entry in clipboard) ExplorerFiles.copy(source, entry, endpoint(), folder, ::replace, ::progress, cut); if (cut) clipboard = emptyList(); load(folder); status("Transfer complete.") }
                        6 -> download()
                        7 -> { val entry = one(); if (nameAction("Rename", entry.name) { name -> endpoint().request(ExplorerPacket(op = ExplorerOp.RENAME, path = entry.path, target = name, version = entry.version)) }) load(folder) }
                        8 -> edit(one())
                        9 -> { val items = chosen(); if (!confirm("Delete ${items.size} items?", "Folders and their contents will be permanently deleted.")) return@runOperation; for (entry in items) endpoint().request(ExplorerPacket(op = ExplorerOp.DELETE, path = entry.path, size = if (entry.directory) 1 else 0, version = entry.version)); load(folder) }
                    }
                }
                true
            }
        }.show()
    }
    private suspend fun nameAction(title: String, original: String, save: suspend (String) -> Unit): Boolean = withContext(Dispatchers.Main) {
        val answer = CompletableDeferred<Boolean>()
        val input = EditText(requireContext()).apply { setText(original); selectAll(); isSingleLine = true }
        val form = AlertDialog.Builder(requireContext(), R.style.DarkAlertDialog).setTitle(title).setView(input)
            .setPositiveButton("Save", null).setNegativeButton("Cancel") { _, _ -> answer.complete(false) }
            .setOnCancelListener { answer.complete(false) }.create()
        dialog = form; form.show()
        val controller = CoroutineScope(currentCoroutineContext())
        form.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            if (input.text.isBlank()) { input.error = "Enter a name."; return@setOnClickListener }
            val name = input.text.toString()
            form.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = false; form.getButton(AlertDialog.BUTTON_NEGATIVE).isEnabled = false; input.isEnabled = false; form.setCancelable(false)
            controller.launch {
                try { withContext(Dispatchers.IO) { save(name) }; answer.complete(true) }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) { input.error = e.message ?: "File operation failed." }
                finally { form.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = true; form.getButton(AlertDialog.BUTTON_NEGATIVE).isEnabled = true; input.isEnabled = true; form.setCancelable(true) }
            }
        }
        try { answer.await() } finally { form.dismiss(); dialog = null }
    }
    private suspend fun confirm(title: String, message: String): Boolean = withContext(Dispatchers.Main) {
        val answer = CompletableDeferred<Boolean>()
        dialog = AlertDialog.Builder(requireContext(), R.style.DarkAlertDialog).setTitle(title).setMessage(message)
            .setPositiveButton("Continue") { _, _ -> answer.complete(true) }.setNegativeButton("Cancel") { _, _ -> answer.complete(false) }
            .setOnCancelListener { answer.complete(false) }.show()
        try { answer.await() } finally { dialog?.dismiss(); dialog = null }
    }
    private suspend fun replace(entry: ExplorerEntry) = confirm("Replace ${entry.name}?", "The existing file will be replaced after the transfer completes.")
    private fun progress(name: String, done: Long, total: Long) { val now = System.currentTimeMillis(); if (now - lastProgress > 100 || done == total) { lastProgress = now; status("$name · ${size(done)} / ${size(total)}") } }
    private suspend fun upload(uris: List<Uri>) {
        val target = endpoint(); val listing = ExplorerFiles.list(target, folder)
        for (uri in uris) {
            var name = "Upload"
            requireContext().contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use {
                if (it.moveToFirst()) name = it.getString(0)
            }
            val existing = listing.entries.firstOrNull { it.name == name }
            if (existing != null && !replace(existing)) throw IOException("Replacement cancelled.")
            val cached = File.createTempFile("mesh-upload-", ".tmp", requireContext().cacheDir)
            try {
                // Providers may not know the length or may change it. Snapshot to disk, never RAM.
                requireContext().contentResolver.openInputStream(uri)?.use { input -> cached.outputStream().use { output -> val buffer = ByteArray(ExplorerProtocol.CHUNK_SIZE)
                    while (true) { currentCoroutineContext().ensureActive(); val count = input.read(buffer); if (count < 0) break; output.write(buffer, 0, count) } } } ?: throw IOException("Cannot open the selected file.")
                val length = cached.length()
                cached.inputStream().use { ExplorerFiles.write(target, folder, name, length, existing?.version ?: "missing", it) { done -> progress(name, done, length) } }
            } finally { cached.delete() }
        }
        load(folder); status("Upload complete.")
    }
    private suspend fun download() {
        val chosen = chosen(); val source = endpoint(); val destination = main.localExplorer
        val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).canonicalPath
        val listing = ExplorerFiles.list(destination, downloads)
        val output = listing.entries.firstOrNull { it.name == "Mesh" && it.directory }?.path ?: destination.request(ExplorerPacket(op = ExplorerOp.MKDIR, path = downloads, target = "Mesh")).path
        for (entry in chosen) ExplorerFiles.copy(source, entry, destination, output, ::replace, ::progress)
        status("Downloaded to Downloads/Mesh.")
    }
    private suspend fun edit(entry: ExplorerEntry) {
        if (entry.directory) throw IOException("Choose a text file.")
        val target = endpoint(); val text = ExplorerFiles.decodeText(ExplorerFiles.readAll(target, entry)); val currentFolder = folder
        withContext(Dispatchers.Main) {
            val finished = CompletableDeferred<Unit>()
            val input = EditText(requireContext()).apply { setText(text); gravity = android.view.Gravity.TOP; minLines = 8; maxLines = 20; setHorizontallyScrolling(true); inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE }
            val editor = AlertDialog.Builder(requireContext(), R.style.DarkAlertDialog).setTitle(entry.name).setView(ScrollView(requireContext()).apply { addView(input) })
                .setPositiveButton("Save", null).setNegativeButton("Cancel", null).setCancelable(false).create()
            dialog = editor; editor.show()
            editor.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
                if (input.text.toString() == text) finished.complete(Unit)
                else AlertDialog.Builder(requireContext(), R.style.DarkAlertDialog).setMessage("Discard unsaved changes?").setPositiveButton("Discard") { _, _ -> finished.complete(Unit) }.setNegativeButton("Keep editing", null).show()
            }
            editor.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val bytes = input.text.toString().toByteArray(Charsets.UTF_8)
                if (bytes.size > ExplorerFiles.TEXT_LIMIT) { Toast.makeText(requireContext(), "Text editor supports files up to 1 MiB.", Toast.LENGTH_LONG).show(); return@setOnClickListener }
                editor.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = false; editor.getButton(AlertDialog.BUTTON_NEGATIVE).isEnabled = false
                viewLifecycleOwner.lifecycleScope.launch {
                    try { withContext(Dispatchers.IO) { ExplorerFiles.write(target, currentFolder, entry.name, bytes.size.toLong(), entry.version, ByteArrayInputStream(bytes)) }; finished.complete(Unit) }
                    catch (e: CancellationException) { throw e }
                    catch (e: Exception) { context?.let { Toast.makeText(it, e.message ?: "Could not save.", Toast.LENGTH_LONG).show() } }
                    finally { editor.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = true; editor.getButton(AlertDialog.BUTTON_NEGATIVE).isEnabled = true }
                }
            }
            try { finished.await() } finally { editor.dismiss(); dialog = null }
        }
        load(folder)
    }
    private fun size(value: Long): String = if (value >= 1L shl 30) String.format(Locale.ROOT, "%.1f GiB", value / (1L shl 30).toDouble()) else if (value >= 1 shl 20) String.format(Locale.ROOT, "%.1f MiB", value / (1 shl 20).toDouble()) else if (value >= 1024) String.format(Locale.ROOT, "%.1f KiB", value / 1024.0) else "$value B"
}
