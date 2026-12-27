package com.mesh.ui

import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.StrictMode
import android.provider.DocumentsContract
import android.view.View
import android.widget.Button
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.Fragment
import com.mesh.R
import com.mesh.core.ExplorerStorage
import com.mesh.core.SharedFolder
import java.io.File

/** Sharing controls; folder contents are managed in the device's file manager. */
class ExplorerFragment : Fragment(R.layout.fragment_explorer) {
    companion object {
        fun newInstance(uuid: String) = ExplorerFragment().apply {
            arguments = Bundle().apply { putString("peerUuid", uuid) }
        }
    }

    override fun onViewCreated(view: View, state: Bundle?) {
        super.onViewCreated(view, state)
        val peerUuid = requireArguments().getString("peerUuid").orEmpty()
        view.findViewById<TextView>(R.id.localFolderName).setOnClickListener { openLocalFolder() }
        view.findViewById<TextView>(R.id.localFolderName).setOnLongClickListener {
            if (ExplorerStorage.usesPrivateFolders(requireContext())) openLocalFolder()
            else (requireActivity() as MainActivity).selectSharedDirectory()
            true
        }
        view.findViewById<Button>(R.id.requestSharedFolder).setOnClickListener {
            (requireActivity() as MainActivity).requestSharedFolder(peerUuid)
        }
        view.findViewById<TextView>(R.id.receivedFolderName).setOnClickListener {
            val name = (requireActivity() as MainActivity).receivedFolderName(peerUuid) ?: return@setOnClickListener
            (requireActivity() as MainActivity).withFileAccess {
                try { ExplorerStorage.folder(requireContext(), name, create = false)?.let(::openStorageFolder) }
                catch (e: Exception) { Toast.makeText(requireContext(), R.string.open_folder_failed, Toast.LENGTH_SHORT).show() }
            }
        }
        val shareButton = view.findViewById<Switch>(R.id.shareFolderButton)
        shareButton.setOnClickListener {
            try {
                val host = requireActivity() as MainActivity
                val enabled = shareButton.isChecked
                if (enabled) {
                    refreshShareState()
                    host.withFileAccess {
                        host.setSharing(peerUuid, true)
                        refreshShareState()
                    }
                } else host.setSharing(peerUuid, false)
            } catch (e: Exception) {
                refreshShareState()
                Toast.makeText(requireContext(), e.message ?: getString(R.string.share_change_failed), Toast.LENGTH_SHORT).show()
            }
        }
        view.findViewById<Button>(R.id.explorerPermission).setOnClickListener {
            (requireActivity() as MainActivity).withFileAccess { refreshShareState() }
        }
        refreshShareState()
    }

    override fun onResume() { super.onResume(); refreshShareState() }

    fun refreshShareState() {
        val panel = view ?: return
        val host = requireActivity() as MainActivity
        val uuid = requireArguments().getString("peerUuid").orEmpty()
        val folder = SharedFolder.folderName(host.deviceName)
        panel.findViewById<TextView>(R.id.localFolderName).apply {
            text = if (ExplorerStorage.usesPrivateFolders(requireContext())) "Download/Mesh/$folder" else "../$folder"
            contentDescription = getString(if (ExplorerStorage.usesPrivateFolders(requireContext()))
                R.string.open_shared_folder else R.string.shared_folder_choose_hint, folder)
        }
        panel.findViewById<Button>(R.id.explorerPermission).visibility =
            if (ExplorerStorage.permitted(requireContext())) View.GONE else View.VISIBLE
        val name = host.receivedFolderName(uuid)
        panel.findViewById<Button>(R.id.requestSharedFolder).visibility = if (name == null) View.VISIBLE else View.GONE
        panel.findViewById<TextView>(R.id.receivedFolderName).apply {
            visibility = if (name == null) View.GONE else View.VISIBLE
            text = name?.let { (if (ExplorerStorage.usesPrivateFolders(requireContext())) "Download/Mesh/" else "../") + SharedFolder.folderName(it) }.orEmpty()
            contentDescription = name?.let { getString(R.string.open_shared_folder, SharedFolder.folderName(it)) }
        }
        val online = name != null && host.remoteFolderOnline(uuid)
        panel.findViewById<View>(R.id.remoteShareStatus).apply {
            setBackgroundResource(if (online) R.drawable.share_status_online else R.drawable.share_status_offline)
            contentDescription = getString(if (online) R.string.remote_folder_online else R.string.remote_folder_offline)
        }
        panel.findViewById<Switch>(R.id.shareFolderButton).isChecked = host.sharingEnabled(uuid)
        panel.findViewById<TextView>(R.id.folderSyncStatus).apply {
            val error = host.folderSyncError(uuid)
            text = error?.let { getString(R.string.folder_sync_failed, it) }.orEmpty()
            visibility = if (error == null) View.GONE else View.VISIBLE
        }
    }

    fun onDeviceNameChanged() = refreshShareState()

    private fun openLocalFolder() {
        if (!ExplorerStorage.permitted(requireContext())) {
            (requireActivity() as MainActivity).withFileAccess { openLocalFolder() }
            return
        }
        try {
            val folder = ExplorerStorage.folder(requireContext(),
                (requireActivity() as MainActivity).deviceName, own = true)
                ?: throw java.io.IOException(getString(R.string.share_folder_inaccessible))
            openStorageFolder(folder)
        } catch (e: Exception) {
            Toast.makeText(requireContext(), e.message ?: getString(R.string.open_folder_failed), Toast.LENGTH_SHORT).show()
        }
    }

    private fun openStorageFolder(folder: ExplorerStorage.Folder) {
        if (ExplorerStorage.usesPrivateFolders(requireContext())) {
            val own = SharedFolder.folderName((requireActivity() as MainActivity).deviceName) == folder.name
            TvFolderDialog.open(parentFragmentManager, folder.name.removePrefix("mesh-"),
                if (own) null else requireArguments().getString("peerUuid"))
            return
        }
        folder.file?.let { openFolder(it); return }
        val uri = folder.uri ?: return
        try {
            startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, DocumentsContract.Document.MIME_TYPE_DIR)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION))
        } catch (_: ActivityNotFoundException) {
            try {
                startActivity(Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*")
                    .addCategory(Intent.CATEGORY_OPENABLE).putExtra(DocumentsContract.EXTRA_INITIAL_URI, uri))
            } catch (_: ActivityNotFoundException) {
                Toast.makeText(requireContext(), R.string.file_manager_unavailable, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun openFolder(selected: File) {
        try {
            val ordinaryManager = Intent(Intent.ACTION_VIEW)
                .setDataAndType(Uri.fromFile(selected), "resource/folder")
                .setComponent(ComponentName("com.mi.android.globalFileexplorer",
                    "com.android.fileexplorer.FileExplorerTabActivity"))
            val previousPolicy = StrictMode.getVmPolicy()
            val opened = try {
                StrictMode.setVmPolicy(StrictMode.VmPolicy.Builder().build())
                try { startActivity(ordinaryManager); true }
                catch (_: ActivityNotFoundException) {
                    try {
                        startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(Uri.fromFile(selected), "resource/folder"))
                        true
                    } catch (_: ActivityNotFoundException) { false }
                }
            } finally { StrictMode.setVmPolicy(previousPolicy) }
            if (!opened) {
                val documentId = "primary:${selected.path.removePrefix(Environment.getExternalStorageDirectory().path).trimStart(File.separatorChar)}"
                val uri = DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", documentId)
                startActivity(Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, DocumentsContract.Document.MIME_TYPE_DIR))
            }
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(requireContext(), R.string.file_manager_unavailable, Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(requireContext(), e.message ?: getString(R.string.open_folder_failed), Toast.LENGTH_SHORT).show()
        }
    }
}
