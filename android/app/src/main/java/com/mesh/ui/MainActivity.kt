package com.mesh.ui

import android.Manifest
import android.app.AlertDialog
import android.app.ActivityManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Environment
import android.os.Bundle
import android.provider.Settings
import android.provider.DocumentsContract
import android.util.DisplayMetrics
import android.view.View
import android.widget.Toast
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.app.NotificationCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.mesh.BuildConfig
import com.mesh.R
import com.mesh.core.*
import com.mesh.cast.GoogleCastUi
import com.mesh.cast.CastStreamingSender
import com.mesh.cast.GoogleCastProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.io.File
import java.io.IOException
import java.util.UUID
import java.lang.ref.WeakReference
import java.net.InetAddress

/**
 * Tab host (Devices / Chat) and owner of everything cross-cutting: identity, discovery,
 * the incoming-pairing accept loop, the pairing flows, the persistent [MeshSession] to the
 * paired peer with its reconnect orchestration, and the chat history for that peer (sent
 * messages, received messages, and cross-device history sync on every attach).
 *
 * Threading: everything below runs on Main unless stated otherwise. MeshSession callbacks arrive
 * on its IO threads and are marshalled onto Main via lifecycleScope.launch(Dispatchers.Main).
 */
class MainActivity : AppCompatActivity(), PairingPrompt {
    private var duplicateLaunch = false
    private var appVisible = false
    private var lastUiMode = 0
    private var lastLocale = ""
    internal var googleCast: GoogleCastUi? = null
        private set
    internal val displayDeviceRows: List<DeviceRow> get() {
        val ownAddresses = LanScanner.localIpv4Addresses()
        val legacyPcAddresses = if (BuildConfig.DEBUG) devices.filter {
            it.platform == "windows" && !it.supportsCastState &&
                deviceRows.none { row -> row.uuid == it.uuid && row.isPaired }
        }.map { it.ipAddress }.toSet() else emptySet()
        val routes = googleCast?.controller?.routes ?: emptyList()
        val matched = mutableSetOf<String>()
        val connectedPeer = meshPeerUuid.takeIf { meshSession?.state == MeshSessionState.CONNECTED }
        val meshRows = deviceRows.filterNot { it.ipAddress in ownAddresses }.map { cached ->
            val row = cached.withMeshSession(connectedPeer, connectingUuid)
            val route = routes.firstOrNull { row.isTelevision &&
                ((row.ipAddress.isNotBlank() && it.ipAddress == row.ipAddress) ||
                    it.name.equals(row.name, ignoreCase = true)) }
            if (route != null) { matched += route.id; row.copy(googleCastRouteId = route.id) } else row
        }
        val castRows = routes.filterNot { it.id in matched || it.ipAddress in ownAddresses }.map {
            DeviceRow("google-cast:${it.id}", it.name, true, false, it.connected,
                it.connecting, it.ipAddress, 0, googleCastRouteId = it.id, isTelevision = true)
        }
        val knownIps = (meshRows + castRows).map { it.ipAddress }.filter { it.isNotBlank() }.toSet()
        return (meshRows + castRows + lanHosts.filterNot {
            it in knownIps || it in ownAddresses || it in legacyPcAddresses
        }.map {
            DeviceRow("lan:$it", it, true, false, false, false, it, 0)
        }).filterNot(::isBlockedInList)
    }
    companion object {
        /** Chat texts longer than this are neither stored nor sent. Shared with the desktop app
         * through MeshMessage, so both ends draw the line in the same place. */
        private const val MAX_CHAT_TEXT_LENGTH = MeshMessage.MAX_TEXT_CHARS
        private var activeInstance: WeakReference<MainActivity>? = null
        fun networkEndpoint(uuid: String): ExplorerEndpoint? = activeInstance?.get()?.remoteExplorer(uuid)
    }

    private enum class ReconnectAttemptResult { RECONNECTED, FAILED, TRUST_LOST }

    // Devices-tab state (rendered by DevicesFragment) --------------------------------------

    // mDNS-visible devices right now, keyed implicitly by uuid; merged with the paired-device
    // store in rebuildDeviceRows() to produce deviceRows. Not rendered directly any more.
    private val devices = mutableListOf<DiscoveredDevice>()
    private var blockedUuids: Set<String> = emptySet()
    private var lanHosts: List<String> = emptyList()
    private var lanScan: kotlinx.coroutines.Job? = null
    private var networkRefreshJob: Job? = null
    private var castStateJob: Job? = null
    private var trustProbeJob: Job? = null
    private val trustProbeAfter = mutableMapOf<String, Long>()
    private val peerPresence = PeerPresence()
    private val wifiChanges = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = scheduleNetworkRefresh()
        override fun onLost(network: Network) = scheduleNetworkRefresh()
    }
    internal var deviceRows: List<DeviceRow> = emptyList()
        private set
    internal var statusMessage: String = ""
        private set
    internal var mdnsErrorVisible = false
        private set

    // The device a pair/connect attempt is currently in flight for (shows "..." on its Connect
    // button); null when nothing is connecting. Dialer-only placeholder dialog, shown just for
    // first-time pairing (the dialer never sees the PIN, so there is nothing to show until the
    // listener approves — see PairingPrompt.enterPin below).
    private var connectingUuid: String? = null
    private var pendingConnectingDialog: AlertDialog? = null
    // Dialer side only: the outgoing PairingSession currently in flight, so a Cancel tap on the
    // "Connecting..." placeholder (before the listener has even answered) can abort it by
    // closing the socket, same mechanism as pendingIncomingSession on the listener side.
    private var pendingDialerSession: PairingSession? = null
    // Listener side only: the PIN confirm dialog for the incoming pairing attempt currently in
    // flight, kept open (showing "Connecting...") after Allow is tapped instead of dismissing
    // right away. Dismissed once handleIncoming's run() call actually finishes.
    private var pendingPinDialog: AlertDialog? = null
    // Listener side only: the incoming PairingSession currently in flight, so a Cancel tap on
    // the "Connecting..." PIN dialog (after the user already tapped Allow) can abort it by
    // closing the socket — PairingSession.run's own exception handling turns that into a
    // PAIRING_FAILED outcome instead of crashing.
    private var pendingIncomingSession: PairingSession? = null

    private lateinit var discovery: MeshDiscovery
    private var identity: Pair<X509Certificate, PrivateKey>? = null
    private var selfUuid: String? = null
    // A debug build is the separate "Mesh Dev" app; the suffix tells it apart on the other side.
    internal val deviceName: String get() = getSharedPreferences("mesh_settings", MODE_PRIVATE)
        .getString("device_name", null)?.takeIf { it.isNotBlank() }
        ?: if (BuildConfig.DEBUG) "${Build.MODEL} (dev)" else Build.MODEL
    private val selfName: String get() = deviceName
    internal fun setDeviceName(name: String) {
        val clean = name.trim()
        require(clean.isNotEmpty() && clean.length <= 64 && clean.none { it.isISOControl() }) {
            "Enter a device name up to 64 characters."
        }
        if (ExplorerStorage.permitted(this))
            ExplorerStorage.folder(this, clean, own = true, previousName = deviceName)
        getSharedPreferences("mesh_settings", MODE_PRIVATE).edit().putString("device_name", clean).apply()
        deviceFragment()?.refreshLocalFolderName()
        meshPeerUuid?.let { peer ->
            if (meshSession?.state == MeshSessionState.CONNECTED)
                setSharing(peer, sharingEnabled(peer))
        }
        contentResolver.notifyChange(DocumentsContract.buildRootsUri("$packageName.network"), null)
        val id = selfUuid ?: return
        val port = listener?.port ?: return
        val platform = if (isTelevision) "android-tv" else "android"
        discovery.updateAdvertisement(id, clean, platform, port) { runOnUiThread { setStatus(it) } }
    }
    private var listener: PairingListener? = null

    // Notifications aren't required for the foreground service to work, only to show it — the
    // service starts regardless of whether this is granted.
    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    // All pairing work (user Connect, incoming, background reconnect attempts) runs on Main, so
    // a plain flag keeps a double-tap or an incoming connection from racing an attempt that is
    // already in flight. It also serialises every attachMeshSession call.
    private var pairingInFlight = false

    // Mesh session (rendered by ChatFragment) -----------------------------------------------

    // The persistent post-pairing channel to the (single) connected peer, plus what we need to
    // re-establish it.
    private var meshSession: MeshSession? = null
    private var explorerPeer: ExplorerPeer? = null
    private var mirrorJob: Job? = null
    private val folderSyncErrors = mutableMapOf<String, String>()
    internal fun folderSyncError(uuid: String): String? = folderSyncErrors[uuid]
    private suspend fun setFolderSyncError(uuid: String, error: String?) = withContext(Dispatchers.Main) {
        if (error == null) folderSyncErrors.remove(uuid) else folderSyncErrors[uuid] = error
        refreshSharedTab(uuid)
    }
    @Volatile private var mirrorGeneration = 0
    private fun startFolderMirror() {
        val old = mirrorJob
        old?.cancel()
        val generation = ++mirrorGeneration
        val uuid = meshPeerUuid ?: return
        val name = meshPeerName ?: return
        if (SharedFolder.folderName(name) == SharedFolder.folderName(deviceName)) {
            android.util.Log.w("MeshMirror", "Peer and local folder names match; refusing to mirror.")
            return
        }
        if (meshSession?.state != MeshSessionState.CONNECTED ||
            !remoteSharingEnabled(uuid) || !ExplorerStorage.permitted(this)) return
        val remote = remoteExplorer(uuid) ?: return
        mirrorJob = lifecycleScope.launch(Dispatchers.IO) {
            old?.join()
            if (generation != mirrorGeneration) return@launch
            try {
                val folder = ExplorerStorage.folder(this@MainActivity, name)
                    ?: throw java.io.IOException("Choose a folder for received files.")
                FolderMirror(uuid, name, File(filesDir, "mirror-state"), remote,
                    folder.path, folder.store(), folder.uri?.toString() ?: folder.path).use { mirror ->
                    withContext(Dispatchers.Main) { refreshSharedTab(uuid) }
                    while (meshPeerUuid == uuid && meshSession?.state == MeshSessionState.CONNECTED &&
                        remoteSharingEnabled(uuid)) {
                        try { mirror.sync(); setFolderSyncError(uuid, null) }
                        catch (e: Exception) {
                            // A remote request timeout must not kill the polling job.
                            // Real disconnect/rebind cancellation still stops it immediately.
                            kotlinx.coroutines.currentCoroutineContext().ensureActive()
                            DebugLog.write("Folder sync failed peer=$uuid: ${e.message}")
                            setFolderSyncError(uuid, e.message ?: "Unknown error")
                        }
                        delay(1_000)
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                DebugLog.write("Folder mirror creation failed: ${e.javaClass.simpleName}: ${e.message}")
                setFolderSyncError(uuid, e.message ?: "Cannot open folder")
                withContext(Dispatchers.Main) {
                    refreshSharedTab(uuid)
                    Toast.makeText(this@MainActivity, R.string.share_folder_inaccessible, Toast.LENGTH_LONG).show()
                }
            }
        }
    }
    private fun stopFolderMirror() {
        ++mirrorGeneration
        mirrorJob?.cancel()
        mirrorJob = null
    }
    internal fun sharingEnabled(uuid: String): Boolean = getSharedPreferences("mesh_sharing", MODE_PRIVATE)
        .getBoolean("own_$uuid", false) && ExplorerStorage.permitted(this)
    internal fun remoteSharingEnabled(uuid: String): Boolean = getSharedPreferences("mesh_sharing", MODE_PRIVATE)
        .getBoolean("remote_$uuid", false)
    internal fun receivedFolderName(uuid: String): String? {
        val settings = getSharedPreferences("mesh_sharing", MODE_PRIVATE)
        val name = settings.getString("name_$uuid", null)?.takeIf { it.isNotBlank() } ?: return null
        // Consent is not proof that Android created the local mirror directory.
        if (SharedFolder.folderName(name) == SharedFolder.folderName(deviceName) ||
            !ExplorerStorage.permitted(this) || runCatching {
                ExplorerStorage.folder(this, name, create = false)
            }.getOrNull() == null) return null
        return name
    }
    internal fun remoteFolderOnline(uuid: String): Boolean = meshPeerUuid == uuid &&
        meshSession?.state == MeshSessionState.CONNECTED && remoteSharingEnabled(uuid)
    private fun refreshSharedTab(uuid: String) {
        deviceFragment()?.takeIf { it.peerUuid == uuid }?.explorerChild()?.refreshShareState()
    }
    internal fun requestSharedFolder(uuid: String) {
        if (!ExplorerStorage.permitted(this)) {
            withFileAccess { requestSharedFolder(uuid) }
            return
        }
        val session = meshSession
        if (meshPeerUuid != uuid || session?.state != MeshSessionState.CONNECTED) {
            Toast.makeText(this, R.string.connect_mesh_for_share, Toast.LENGTH_SHORT).show()
            return
        }
        lifecycleScope.launch(Dispatchers.IO) {
            try { session.send(ShareRequest) }
            catch (_: Exception) { withContext(Dispatchers.Main) {
                Toast.makeText(this@MainActivity, R.string.share_request_failed, Toast.LENGTH_SHORT).show()
            } }
        }
    }
    private val shareStatePeers = mutableSetOf<String>()
    private var pendingFileAccess: Pair<() -> Unit, () -> Unit>? = null
    private val filePermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        finishFileAccessRequest()
    }
    private val fileSettings = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        finishFileAccessRequest()
    }
    private val fileTree = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val data = result.data
        val uri = data?.data
        if (result.resultCode != RESULT_OK || uri == null) {
            val pending = pendingFileAccess
            pendingFileAccess = null
            pending?.second?.invoke()
            meshPeerUuid?.let(::refreshSharedTab)
            return@registerForActivityResult
        }
        try { ExplorerStorage.rememberTree(this, uri, data.flags) }
        catch (e: Exception) {
            DebugLog.write("Shared folder permission failed: ${e.message}")
            val pending = pendingFileAccess
            pendingFileAccess = null
            pending?.second?.invoke()
            Toast.makeText(this, R.string.share_folder_inaccessible, Toast.LENGTH_LONG).show()
            meshPeerUuid?.let(::refreshSharedTab)
            return@registerForActivityResult
        }
        finishFileAccessRequest()
    }

    internal fun selectSharedDirectory() {
        if (pendingFileAccess != null) return
        val resume: () -> Unit = {
            meshPeerUuid?.let { peer -> setSharing(peer, sharingEnabled(peer)) }
        }
        pendingFileAccess = resume to {}
        chooseSharedDirectory()
    }

    private fun chooseSharedDirectory() {
        try {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION)
            ExplorerStorage.selectedTree(this)?.let { intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI, it) }
            fileTree.launch(intent)
        } catch (_: android.content.ActivityNotFoundException) {
            val denied = pendingFileAccess?.second
            pendingFileAccess = null
            denied?.invoke()
            Toast.makeText(this, R.string.file_tree_unavailable, Toast.LENGTH_LONG).show()
        } catch (_: SecurityException) {
            val denied = pendingFileAccess?.second
            pendingFileAccess = null
            denied?.invoke()
            Toast.makeText(this, R.string.file_tree_unavailable, Toast.LENGTH_LONG).show()
        }
    }

    /** Resume only the explicitly requested operation after the OS grants storage access. */
    internal fun withFileAccess(onDenied: () -> Unit = {}, action: () -> Unit) {
        if (ExplorerStorage.permitted(this)) { action(); return }
        if (pendingFileAccess != null) { onDenied(); return }
        pendingFileAccess = action to onDenied
        if (isTelevision) { chooseSharedDirectory(); return }
        if (Build.VERSION.SDK_INT < 30) {
            filePermissions.launch(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE))
            return
        }
        val settings = listOf(
            Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, android.net.Uri.parse("package:$packageName")),
            Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
        for (intent in settings) {
            try { fileSettings.launch(intent); return }
            catch (_: android.content.ActivityNotFoundException) { }
            catch (_: SecurityException) { }
        }
        chooseSharedDirectory()
    }

    private fun finishFileAccessRequest() {
        val pending = pendingFileAccess ?: return
        pendingFileAccess = null
        if (ExplorerStorage.permitted(this)) {
            try { pending.first(); startFolderMirror() }
            catch (e: Exception) {
                pending.second()
                Toast.makeText(this, e.message ?: getString(R.string.share_folder_inaccessible), Toast.LENGTH_LONG).show()
            }
        } else {
            pending.second()
            Toast.makeText(this, R.string.allow_file_access, Toast.LENGTH_LONG).show()
        }
        meshPeerUuid?.let(::refreshSharedTab)
    }

    private fun forgetSharing(uuid: String) {
        getSharedPreferences("mesh_sharing", MODE_PRIVATE).edit().remove("own_$uuid")
            .remove("remote_$uuid").remove("name_$uuid").remove("grant_$uuid").apply()
        contentResolver.notifyChange(DocumentsContract.buildRootsUri("$packageName.network"), null)
    }
    internal fun setSharing(uuid: String, enabled: Boolean) {
        if (enabled && !ExplorerStorage.permitted(this))
            throw IllegalStateException("Allow file access before sharing my-mesh.")
        // Validate/create before committing the switch. Disabling never needs storage access.
        val store = ExplorerStorage.sharedStore(this, deviceName, enabled)
        getSharedPreferences("mesh_sharing", MODE_PRIVATE).edit().putBoolean("own_$uuid", enabled).apply()
        if (meshPeerUuid == uuid && meshSession?.state == MeshSessionState.CONNECTED) {
            explorerPeer?.close()
            val current = meshSession!!
            explorerPeer = ExplorerPeer(store) {
                packet -> current.send(ExplorerMessage(packet))
            }
            // The mirror's pending requests belong to the previous ExplorerPeer.
            // Rebind after replacing it; otherwise replies go to the new peer and
            // the old mirror times out forever until the next connection.
            startFolderMirror()
            if (uuid in shareStatePeers || devices.any { it.uuid == uuid && it.supportsShareState }) lifecycleScope.launch(Dispatchers.IO) {
                runCatching { current.send(ShareState(enabled)) }
            }
        } else store.close()
        refreshSharedTab(uuid)
    }
    private var clipboardPeer: ClipboardPeer? = null
    private var controlPeer: ControlPeer? = null
    private val localExplorerStore by lazy { ExplorerStorage.store(this) }
    internal val localExplorer: ExplorerEndpoint by lazy { ExplorerEndpoint { localExplorerStore.execute(it) } }
    internal fun remoteExplorer(uuid: String): ExplorerEndpoint? =
        if (meshPeerUuid == uuid && meshSession?.state == MeshSessionState.CONNECTED)
            explorerPeer?.remote
        else null
    internal fun sharedFolderHost(uuid: String): String = if (isTelevision) "this TV" else "this phone"
    internal fun supportsExplorer(uuid: String): Boolean {
        val discovered = devices.firstOrNull { it.uuid == uuid }?.supportsSharedFolder == true
        if (uuid == meshPeerUuid) {
            if (discovered) explorerPeer?.remoteSupported = true
            return discovered || explorerPeer?.remoteSupported == true
        }
        return discovered
    }
    private var meshPeerUuid: String? = null
    private var meshPeerName: String? = null
    private var meshPeerEndpoint: Pair<String, Int> = "" to 0
    // The session the (single) running reconnect loop is currently trying to replace; null when
    // no loop is running. Tracking the instance instead of a plain "in flight" flag lets a newer
    // session's disconnect retarget a loop that was started for an older, since-replaced one.
    private var meshReconnectTarget: MeshSession? = null
    // A dead session whose peer no longer passes the trust check: retrying can never succeed,
    // so it is left alone until the user re-pairs (which replaces it).
    private var meshTrustLostSession: MeshSession? = null
    // Set by disconnectMeshSession(); blocks the reconnect loop from restarting until the user
    // connects again (manually, or by accepting an incoming pairing). Cleared whenever a session
    // actually attaches, so a later real drop still reconnects normally.
    private var userDisconnected = false
    // When the current/most recent session was attached, so the reconnect loop can tell a quick
    // flap (reset nothing — keep escalating) from a session that actually ran for a while (reset
    // backoff — this is a fresh problem). See ReconnectPolicy.FLAP_RESET_THRESHOLD_MS.
    private var meshSessionAttachedAt: Long = 0L

    // Device page --------------------------------------------------------------------------

    /** A device's actual current link state, shown as [DeviceFragment]'s status stripe — not the
     * same as the "Состояние" column on Devices (that shows Connecting too; this doesn't, since
     * a device page is only reachable for an already-paired device). */
    internal enum class ConnectionStatus(val colorRes: Int, val label: String) {
        CONNECTED(R.color.conn_connected, "connected"),
        AVAILABLE(R.color.conn_connected, "available"),
        DISCONNECTED(R.color.conn_disconnected, "disconnect"),
        UNPAIRED(R.color.conn_unpaired, "unpaired"),
        OFFLINE(R.color.conn_offline, "offline")
    }

    internal fun connectionStatusFor(uuid: String): ConnectionStatus {
        val row = deviceRows.firstOrNull { it.uuid == uuid }?.withMeshSession(
            meshPeerUuid.takeIf { meshSession?.state == MeshSessionState.CONNECTED }, connectingUuid)
            ?: return ConnectionStatus.UNPAIRED
        return when {
            !row.isPaired -> ConnectionStatus.UNPAIRED
            row.isConnectedNow -> ConnectionStatus.CONNECTED
            row.isOnline -> ConnectionStatus.DISCONNECTED
            else -> ConnectionStatus.OFFLINE
        }
    }

    /** Opens a paired device's page (raw/design/2.jpg) — plain navigation, replacing whatever is
     * currently shown. Only one device page is ever open; see [openDevicesPage] to go back. */
    internal fun openDevicePage(uuid: String, name: String, googleRoute: String? = null,
        systemRoute: String? = null) = showFragment(DeviceFragment.newInstance(uuid, name, googleRoute, systemRoute))

    internal fun openDevicesPage() = showFragment(DevicesFragment())

    /** Settings stays over the current device or list, as in the shared design. */
    internal fun openSettingsPage() {
        if (settingsFragment() == null) SettingsFragment().show(supportFragmentManager, "settings")
    }

    // Chat -------------------------------------------------------------------------------------

    internal val selfDeviceUuid: String? get() = selfUuid

    override fun onCreate(savedInstanceState: Bundle?) {
        val uiSettings = getSharedPreferences("mesh_settings", MODE_PRIVATE)
        androidx.appcompat.app.AppCompatDelegate.setDefaultNightMode(
            if (uiSettings.getString("theme", "dark") == "light") androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_NO
            else androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_YES)
        androidx.appcompat.app.AppCompatDelegate.setApplicationLocales(
            androidx.core.os.LocaleListCompat.forLanguageTags(uiSettings.getString("language", "en") ?: "en"))
        super.onCreate(savedInstanceState)
        // Some launchers/firmware restore a second task even with singleTask. Never let
        // another Activity own a second listener/session under the same device identity.
        val owner = activeInstance?.get()?.takeUnless { it.isDestroyed || it.isFinishing }
        if (owner != null && owner !== this) {
            duplicateLaunch = true
            DebugLog.write("MainActivity duplicate redirected instance=${System.identityHashCode(this)} owner=${System.identityHashCode(owner)}")
            owner.onNewIntent(Intent(intent))
            runCatching {
                getSystemService(ActivityManager::class.java).appTasks
                    .firstOrNull {
                        @Suppress("DEPRECATION")
                        val existingTaskId = it.taskInfo.id
                        existingTaskId == owner.taskId
                    }?.moveToFront()
            }
            finish()
            return
        }
        systemCastTarget = uiSettings.getString("system_cast_target", null)
        systemCastRequestedAt = uiSettings.getLong("system_cast_requested_at", 0L)
        lastUiMode = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        lastLocale = resources.configuration.locales[0].toLanguageTag()
        activeInstance = WeakReference(this)
        setContentView(R.layout.activity_main)
        DebugLog.init(this)
        DebugLog.write("MainActivity created instance=${System.identityHashCode(this)} sdk=${Build.VERSION.SDK_INT} model=${Build.MODEL} storage=${ExplorerStorage.permitted(this)}")
        if (ExplorerStorage.permitted(this)) {
            runCatching { ExplorerStorage.folder(this, deviceName, own = true) }
                .onFailure { setStatus(it.message ?: "Cannot create the Mesh folder.") }
        }

        discovery = MeshDiscovery(this)
        castStateJob = lifecycleScope.launch {
            while (true) {
                delay(5_000)
                sendCastState()
                if (peerPresence.expire(android.os.SystemClock.elapsedRealtime())) rebuildDeviceRows()
                // Refresh live session labels even when discovery/presence did not change.
                // Unchanged rows do not invalidate the list or steal remote-control focus.
                devicesFragment()?.renderDeviceList()
                deviceFragment()?.refreshConnectionState()
            }
        }
        trustProbeJob = lifecycleScope.launch {
            while (true) {
                delay(30_000)
                devices.toList().forEach(::scheduleTrustProbe)
            }
        }
        getSystemService(ConnectivityManager::class.java).registerNetworkCallback(
            NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(),
            wifiChanges)
        if (!isTelevision) {
            googleCast = GoogleCastUi(this) {
                devicesFragment()?.renderDeviceList()
                devicesFragment()?.renderStatus()
                refreshCastControls()
            }
            googleCast?.controller?.initialize()
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        openDevicesPage()
        if (savedInstanceState?.getBoolean("settings_open") == true) openSettingsPage()
        onBackPressedDispatcher.addCallback(this) {
            // A device page's own "back" target is the device list, not closing the app.
            if (deviceFragment() != null || settingsFragment() != null) openDevicesPage() else {
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
                isEnabled = true
            }
        }

        lifecycleScope.launch {
            setStatus("Preparing identity…")
            // Keystore RSA-2048 generation on first run can take seconds: keep it off Main.
            val (id, uuid, l) = try {
                withContext(Dispatchers.IO) {
                    val id = IdentityStore.loadOrCreate(this@MainActivity)
                    val uuid = getOrCreateDeviceUuid(this@MainActivity)
                    // Port 0: the OS picks a free ephemeral port; that is what we advertise.
                    Triple(id, uuid, PairingListener(id, 0))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                setStatus("Startup failed: ${e.message}")
                return@launch
            }
            identity = id
            selfUuid = uuid
            listener = l
            setStatus("")
            rebuildDeviceRows()
            startDiscovery()
            // Keep the pairing listener responsive while the user is in another app. A mapped
            // Windows drive must be reachable before a session is already connected.
            try {
                if (dao().all().isNotEmpty()) MeshConnectionService.start(this@MainActivity)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { setStatus("Background connection unavailable: ${e.message}") }

            // Listen for incoming pairing for the Activity's lifetime: one connection at a
            // time, then back to listening. Handlers run on Main (prompts need it).
            l.runAcceptLoop(::handleIncoming) { e ->
                runOnUiThread { setStatus("Incoming connection failed: ${e.message}") }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("settings_open", settingsFragment() != null)
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        if (duplicateLaunch) {
            super.onDestroy()
            return
        }
        getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(wifiChanges)
        networkRefreshJob?.cancel()
        castStateJob?.cancel()
        stopFolderMirror()
        if (activeInstance?.get() === this) activeInstance = null
        stopGoogleScreenCast()
        googleCast?.close(); googleCast = null
        stopReceiving("Mesh was closed.")
        clipboardPeer?.close()
        controlPeer?.close()
        explorerPeer?.close()
        localExplorerStore.close()
        kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch { localExplorerStore.dispose() }
        super.onDestroy()
        stopCast("The phone closed Mesh.")
        listener?.close() // unblocks accept(); the loop exits
        discovery.stop()
        meshSession?.let(::closeInBackground)
        explorerPeer?.close(); explorerPeer = null
        meshSession = null
        MeshConnectionService.stop(this)
    }

    override fun onStop() {
        appVisible = false
        googleCast?.controller?.setVisible(false)
        // Leaving Mesh hides the picture, but the paired media socket keeps receiving.
        receiverDialog?.minimize()
        super.onStop()
    }

    override fun onStart() {
        super.onStart()
        appVisible = true
        googleCast?.controller?.setVisible(true)
    }

    override fun onResume() {
        super.onResume()
        if (systemCastTarget != null && !SystemVideoRoutes(this) {}.hasActiveDisplay() &&
            System.currentTimeMillis() - systemCastRequestedAt > 60_000L) cancelSystemCastLaunch()
        if (intent?.action == ACTION_RESUME_RECEIVER) {
            intent.action = null
            resumeReceiving()
        }
        if (::discovery.isInitialized && selfUuid != null) scheduleNetworkRefresh()
        val peer = meshPeerUuid
        if (mirrorJob?.isActive != true && peer != null && remoteSharingEnabled(peer))
            startFolderMirror()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        DebugLog.write("MainActivity reused instance=${System.identityHashCode(this)} peer=$meshPeerUuid state=${meshSession?.state}")
        setIntent(intent)
        if (intent.action == ACTION_RESUME_RECEIVER) {
            intent.action = null
            resumeReceiving()
        }
    }

    private fun showFragment(fragment: Fragment) {
        supportFragmentManager.beginTransaction()
            .replace(R.id.fragmentContainer, fragment)
            .commit()
    }

    private fun devicesFragment() =
        supportFragmentManager.findFragmentById(R.id.fragmentContainer) as? DevicesFragment

    private fun deviceFragment() =
        supportFragmentManager.findFragmentById(R.id.fragmentContainer) as? DeviceFragment

    private fun settingsFragment() =
        supportFragmentManager.findFragmentByTag("settings") as? SettingsFragment

    /** Reloads the currently-visible chat section if its device page is showing [peerUuid]. A
     * no-op otherwise — that page's chat section reloads fresh the next time it's shown. */
    private fun notifyChatChanged(peerUuid: String) {
        deviceFragment()?.let { if (it.peerUuid == peerUuid) it.chatChild()?.reloadFromDb() }
    }

    private fun setStatus(text: String) {
        statusMessage = text
        devicesFragment()?.renderStatus()
    }

    private fun setPairingInFlight(value: Boolean) {
        pairingInFlight = value
    }

    // Discovery ------------------------------------------------------------------------------

    private fun scheduleNetworkRefresh() {
        runOnUiThread {
            networkRefreshJob?.cancel()
            networkRefreshJob = lifecycleScope.launch {
                delay(1200) // Wait for the new Wi-Fi address and coalesce network callbacks.
                if (selfUuid == null || listener == null) return@launch
                discovery.stop()
                discovery = MeshDiscovery(this@MainActivity)
                devices.clear()
                lanHosts = emptyList()
                rebuildDeviceRows()
                startDiscovery()
            }
        }
    }

    internal fun startDiscovery() {
        val uuid = selfUuid ?: return
        val port = listener?.port ?: return
        setMdnsErrorVisible(false)
        val onError: (String) -> Unit = { msg ->
            runOnUiThread {
                setMdnsErrorVisible(true)
                setStatus(msg)
            }
        }
        val platform = if (resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK == Configuration.UI_MODE_TYPE_TELEVISION) "android-tv" else "android"
        discovery.advertise(uuid, selfName, platform, port, onError)
        discovery.startBrowsing(
            onFound = { device -> runOnUiThread { onDeviceFound(device) } },
            onLost = { lostUuid -> runOnUiThread { onDeviceLost(lostUuid) } },
            onError = onError)
        lanScan?.cancel()
        lanScan = lifecycleScope.launch {
            try {
                lanHosts = withContext(Dispatchers.IO) { LanScanner.scan() }
                devicesFragment()?.renderDeviceList()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { setStatus("LAN scan failed: ${e.message}") }
        }
    }

    private fun setMdnsErrorVisible(visible: Boolean) {
        mdnsErrorVisible = visible
        devicesFragment()?.renderErrorBanner()
    }

    private fun onDeviceFound(device: DiscoveredDevice) {
        if (device.uuid == selfUuid || device.ipAddress in LanScanner.localIpv4Addresses()) return
        if (remoteSharingEnabled(device.uuid)) {
            getSharedPreferences("mesh_sharing", MODE_PRIVATE).edit()
                .putString("name_${device.uuid}", device.name).apply()
            contentResolver.notifyChange(DocumentsContract.buildRootsUri("$packageName.network"), null)
        }
        val index = devices.indexOfFirst { it.uuid == device.uuid }
        if (index >= 0) devices[index] = device else devices.add(device)
        rebuildDeviceRows()
        scheduleTrustProbe(device)
    }

    private fun scheduleTrustProbe(device: DiscoveredDevice) {
        if (!device.supportsTrustProbe || device.port <= 0) return
        val now = System.currentTimeMillis()
        if (trustProbeAfter.getOrDefault(device.uuid, 0L) > now) return
        trustProbeAfter[device.uuid] = now + 30_000
        lifecycleScope.launch {
            val id = identity ?: return@launch
            val self = selfUuid ?: return@launch
            val stored = dao().findByUuid(device.uuid) ?: return@launch
            delay(if (self < device.uuid) 2_000 else 10_000)
            if (pairingInFlight ||
                dao().findByUuid(device.uuid)?.fingerprint != stored.fingerprint) return@launch
            setPairingInFlight(true)
            try {
                val mutual = withContext(Dispatchers.IO) {
                    PairingSession.connect(id, device.ipAddress, device.port,
                        network = localNetworkFor(device.ipAddress)).use { session ->
                        session.exchangeIdentity(self, selfName)
                        session.exchangeManualIntent(isManualConnect = false, isTrustProbe = true)
                        if (session.peerUuid != device.uuid ||
                            !session.isPeerTrusted(dao(), device.uuid)) return@use null
                        session.exchangeTrust(localTrustsPeer = true)
                    }
                }
                if (mutual == true) {
                    peerPresence.seen(device.uuid, android.os.SystemClock.elapsedRealtime())
                    rebuildDeviceRows()
                } else if (mutual == false) {
                    // The matching certificate belongs to a peer that explicitly denied trust.
                    // Do not delete chat history during background reconciliation.
                    dao().deleteByUuid(device.uuid)
                    forgetSharing(device.uuid)
                    rebuildDeviceRows()
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { DebugLog.write("Trust probe: ${e.message}") }
            finally { setPairingInFlight(false) }
        }
    }

    private fun onDeviceLost(uuid: String) {
        if (devices.removeAll { it.uuid == uuid }) rebuildDeviceRows()
    }

    /**
     * Rebuilds [deviceRows] from the paired-device store (every paired device, online or not)
     * merged with [devices] (currently mDNS-visible, paired or not) plus current session state.
     * Mirrors Windows' MainWindow.xaml.cs RebuildDeviceRows. Called whenever any input changes:
     * discovery, pairing, session state.
     */
    private fun rebuildDeviceRows() {
        lifecycleScope.launch {
            val paired = try { dao().all() } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                emptyList()
            }
            val pairedByUuid = paired.associateBy { it.uuid }
            val uuids = mutableSetOf<String>()
            uuids.addAll(pairedByUuid.keys)
            uuids.addAll(devices.map { it.uuid })
            selfUuid?.let { uuids.remove(it) }
            // A blacklisted device is not on this screen at all — the Settings screen is where
            // it can be found and let back in.
            blockedUuids = blockedDevices().mapTo(mutableSetOf()) { it.uuid }
            uuids.removeAll(blockedUuids)
            val ownAddresses = LanScanner.localIpv4Addresses()

            val rows = uuids.mapNotNull { uuid ->
                val discovered = devices.firstOrNull { it.uuid == uuid }
                val record = pairedByUuid[uuid]
                if (BuildConfig.DEBUG && record == null && discovered?.platform == "windows" &&
                    !discovered.supportsCastState) return@mapNotNull null
                if ((discovered?.ipAddress ?: record?.lastIp) in ownAddresses) return@mapNotNull null
                val connected = record != null && meshPeerUuid == uuid &&
                    meshSession?.state == MeshSessionState.CONNECTED
                DeviceRow(
                    uuid = uuid,
                    name = discovered?.name ?: record?.name ?: uuid,
                    isOnline = peerPresence.online(uuid, discovered != null, connected,
                        android.os.SystemClock.elapsedRealtime()),
                    isPaired = record != null,
                    isConnectedNow = connected,
                    isConnecting = connectingUuid == uuid,
                    ipAddress = discovered?.ipAddress ?: record?.lastIp ?: "",
                    port = discovered?.port ?: if (record?.lastIp?.isNotBlank() == true) 59330 else 0,
                    supportsCast = connected || discovered?.let {
                        it.supportsCastReceiver || (it.platform == "windows" && it.supportsCast)
                    } == true,
                    isTelevision = discovered?.platform == "android-tv" ||
                        (discovered == null && deviceRows.firstOrNull { it.uuid == uuid }?.isTelevision == true),
                    isPhone = discovered?.platform == "android" ||
                        (discovered == null && deviceRows.firstOrNull { it.uuid == uuid }?.isPhone == true)
                )
            }.sortedBy { it.name.lowercase() }

            deviceRows = rows
            devicesFragment()?.renderDeviceList()
            deviceFragment()?.refreshConnectionState()
        }
    }

    /** The peer's listening endpoint as currently advertised over mDNS, if seen. */
    private fun resolvePeerEndpoint(peerUuid: String, fallback: Pair<String, Int>): Pair<String, Int> =
        devices.firstOrNull { it.uuid == peerUuid }?.let { it.ipAddress to it.port } ?: fallback

    // Pairing --------------------------------------------------------------------------------

    private suspend fun handleIncoming(session: PairingSession) {
        val uuid = selfUuid ?: return
        if (pairingInFlight) return // busy: the loop closes this session; peer sees a failure
        setPairingInFlight(true)
        pendingIncomingSession = session
        try {
            val outcome = session.run(uuid, selfName, dao(), this, isBlocked = ::isDeviceBlocked)
            val peerName = outcome.peerName ?: session.peerIp
            if (outcome.result == PairingResult.PROBED && outcome.detail == "Trusted.")
                outcome.peerUuid?.let { peerPresence.seen(it, android.os.SystemClock.elapsedRealtime()) }
            // PairingSession.run only returns RECONNECTED after the peer's certificate already
            // matched our trust record, so it is always a background reconnect of an
            // already-paired device, never a new pairing. Report it quietly (status text only),
            // the same way our own outgoing background reconnect does, instead of a toast on
            // every network blip. (Previously this also required meshSession/meshPeerUuid to
            // already point at this peer, which missed the reconnect right after an app restart
            // — and any other case where that bookkeeping lagged behind reality — showing the
            // toast every single time the peer reconnected in a loop.)
            if (outcome.result != PairingResult.PROBED && outcome.result != PairingResult.RECONNECTED) setStatus(when (outcome.result) {
                PairingResult.PAIRED -> "Paired with $peerName."
                PairingResult.RECONNECTED -> "Reconnected to $peerName (trusted)."
                PairingResult.CONNECTION_FAILED -> "Connection failed: ${outcome.detail}"
                PairingResult.PAIRING_FAILED -> "Pairing failed: ${outcome.detail}"
                PairingResult.PROBED -> ""
            })
            if (outcome.result == PairingResult.PAIRED || outcome.result == PairingResult.RECONNECTED) {
                val peerUuid = outcome.peerUuid!!
                if (meshSession?.state == MeshSessionState.CONNECTED && meshPeerUuid != peerUuid &&
                    !session.peerRequestedManualConnect) {
                    DebugLog.write("Ignoring background reconnect from $peerName while connected to $meshPeerName")
                    // This is intentional, not a network failure. Tell the rejected peer
                    // to stop reconnecting without replacing the active TV session.
                    val rejected = session.detachTransport()
                    withContext(Dispatchers.IO) {
                        try { MeshMessage.write(rejected.output, Goodbye) }
                        catch (_: Exception) { /* best effort */ }
                        finally {
                            runCatching { rejected.socket.soTimeout = 1_000 }
                            runCatching { rejected.socket.close() }
                        }
                    }
                    return
                }
                // The accepted socket came from the peer's ephemeral port, so its listening
                // endpoint (needed to reconnect later) comes from mDNS when we have it.
                val endpoint = resolvePeerEndpoint(peerUuid, session.peerIp to 0)
                attachMeshSession(session, peerUuid, peerName, endpoint)
                // Only a first-time pairing auto-opens a tab — a silent background/manual
                // reconnect to an already-paired device must not pop UI on its own.
                if (outcome.result == PairingResult.PAIRED) openDevicePage(peerUuid, peerName)
            }
        } finally {
            setPairingInFlight(false)
            pendingIncomingSession = null
            pendingPinDialog?.dismiss()
            pendingPinDialog = null
            rebuildDeviceRows()
        }
    }

    /** Pair button on an unpaired row: first-time pairing, dialer side, asymmetric PIN entry. */
    /** Aborts an outgoing attempt still in flight (the row's switch flicked back off). Closing
     * the socket is what stops it: run() fails, and connectOrPair's finally clears the
     * Connecting state. Same mechanism as the Cancel button on the first-time pairing dialog. */
    internal fun cancelPendingConnect() {
        pendingDialerSession?.close()
    }

    internal fun pairDevice(uuid: String) = connectOrPair(uuid, isFirstTimePair = true)

    /** Connect button on an already-paired row: certificate-authenticated, no extra prompt. */
    internal fun connectDevice(uuid: String) = connectOrPair(uuid, isFirstTimePair = false)

    /** Keep same-LAN Mesh traffic on its physical link when a VPN owns the default route. */
    private fun localNetworkFor(ip: String): Network? {
        val target = runCatching { InetAddress.getByName(ip) }.getOrNull() ?: return null
        val manager = getSystemService(ConnectivityManager::class.java)
        return manager.allNetworks.firstOrNull { network ->
            manager.getNetworkCapabilities(network)
                ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) == true &&
                manager.getLinkProperties(network)?.routes?.any { route ->
                    !route.isDefaultRoute && route.matches(target)
                } == true
        }
    }

    private fun connectionError(error: Exception): String {
        val manager = getSystemService(ConnectivityManager::class.java)
        val vpnActive = manager.getNetworkCapabilities(manager.activeNetwork)
            ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        val permissionDenied = generateSequence<Throwable>(error) { it.cause }.any { cause ->
            cause.message?.let { "EPERM" in it || "Operation not permitted" in it } == true
        }
        return if (vpnActive && permissionDenied) getString(R.string.vpn_blocks_local_network)
            else "Connection failed: ${error.message ?: error.javaClass.simpleName}"
    }

    /**
     * Shared by [pairDevice] and [connectDevice]: both are the dialer side of a manual,
     * human-initiated Connect. The manual intent byte remains for older peers;
     * updated peers silently accept mutually trusted certificates.
     */
    private fun connectOrPair(uuid: String, isFirstTimePair: Boolean) {
        val id = identity ?: return
        val self = selfUuid ?: return
        if (pairingInFlight) return
        val row = deviceRows.firstOrNull { it.uuid == uuid } ?: return
        if (row.port <= 0) {
            setStatus("Device address unavailable. Refresh devices and try again.")
            return
        }
        setPairingInFlight(true)
        connectingUuid = uuid
        rebuildDeviceRows()
        lifecycleScope.launch {
            if (isFirstTimePair) {
                // Nothing to show yet: the dialer never sees the PIN until the listener
                // approves (see enterPin below), which replaces this placeholder.
                pendingConnectingDialog = PinConfirmDialog.showConnecting(this@MainActivity, row.name) {
                    pendingDialerSession?.close()
                }
            }
            try {
                val session = try {
                    PairingSession.connect(id, row.ipAddress, row.port,
                        network = localNetworkFor(row.ipAddress))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    setStatus(connectionError(e))
                    return@launch
                }
                pendingDialerSession = session
                // On success the transport is detached into a MeshSession, which makes use{}'s
                // close a no-op; on every other outcome it closes the socket as before.
                session.use {
                    val outcome = it.run(self, selfName, dao(), this@MainActivity, isManualConnect = true,
                        isBlocked = ::isDeviceBlocked)
                    val peerName = outcome.peerName ?: row.name
                    // No success dialog by design — the row's own Connected/greyed state is the
                    // confirmation; only failures get a status-line message.
                    when (outcome.result) {
                        PairingResult.PAIRED, PairingResult.RECONNECTED -> {
                            attachMeshSession(it, outcome.peerUuid!!, peerName, row.ipAddress to row.port)
                            if (outcome.result == PairingResult.PAIRED) openDevicePage(outcome.peerUuid, peerName)
                        }
                        PairingResult.CONNECTION_FAILED -> setStatus("Connection failed: ${outcome.detail}")
                        PairingResult.PAIRING_FAILED -> setStatus("Pairing failed: ${outcome.detail}")
                        PairingResult.PROBED -> Unit
                    }
                }
            } finally {
                pendingConnectingDialog?.dismiss()
                pendingConnectingDialog = null
                pendingDialerSession = null
                connectingUuid = null
                setPairingInFlight(false)
                rebuildDeviceRows()
            }
        }
    }

    /** ✕ button on a paired row: removes the local trust record only — no network notification
     * to the peer (see PairedDeviceDao.deleteByUuid). Disconnects first if currently connected
     * to this device. */
    internal fun unpairDevice(uuid: String) {
        val row = deviceRows.firstOrNull { it.uuid == uuid } ?: return
        lifecycleScope.launch {
            val confirmed = PinConfirmDialog.show(
                this@MainActivity, "Unpair", "Remove pairing with ${row.name}?", "Unpair", "Cancel")
            if (!confirmed) return@launch
            if (meshPeerUuid == uuid) disconnectMeshSession()
            try {
                dao().deleteByUuid(uuid)
                chatMessageDao().deleteForPeer(uuid)
                forgetSharing(uuid)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Best effort; the row simply stays paired if this failed.
            }
            // Nothing meaningful left to show for this device; back to the list, a re-pair
            // opens its page fresh.
            if (deviceFragment()?.peerUuid == uuid) openDevicesPage()
            rebuildDeviceRows()
        }
    }

    private fun dao() = MeshDatabase.getInstance(this).pairedDeviceDao()

    private fun blockedDao() = MeshDatabase.getInstance(this).blockedDeviceDao()

    internal fun isBlockedInList(row: DeviceRow): Boolean =
        row.uuid in blockedUuids || (row.ipAddress.isNotBlank() && "lan:${row.ipAddress}" in blockedUuids)

    /** Whether this device is blacklisted. Passed into every pairing attempt, incoming and
     * outgoing, so a blocked peer is hung up on as soon as it says who it is. */
    private suspend fun isDeviceBlocked(uuid: String): Boolean =
        try { blockedDao().isBlocked(uuid) } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }

    /** Blocks the device, after confirmation: the live session (or the attempt still being made)
     * ends, the pairing and the chat go the way [unpairDevice] takes them, and the device drops
     * off the Devices screen until it is let back in from Settings. */
    internal fun blacklistDevice(row: DeviceRow) {
        val uuid = if (!row.hasMesh && row.ipAddress.isNotBlank()) "lan:${row.ipAddress}" else row.uuid
        lifecycleScope.launch {
            val confirmed = PinConfirmDialog.show(
                this@MainActivity, "Blacklist",
                "Block ${row.name}? It leaves the device list and its connections are refused.",
                "Block", "Cancel")
            if (!confirmed) return@launch
            if (row.isConnecting) cancelPendingConnect()
            if (meshPeerUuid == uuid) disconnectMeshSession()
            try {
                dao().deleteByUuid(uuid)
                chatMessageDao().deleteForPeer(uuid)
                blockedDao().upsert(BlockedDevice(uuid, row.name, System.currentTimeMillis()))
                forgetSharing(uuid)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Best effort; the device simply stays listed if this failed.
            }
            if (deviceFragment()?.peerUuid == uuid) openDevicesPage()
            rebuildDeviceRows()
            settingsFragment()?.renderBlockedList()
        }
    }

    /** Settings screen: the blacklist, newest name order, for [SettingsFragment]. */
    internal suspend fun blockedDevices(): List<BlockedDevice> =
        try { blockedDao().all() } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            emptyList()
        }

    /** Settings screen: lets a blocked device back in. It comes back as an ordinary unpaired
     * device — blocking dropped the pairing, so the two have to pair again. */
    internal fun unblockDevice(uuid: String) {
        lifecycleScope.launch {
            try { blockedDao().deleteByUuid(uuid) } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@launch
            }
            settingsFragment()?.renderBlockedList()
            rebuildDeviceRows()
        }
    }

    // Mesh session lifecycle -----------------------------------------------------------------

    internal fun currentMeshSession(): MeshSession? = meshSession

    /** Name of the peer the current mesh session is with (as reported in its last handshake). */
    internal fun peerDisplayName(): String = meshPeerName ?: meshPeerUuid ?: "Unknown device"

    /**
     * Closes the current mesh session on purpose and stops the reconnect loop. No further
     * background reconnect happens for this peer until the user reconnects (Connect, or an
     * incoming trusted-reconnect from the peer).
     */
    internal fun disconnectMeshSession() {
        val session = meshSession ?: return
        stopFolderMirror()
        stopCast("The connection to the device ended.")
        userDisconnected = true
        clipboardPeer?.close(); clipboardPeer = null
        controlPeer?.close(); controlPeer = null
        explorerPeer?.close(); explorerPeer = null
        meshSession = null
        meshReconnectTarget = null
        setStatus("Not connected")
        rebuildDeviceRows()
        meshPeerUuid?.let(::refreshSharedTab)
        MeshConnectionService.stop(this)
        lifecycleScope.launch {
            // Best-effort: tells the peer this is intentional, so its own reconnect loop stops
            // too instead of dialing back in later and silently undoing the disconnect. If this
            // never arrives (peer already gone), the peer's own idle timeout notices the drop
            // regardless.
            withContext(Dispatchers.IO) {
                try { withTimeout(2_000) { session.send(Goodbye) } } catch (e: Exception) { /* best effort */ }
                session.close() // cancels its loops without firing onStateChanged
            }
        }
    }

    /** The peer disconnected on purpose (sent [Goodbye]): stop trying to reconnect to them
     * until the user reconnects, same as our own disconnectMeshSession(). */
    private fun onPeerGoodbye(session: MeshSession) {
        if (session !== meshSession) return // a replaced/closed session
        stopFolderMirror()
        stopCast("The connection to the device ended.", notifyPeer = false)
        userDisconnected = true
        clipboardPeer?.close(); clipboardPeer = null
        controlPeer?.close(); controlPeer = null
        explorerPeer?.close(); explorerPeer = null
        meshSession = null
        meshReconnectTarget = null
        setStatus("Disconnected by $meshPeerName")
        rebuildDeviceRows()
        MeshConnectionService.stop(this)
        session.close()
    }

    /**
     * Takes over [session]'s authenticated transport as the new [MeshSession], replacing (and
     * closing) any previous one. Messages the old session queued while it was disconnected are
     * drained and re-sent over the new one when it is the same peer, so nothing copied during an
     * outage is lost. Callers hold [pairingInFlight], so two attaches never interleave.
     */
    private suspend fun attachMeshSession(
        session: PairingSession,
        peerUuid: String,
        peerName: String,
        peerEndpoint: Pair<String, Int>
    ) {
        val sharedStore = runCatching {
            ExplorerStorage.sharedStore(this, deviceName,
                sharingEnabled(peerUuid) && ExplorerStorage.permitted(this))
        }.getOrElse {
            DebugLog.write("Shared folder unavailable during connect: ${it.message}")
            getSharedPreferences("mesh_sharing", MODE_PRIVATE).edit().putBoolean("own_$peerUuid", false).apply()
            ExplorerStore(emptyList())
        }
        val transport = session.detachTransport()
        val previous = meshSession
        val previousPeerUuid = meshPeerUuid
        if (receivingId != null) stopReceiving("The control connection was replaced.")
        if (castPeerUuid != null && castPeerUuid != peerUuid)
            stopCast("Connected to another device.")

        // Handlers go into fromTransport itself so they are attached before its read loop
        // starts: a clip the peer sends right after reconnecting can never hit a missing handler.
        // The state handler only reads `current` once on Main, which is after this (Main) method
        // has assigned it below, before its first suspension point.
        lateinit var current: MeshSession
        val earlyGate = Any()
        val earlyMessages = ArrayDeque<MeshMessage>()
        var ready = false
        current = MeshSession.fromTransport(transport, peerUuid, peerEndpoint.first, peerEndpoint.second,
            onMessageReceived = { message ->
                synchronized(earlyGate) {
                    if (!ready) earlyMessages.addLast(message)
                    else onMeshMessageReceived(message, peerUuid, peerName, current)
                }
            },
            onStateChanged = { state ->
                // lifecycleScope: dropped once the Activity is destroyed.
                lifecycleScope.launch(Dispatchers.Main) { onMeshSessionStateChanged(current, state) }
            })
        meshSession = current
        clipboardPeer?.close()
        controlPeer?.close()
        clipboardPeer = ClipboardPeer({ packet -> withContext(Dispatchers.IO) { current.send(ClipboardMessage(packet)) } }) {
            if (!hasWindowFocus()) throw java.io.IOException("Open Mesh on the phone, then request its clipboard again.")
            val manager = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            val clip = manager.primaryClip
            if (clip == null || clip.itemCount == 0) throw java.io.IOException("Clipboard is empty.")
            clip.getItemAt(0).text?.toString() ?: throw java.io.IOException("Clipboard is not text.")
        }
        controlPeer = ControlPeer { packet -> withContext(Dispatchers.IO) { current.send(ControlMessage(packet)) } }
        explorerPeer?.close()
        explorerPeer = ExplorerPeer(sharedStore) {
            packet -> current.send(ExplorerMessage(packet))
        }
        meshPeerUuid = peerUuid
        meshPeerName = peerName
        meshPeerEndpoint = peerEndpoint
        meshTrustLostSession = null // only ever refers to a session this one has just replaced
        userDisconnected = false // a live session now exists; a later drop should reconnect again
        meshSessionAttachedAt = System.currentTimeMillis()
        synchronized(earlyGate) {
            while (earlyMessages.isNotEmpty())
                onMeshMessageReceived(earlyMessages.removeFirst(), peerUuid, peerName, current)
            ready = true
        }
        setStatus("Connected to $peerName")
        rebuildDeviceRows()
        refreshSharedTab(peerUuid)
        // Keeps this process at foreground importance so backgrounding the app (MIUI and
        // other aggressive battery managers especially) doesn't freeze it or cut its network
        // access mid-session.
        MeshConnectionService.start(this, peerName)
        startFolderMirror()

        val syncEntries = loadChatHistory(peerUuid).map { ChatSyncEntry(it.msgId, it.senderUuid, it.timestamp, it.text) }
        withContext(Dispatchers.IO) {
            try { current.send(ChatHistorySync(syncEntries)) } catch (e: Exception) { /* best effort */ }
            if (peerUuid in shareStatePeers || devices.any { it.uuid == peerUuid && it.supportsShareState })
                try { current.send(ShareState(sharingEnabled(peerUuid))) } catch (e: Exception) { /* best effort */ }
        }
        sendCastState()

        if (previous == null) return
        // Close first so the old session cannot accept anything more, then drain (which waits
        // for any in-flight send on it to settle). Only carry clipboard data over to the same
        // peer: content copied while linked to one device must not leak to a different one.
        val pending = withContext(Dispatchers.IO) {
            if (previousPeerUuid != peerUuid) {
                try { withTimeout(2_000) { previous.send(Goodbye) } }
                catch (_: Exception) { /* best effort */ }
            }
            previous.close()
            previous.drainPendingSends()
        }
        if (previousPeerUuid != peerUuid) return
        for (message in pending) {
            // MeshSession.send writes to the socket on the calling thread: keep it off Main.
            // If this session drops too, send() queues the message again, in order.
            withContext(Dispatchers.IO) { current.send(message) }
        }
    }

    private fun onMeshSessionStateChanged(session: MeshSession, state: MeshSessionState) {
        if (session !== meshSession) return // a replaced/closed session
        if (session === meshTrustLostSession) return // keep "Re-pairing required"
        val name = peerDisplayName()
        setStatus(when (state) {
            MeshSessionState.CONNECTED -> "Connected to $name"
            MeshSessionState.RECONNECTING -> "Reconnecting to $name..."
            MeshSessionState.DISCONNECTED -> "Disconnected from $name"
        })
        rebuildDeviceRows()
        meshPeerUuid?.let(::refreshSharedTab)
        // The independent media connection and projection survive a transient control outage.
        // Explicit Disconnect/Goodbye, revoked consent and activity destruction still stop it.
        if (state == MeshSessionState.DISCONNECTED) {
            if (pendingCastOffer?.session === session) pendingCastOffer = null
            stopFolderMirror()
            stopReceiving("The control connection ended. Start casting again.", notifyPeer = false)
            refreshCastControls()
            clipboardPeer?.close(); clipboardPeer = null
            controlPeer?.close(); controlPeer = null
            explorerPeer?.close(); explorerPeer = null; ensureMeshReconnect(session)
        }
    }

    /**
     * Makes sure a reconnect loop is working on [session]. At most one loop runs; if one is
     * already running (possibly still asleep in backoff for an older, since-replaced session)
     * it is retargeted to this session and picks it up when it wakes.
     */
    private fun ensureMeshReconnect(session: MeshSession) {
        if (userDisconnected) return // the user closed this on purpose; wait for them to reconnect
        val loopRunning = meshReconnectTarget != null
        meshReconnectTarget = session
        if (!loopRunning) lifecycleScope.launch { runMeshReconnectLoop() }
    }

    /** A current session that is down and still worth reconnecting. */
    private fun needsMeshReconnect(session: MeshSession?): Boolean =
        session != null && session.state != MeshSessionState.CONNECTED &&
            session !== meshTrustLostSession && !userDisconnected

    /**
     * UI-level reconnect orchestration (mirrors Windows' RunMeshReconnectLoopAsync).
     * [MeshSession] only probes TCP reachability; re-establishing a usable channel needs a fresh
     * TLS connection plus the trusted-reconnect handshake (identity + mutual trust, no PIN),
     * which needs our identity and paired-device store. Runs on Main, so every check-then-act
     * below is atomic with respect to the state handler and the accept loop.
     *
     * The loop keeps going until the current [meshSession] is healthy. Before every sleep and
     * after every wake/attempt it re-decides what to work on: a newer target set by
     * [ensureMeshReconnect], or — if its target was replaced (e.g. the peer reconnected to us) —
     * whatever session is current now, if that one is itself down. So a session that drops while
     * a loop for an older one is asleep is never left without a reconnect attempt.
     *
     * Only the side whose UUID sorts lower dials straight away (see [ReconnectPolicy]); a peer
     * whose trust check fails stops the loop for good.
     */
    private suspend fun runMeshReconnectLoop() {
        var target: MeshSession? = null
        var attempt = 0
        try {
            while (true) {
                if (target !== meshReconnectTarget) {
                    target = meshReconnectTarget // retargeted by a newer disconnect
                    // Only treat this as a fresh problem (reset backoff) if the session we're
                    // now chasing had actually been up for a while. A session that flapped —
                    // connected and died again within FLAP_RESET_THRESHOLD_MS — is the same
                    // ongoing episode; keep escalating, or a flaky link causes a 1 s-interval
                    // reconnect storm that never slows down.
                    if (System.currentTimeMillis() - meshSessionAttachedAt > ReconnectPolicy.FLAP_RESET_THRESHOLD_MS) {
                        attempt = 0
                    }
                }
                if (meshSession !== target) {
                    // Replaced while we were asleep or attempting. Adopt the replacement if it is
                    // down too; otherwise there is nothing left to do.
                    if (!needsMeshReconnect(meshSession)) return
                    target = meshSession
                    meshReconnectTarget = target
                    if (System.currentTimeMillis() - meshSessionAttachedAt > ReconnectPolicy.FLAP_RESET_THRESHOLD_MS) {
                        attempt = 0
                    }
                }
                if (!needsMeshReconnect(target)) return

                val self = selfUuid ?: return
                val peerUuid = meshPeerUuid ?: return
                val peerName = peerDisplayName()
                val isDialer = ReconnectPolicy.isDialer(self, peerUuid)
                val delayMs = ReconnectPolicy.delayBeforeAttemptMs(isDialer, attempt)
                attempt++
                delay(delayMs) // cancelled with lifecycleScope when the Activity is destroyed

                // Anything may have changed while asleep: re-decide before dialing.
                if (target !== meshReconnectTarget || meshSession !== target) continue
                if (pairingInFlight) continue // a user/incoming pairing owns the floor; retry later

                // Re-resolve every attempt: mDNS updates the peer's IP/port if it restarted or
                // moved networks; otherwise fall back to the last endpoint we connected through.
                val (ip, port) = resolvePeerEndpoint(peerUuid, meshPeerEndpoint)
                if (port <= 0) continue // listening port not known yet (incoming-only peer)

                setPairingInFlight(true)
                val result = try {
                    tryTrustedReconnect(peerUuid, peerName, ip, port)
                } finally {
                    setPairingInFlight(false)
                }

                if (result == ReconnectAttemptResult.TRUST_LOST && meshSession === target) {
                    // The peer answered as itself but the trust check failed (certificate changed,
                    // or either side removed the pairing). No amount of retrying fixes that, so
                    // this is the one background outcome worth interrupting the user for.
                    meshTrustLostSession = target
                    val text = "$peerName is no longer trusted (certificate changed or pairing removed). " +
                        "Press Connect to pair again."
                    setStatus(text)
                    rebuildDeviceRows()
                    Toast.makeText(this, text, Toast.LENGTH_LONG).show()
                }
                // RECONNECTED / TRUST_LOST / FAILED: the checks at the top decide whether to stop.
            }
        } finally {
            meshReconnectTarget = null
        }
    }

    /**
     * One silent trusted-reconnect attempt: connect, exchange identities, and proceed only if
     * the peer is the expected one and both sides still trust each other. Never prompts the user
     * — a peer that is no longer trusted needs an explicit re-pair via the Connect button.
     * Returns [ReconnectAttemptResult.TRUST_LOST] only when the expected peer answered but trust
     * failed on either side (permanent); network errors, a busy peer or a different device on
     * that endpoint are [ReconnectAttemptResult.FAILED] (worth retrying).
     */
    private suspend fun tryTrustedReconnect(
        peerUuid: String,
        peerName: String,
        ip: String,
        port: Int
    ): ReconnectAttemptResult {
        val id = identity ?: return ReconnectAttemptResult.FAILED
        val uuid = selfUuid ?: return ReconnectAttemptResult.FAILED
        val session = try {
            PairingSession.connect(id, ip, port, network = localNetworkFor(ip))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return ReconnectAttemptResult.FAILED
        }

        session.use {
            try {
                it.exchangeIdentity(uuid, selfName)
                // Keeps the wire protocol in sync with PairingSession.run, which reads this same
                // step right after exchangeIdentity. This path drives the protocol manually (it
                // never calls run()) because a background reconnect must stay completely silent
                // — false here means "not a manual Connect", so the listener never prompts.
                it.exchangeManualIntent(isManualConnect = false)
                // Someone else now on that IP:port (e.g. DHCP reuse): not our peer, keep trying.
                if (it.peerUuid != peerUuid) return ReconnectAttemptResult.FAILED
                // Our peer, but its certificate no longer matches our record (or the record is gone).
                if (!it.isPeerTrusted(dao(), peerUuid)) return ReconnectAttemptResult.TRUST_LOST
                // exchangeTrust returns false only if the peer explicitly answered "not trusted";
                // a busy/closed peer throws instead and lands in the catch below.
                if (!it.exchangeTrust(localTrustsPeer = true)) return ReconnectAttemptResult.TRUST_LOST
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return ReconnectAttemptResult.FAILED
            }

            // Same bookkeeping PairingSession.run does on a trusted reconnect.
            val name = it.peerName ?: peerName
            try {
                dao().findByUuid(peerUuid)?.let { record ->
                    dao().upsert(record.copy(name = name, lastIp = it.peerIp))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Bookkeeping only; the channel is authenticated and usable regardless.
            }

            attachMeshSession(it, peerUuid, name, ip to port)
            setStatus("Reconnected to $name (trusted).")
            return ReconnectAttemptResult.RECONNECTED
        }
    }

    /** MeshSession.close() closes its TLS socket inline (network I/O): never do that on Main. */
    private fun closeInBackground(session: MeshSession) {
        Thread({ session.close() }, "mesh-session-close").apply { isDaemon = true }.start()
    }

    // Chat -------------------------------------------------------------------------------------

    private fun chatMessageDao(): ChatMessageDao = MeshDatabase.getInstance(this).chatMessageDao()

    /** True while [peerUuid] is the one single peer currently connected — tabs are just views
     * (see the device-tabs design: only Connect on the Devices tab changes this). */
    internal fun isActivePeer(peerUuid: String): Boolean =
        meshPeerUuid == peerUuid && meshSession?.state == MeshSessionState.CONNECTED

    internal suspend fun loadChatHistory(peerUuid: String): List<ChatMessage> = try {
        chatMessageDao().getAllForPeer(peerUuid)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        setStatus("Could not load chat history: ${e.message}")
        emptyList()
    }

    /** Send button: stores the message locally, re-renders, then pushes it to the peer. Only
     * called while [peerUuid] is active — [ChatFragment] disables Send otherwise. */
    internal fun sendChatMessage(peerUuid: String, text: String) {
        if (text.isEmpty()) return
        if (text.length > MAX_CHAT_TEXT_LENGTH) {
            Toast.makeText(this, "Message too long", Toast.LENGTH_LONG).show()
            return
        }
        val session = meshSession?.takeIf { meshPeerUuid == peerUuid } ?: return
        val selfId = selfUuid ?: return
        lifecycleScope.launch {
            val id = UUID.randomUUID().toString()
            val timestamp = System.currentTimeMillis()
            val message = ChatMessage(
                msgId = id, peerUuid = peerUuid, senderUuid = selfId, senderLabel = selfName,
                text = text, timestamp = timestamp)
            try {
                chatMessageDao().insertAndEvict(message)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                setStatus("Could not save chat message: ${e.message}")
                return@launch
            }
            notifyChatChanged(peerUuid)
            withContext(Dispatchers.IO) { session.send(ChatSend(id, timestamp, text)) }
        }
    }

    /** Edits one of our own already-sent messages. Always applied locally; also sent live to the
     * peer if they're the one currently connected (an edit made while that peer is offline never
     * gets retried/queued). */
    internal fun editChatMessage(peerUuid: String, msgId: String, newText: String) {
        if (newText.isEmpty() || newText.length > MAX_CHAT_TEXT_LENGTH) return
        lifecycleScope.launch {
            try {
                chatMessageDao().updateText(peerUuid, msgId, newText)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                setStatus("Could not edit chat message: ${e.message}")
                return@launch
            }
            notifyChatChanged(peerUuid)
            val session = meshSession?.takeIf { meshPeerUuid == peerUuid } ?: return@launch
            withContext(Dispatchers.IO) { session.send(ChatEdit(msgId, newText)) }
        }
    }

    /** Deletes one of our own already-sent messages. Same best-effort delivery caveat as
     * [editChatMessage]. */
    internal fun deleteChatMessage(peerUuid: String, msgId: String) {
        lifecycleScope.launch {
            try {
                chatMessageDao().deleteMessage(peerUuid, msgId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                setStatus("Could not delete chat message: ${e.message}")
                return@launch
            }
            notifyChatChanged(peerUuid)
            val session = meshSession?.takeIf { meshPeerUuid == peerUuid } ?: return@launch
            withContext(Dispatchers.IO) { session.send(ChatDelete(msgId)) }
        }
    }

    internal suspend fun takeClipboard(uuid: String) {
        val session = meshSession
        val peer = clipboardPeer
        if (session?.state != MeshSessionState.CONNECTED || uuid != meshPeerUuid || peer == null)
            throw java.io.IOException("Connect to this device first.")
        if (devices.firstOrNull { it.uuid == uuid }?.supportsClipboard != true)
            throw java.io.IOException("Refresh devices and update Mesh on both devices to use clipboard sharing.")
        val text = peer.request()
        if (session !== meshSession || !hasWindowFocus())
            throw java.io.IOException("Device or focus changed. Request the clipboard again.")
        val manager = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        manager.setPrimaryClip(ClipData.newPlainText("Mesh", text))
    }

    internal suspend fun remoteCommand(uuid: String, op: Int, text: String = "", arg: String = "",
        number: Long = 0): ControlPacket {
        val peer = controlPeer ?: throw java.io.IOException("Connect to this PC first.")
        if (uuid != meshPeerUuid || meshSession?.state != MeshSessionState.CONNECTED)
            throw java.io.IOException("Connect to this PC first.")
        return peer.request(op, text, arg, number)
    }

    internal fun copyTextToClipboard(text: String) {
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("mesh", text))
    }

    // Casting -------------------------------------------------------------------------------

    // One cast at a time, always ours to the connected peer: the phone is the sender, the PC
    // the receiver. Everything below is torn down together by stopCast().
    private var castId: String? = null
    private var castPeerUuid: String? = null
    private var castConsent: Intent? = null
    @Volatile private var castReady: CastReady? = null
    private var castProjection: MediaProjection? = null
    internal var castCapturePaused = false
        private set
    private var castChannel: CastSender? = null
    private var caster: ScreenCaster? = null
    private class WaitingCastWriter : CastFrameWriter {
        @Volatile private var closed = false
        override suspend fun writeFrame(frame: CastFrame) {
            if (closed) throw IOException("The receiver is ready for a new media connection.")
        }
        override fun close() { closed = true }
    }
    private var waitingCastWriter: WaitingCastWriter? = null
    private var googleStreamTarget: String? = null
    private var googleStreamHost: String? = null
    private var googleStreamSender: CastStreamingSender? = null
    private var googleStreamCaster: ScreenCaster? = null
    private var googleStreamProjection: MediaProjection? = null
    internal val googleScreenQuality: Int get() = getSharedPreferences("mesh_settings", MODE_PRIVATE)
        .getInt("google_screen_quality", 50)
    internal val googleScreenTurns: Int get() = getSharedPreferences("mesh_settings", MODE_PRIVATE)
        .getInt("google_screen_turns", 0) and 3
    internal var googleScreenAudioError = ""
        private set
    internal val googleScreenAudioAvailable: Boolean get() =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && googleStreamSender?.supportsAudio == true
    internal val googleScreenStreamReady: Boolean get() = googleStreamSender != null
    internal val googleScreenAudioEnabled: Boolean get() = googleStreamSender?.audioEnabled == true
    private val googleScreenConsentLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val consent = result.data
            if (result.resultCode != RESULT_OK || consent == null) {
                stopGoogleScreenCast("Screen sharing permission was not granted.")
                return@registerForActivityResult
            }
            val target = googleStreamTarget ?: return@registerForActivityResult
            CastService.start(this, displayDeviceRows.firstOrNull { it.uuid == target }?.name ?: "TV") { failure ->
                if (failure != null) stopGoogleScreenCast(failure)
                else if (googleStreamTarget == target) beginGoogleScreenCapture(target, consent)
            }
        }

    /** The settings both devices last agreed on, or null while no cast runs. The controls on the
     * device page render from this. */
    internal var castSettings: CastSettings? = null
        private set
    internal var castAudioError = ""
        private set

    private val castConsentLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val data = result.data
            if (result.resultCode != RESULT_OK || data == null) {
                stopCast("The phone did not allow sharing its screen.")
                return@registerForActivityResult
            }
            castConsent = data
            beginCastIfReady()
        }

    // The playback-capture API counts as recording, so the sound needs this. A refusal only
    // costs the audio: the picture keeps going.
    private val castAudioPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                if (googleStreamTarget != null) enableGoogleScreenAudio()
                else caster?.setAudioEnabled(true)
            }
            else {
                if (googleStreamTarget != null) googleScreenAudioError = "Permission to capture sound was denied."
                else castAudioError = "Permission to capture sound was denied."
                Toast.makeText(this, "Mesh may not capture this phone's sound", Toast.LENGTH_LONG).show()
                if (googleStreamTarget == null)
                    castSettings?.let { applyCastSettings(it.copy(audio = false), fromPeer = false) }
                refreshCastControls()
            }
        }

    /** True when the peer announced in its mDNS record that it understands casting. An older
     * build would close the connection on the cast messages, so it is never offered. */
    internal fun peerSupportsCast(uuid: String): Boolean =
        deviceRows.firstOrNull { it.uuid == uuid }?.supportsCast == true

    internal fun peerSupportsRemoteControl(uuid: String): Boolean =
        !isTelevision && devices.firstOrNull { it.uuid == uuid }?.let {
            it.platform == "windows" && it.supportsRemoteControl
        } == true

    /** True while our cast to [uuid] runs. */
    internal fun isCasting(uuid: String): Boolean = castPeerUuid == uuid && castId != null
    internal val meshMediaConnected: Boolean get() = castChannel?.isConnected == true

    internal data class OutgoingCast(val target: String, val technology: String, val kind: String)

    private var systemCastTarget: String? = null
    private var systemCastRequestedAt = 0L

    internal fun beginSystemCast(target: String) {
        systemCastTarget = target
        systemCastRequestedAt = System.currentTimeMillis()
        getSharedPreferences("mesh_settings", MODE_PRIVATE).edit()
            .putString("system_cast_target", target)
            .putLong("system_cast_requested_at", systemCastRequestedAt).apply()
    }
    internal fun cancelSystemCastLaunch() {
        systemCastTarget = null
        systemCastRequestedAt = 0L
        getSharedPreferences("mesh_settings", MODE_PRIVATE).edit()
            .remove("system_cast_target").remove("system_cast_requested_at").apply()
    }

    internal fun outgoingCast(): OutgoingCast? {
        if (castId != null && castPeerUuid != null)
            return OutgoingCast(castPeerUuid!!, getString(R.string.cast_tech_mesh), "mesh")
        googleStreamTarget?.let {
            return OutgoingCast(it, getString(R.string.cast_tech_google_screen), "google_stream")
        }
        if (!isTelevision) {
            if (SystemVideoRoutes(this) {}.hasActiveDisplay()) systemCastTarget?.let { target ->
                val route = displayDeviceRows.firstOrNull { it.uuid == target }
                return OutgoingCast(target,
                    getString(if (route?.googleCastRouteId != null) R.string.cast_tech_google_screen
                        else R.string.cast_tech_wireless), "system")
            }
            val cast = googleCast
            if (cast?.hasActiveMedia == true) cast.controller.selectedRouteId?.let { routeId ->
                val route = displayDeviceRows.firstOrNull { it.googleCastRouteId == routeId }
                return OutgoingCast(route?.uuid ?: "google-cast:$routeId",
                    getString(R.string.cast_tech_google_media), "media")
            }
        }
        return null
    }

    private val castDirections = mutableMapOf<String, Int>()
    private data class PendingCastOffer(val message: CastStart, val peerUuid: String,
        val peerName: String, val session: MeshSession)
    private var pendingCastOffer: PendingCastOffer? = null

    private fun sendCastState() {
        val session = meshSession?.takeIf { it.state == MeshSessionState.CONNECTED } ?: return
        val peerUuid = meshPeerUuid ?: return
        val outgoing = castId?.takeIf { castPeerUuid == peerUuid }.orEmpty()
        val supportsState = devices.any { it.uuid == peerUuid && it.supportsCastState }
        val message = if (supportsState) CastState(outgoing,
            receivingId?.takeIf { receivingPeerUuid == peerUuid }.orEmpty())
        else outgoing.takeIf { it.isNotEmpty() }?.let(::CastStart) ?: return
        lifecycleScope.launch(Dispatchers.IO) {
            if (session === meshSession) runCatching { session.send(message) }
        }
    }

    private suspend fun onCastStateReceived(state: CastState, peerUuid: String,
        peerName: String, session: MeshSession) {
        if (session !== meshSession || peerUuid != meshPeerUuid) return
        val announced = state.outgoingId
        if (announced.isEmpty()) {
            if (receivingPeerUuid == peerUuid) stopReceiving("", notifyPeer = false)
            if (pendingCastOffer?.peerUuid == peerUuid) {
                pendingCastOffer = null
                devicesFragment()?.renderDeviceList()
                refreshCastControls()
            }
            return
        }
        if (receivingId == announced && receivingSession === session ||
            pendingCastOffer?.let { it.message.castId == announced && it.session === session } == true) return
        if (receivingPeerUuid == peerUuid) stopReceiving("", notifyPeer = false)
        if (pendingCastOffer?.peerUuid == peerUuid) pendingCastOffer = null
        receiveCast(CastStart(announced), peerUuid, peerName, session)
    }

    /** A peer remains the sender while our local receiver is Off. */
    internal fun isPeerSharing(uuid: String): Boolean = isReceiving(uuid) ||
        pendingCastOffer?.let { it.peerUuid == uuid && it.session === meshSession &&
            it.session.state == MeshSessionState.CONNECTED } == true
    private val castDrafts = mutableMapOf<String, CastSettings>()
    private val incomingCastDrafts = mutableMapOf<String, CastSettings>()

    internal fun castDirection(peerUuid: String): Int = castDirections[peerUuid] ?: 1

    private var visibleReceiveTabPeer: String? = null

    /** TV reception is local opt-in: an offer never changes the current page. */
    internal fun setReceiveTabVisible(peerUuid: String, visible: Boolean) {
        if (!isTelevision) return
        if (visible) {
            visibleReceiveTabPeer = peerUuid
            if (castDirection(peerUuid) == 1) pendingCastOffer?.takeIf {
                it.peerUuid == peerUuid && it.session === meshSession
            }?.let { offer ->
                lifecycleScope.launch { receiveCast(offer.message, offer.peerUuid, offer.peerName, offer.session) }
            }
        } else if (visibleReceiveTabPeer == peerUuid) {
            visibleReceiveTabPeer = null
            suspendLocalReception(peerUuid)
        }
    }

    private fun suspendLocalReception(peerUuid: String) {
        if (receivingPeerUuid != peerUuid) return
        val id = receivingId
        val session = receivingSession
        if (id != null && session != null)
            pendingCastOffer = PendingCastOffer(CastStart(id), peerUuid, meshPeerName ?: peerUuid, session)
        stopReceiving("", notifyPeer = false)
    }

    internal fun setCastDirection(peerUuid: String, direction: Int) {
        if (direction !in 0..2) return
        if (castDirection(peerUuid) == direction) return
        castDirections[peerUuid] = direction
        if (direction != 2 && castPeerUuid == peerUuid) stopCast("Casting was turned off.")
        if (direction != 1) suspendLocalReception(peerUuid)
        if (direction == 1) pendingCastOffer?.takeIf { it.peerUuid == peerUuid &&
            it.session === meshSession }?.let { offer ->
            lifecycleScope.launch { receiveCast(offer.message, offer.peerUuid, offer.peerName, offer.session) }
        }
        refreshCastControls()
    }

    internal fun castDraft(peerUuid: String): CastSettings = castDrafts.getOrPut(peerUuid) {
        CastSettings(50, false, CastPlacement(CastPlacementMode.WINDOW, "", 0, 0,
            CastWindowSize.IN_APP, CastWindowSize.IN_APP), emptyList())
    }

    internal fun setCastDraft(peerUuid: String, settings: CastSettings) {
        castDrafts[peerUuid] = settings
        refreshCastControls()
    }

    internal fun incomingCastSettings(peerUuid: String): CastSettings =
        if (receivingPeerUuid == peerUuid && receivingSettings != null) receivingSettings!!
        else incomingCastDrafts.getOrPut(peerUuid) {
            val metrics = screenMetrics()
            CastSettings(50, false, CastPlacement(CastPlacementMode.WINDOW,
                "screen", 0, 0, CastWindowSize.IN_APP, CastWindowSize.IN_APP),
                listOf(CastMonitor("screen", "This screen", metrics.widthPixels,
                    metrics.heightPixels, true)))
        }

    internal fun updateIncomingCastSettings(peerUuid: String, settings: CastSettings) {
        if (receivingPeerUuid != peerUuid || receivingId == null) {
            incomingCastDrafts[peerUuid] = settings
            refreshCastControls()
            return
        }
        val previous = receivingSettings ?: return
        val allowedAudio = if (settings.audio != previous.audio)
            receiverDialog?.setSound(settings.audio, notify = false) ?: settings.audio
        else previous.audio
        val applied = settings.copy(audio = allowedAudio)
        receivingSettings = applied
        incomingCastDrafts[peerUuid] = applied
        receiverDialog?.renderSettings(applied)
        receiver?.audioEnabled = applied.audio
        receivingId?.let { sendReceiver(CastSettingsUpdate(it, applied)) }
        refreshCastControls()
    }

    internal fun stopOutgoingCast() {
        when (outgoingCast()?.kind) {
            "mesh" -> stopCast()
            "google_stream" -> stopGoogleScreenCast()
            "system" -> try {
                val routes = SystemVideoRoutes(this) {}
                if (routes.hasActiveDisplay()) {
                    routes.stopCasting()
                    cancelSystemCastLaunch()
                } else startActivity(Intent(Settings.ACTION_CAST_SETTINGS))
            } catch (_: IllegalStateException) {
                statusMessage = getString(R.string.system_cast_unavailable)
            } catch (_: SecurityException) {
                statusMessage = getString(R.string.system_cast_unavailable)
            }
            "media" -> googleCast?.controller?.stopPlayback()
        }
        devicesFragment()?.renderDeviceList()
        refreshCastControls()
    }

    internal fun startGoogleScreenCast(target: String, routeId: String) {
        if (outgoingCast() != null || isTelevision) return
        val route = googleCast?.controller?.routes?.firstOrNull { it.id == routeId }
        val host = route?.ipAddress?.ifBlank {
            displayDeviceRows.firstOrNull { it.uuid == target }?.ipAddress.orEmpty()
        }.orEmpty()
        if (host.isBlank()) {
            Toast.makeText(this, R.string.system_cast_unavailable, Toast.LENGTH_LONG).show()
            return
        }
        googleStreamTarget = target
        googleStreamHost = host
        googleScreenAudioError = ""
        refreshCastControls()
        val manager = getSystemService(MediaProjectionManager::class.java)
        googleScreenConsentLauncher.launch(if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        else manager.createScreenCaptureIntent())
    }

    private fun beginGoogleScreenCapture(target: String, consent: Intent) {
        lifecycleScope.launch {
            val projection = try {
                getSystemService(MediaProjectionManager::class.java)
                    .getMediaProjection(RESULT_OK, consent)
            } catch (failure: Exception) {
                stopGoogleScreenCast("Screen capture failed: ${failure.message}")
                return@launch
            } ?: run {
                stopGoogleScreenCast("Screen capture could not start.")
                return@launch
            }
            googleStreamProjection = projection
            val metrics = screenMetrics()
            val quality = googleScreenQuality
            val profile = GoogleCastProfile.forQuality(quality)
            val host = googleStreamHost ?: return@launch
            val sender = try {
                CastStreamingSender.connect(host, profile.width, profile.height, profile.frameRate) { reason ->
                    runOnUiThread { if (googleStreamTarget == target) stopGoogleScreenCast(reason) }
                }
            } catch (failure: Exception) {
                projection.stop()
                stopGoogleScreenCast("TV screen receiver failed: ${failure.message}")
                return@launch
            }
            if (googleStreamTarget != target) {
                sender.close(); projection.stop(); return@launch
            }
            googleStreamSender = sender
            val screenCaster = ScreenCaster(projection, sender, lifecycleScope, metrics.densityDpi,
                googleCastCanvas = true)
            screenCaster.onEnded = { reason ->
                runOnUiThread { if (googleStreamTarget == target) stopGoogleScreenCast(reason) }
            }
            screenCaster.onAudioFailed = { reason -> runOnUiThread {
                if (googleStreamTarget == target) {
                    googleScreenAudioError = reason
                    sender.audioEnabled = false
                    refreshCastControls()
                }
            } }
            sender.onPictureLoss = { screenCaster.requestKeyframe() }
            googleStreamCaster = screenCaster
            screenCaster.rotateGoogleCast(googleScreenTurns)
            screenCaster.start(quality, metrics.widthPixels, metrics.heightPixels)
            if (getSharedPreferences("mesh_settings", MODE_PRIVATE)
                    .getBoolean("google_screen_audio", true)) setGoogleScreenAudio(true)
            refreshCastControls()
        }
    }

    internal fun setGoogleScreenAudio(enabled: Boolean) {
        val sender = googleStreamSender ?: return
        if (!googleScreenAudioAvailable) {
            googleScreenAudioError = getString(R.string.cast_audio_unavailable)
            refreshCastControls()
            return
        }
        getSharedPreferences("mesh_settings", MODE_PRIVATE).edit()
            .putBoolean("google_screen_audio", enabled).apply()
        if (!enabled) {
            sender.audioEnabled = false
            googleStreamCaster?.setAudioEnabled(false)
        } else if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED) enableGoogleScreenAudio()
        else castAudioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        refreshCastControls()
    }

    internal fun setGoogleScreenQuality(quality: Int) {
        if (quality !in CastQualityTier.values) return
        if (quality == googleScreenQuality) return
        getSharedPreferences("mesh_settings", MODE_PRIVATE).edit()
            .putInt("google_screen_quality", quality).apply()
        googleStreamCaster?.applyQuality(quality)
        refreshCastControls()
    }

    internal fun rotateGoogleScreen() {
        val turns = (googleScreenTurns + 1) and 3
        getSharedPreferences("mesh_settings", MODE_PRIVATE).edit()
            .putInt("google_screen_turns", turns).apply()
        googleStreamCaster?.rotateGoogleCast(turns)
        refreshCastControls()
    }

    private fun enableGoogleScreenAudio() {
        val sender = googleStreamSender ?: return
        if (!googleScreenAudioAvailable) return
        googleScreenAudioError = ""
        sender.audioEnabled = true
        googleStreamCaster?.setAudioEnabled(true)
        refreshCastControls()
    }

    internal fun stopGoogleScreenCast(reason: String = "") {
        if (googleStreamTarget == null) return
        DebugLog.write("Google Cast stopped: ${reason.ifBlank { "requested by user" }}")
        googleStreamTarget = null
        googleStreamHost = null
        googleStreamCaster?.stop()
        googleStreamCaster = null
        googleStreamProjection?.let { runCatching { it.stop() } }
        googleStreamProjection = null
        googleStreamSender?.close()
        googleStreamSender = null
        CastService.stop(this)
        if (reason.isNotBlank()) {
            statusMessage = reason
            Toast.makeText(this, reason, Toast.LENGTH_LONG).show()
        }
        refreshCastControls()
    }

    /**
     * Starts a cast of this phone's screen to the connected peer: tells it we want to cast,
     * asks the user for the system's capture consent, and waits for both answers before the
     * encoder and the media plane come up (see [beginCastIfReady]).
     */
    internal fun startCast(peerUuid: String) {
        if (castDirection(peerUuid) != 2) return
        if (castId != null || isPeerSharing(peerUuid)) return
        val session = meshSession?.takeIf { meshPeerUuid == peerUuid } ?: return
        if (!peerSupportsCast(peerUuid)) return

        val id = UUID.randomUUID().toString()
        castId = id
        castCapturePaused = false
        castAudioError = ""
        castPeerUuid = peerUuid
        castConsent = null
        castReady = null
        refreshCastControls()

        lifecycleScope.launch {
            withContext(Dispatchers.IO) { runCatching { session.send(CastStart(id)) } }
        }

        val manager = getSystemService(MediaProjectionManager::class.java)
        // A single-app projection freezes when that app goes into the background and can be
        // revoked when the user opens a PDF viewer. Mesh screen casting always shares the
        // display, just like the Google Cast screen route above.
        castConsentLauncher.launch(if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        else manager.createScreenCaptureIntent())
    }

    /** Stops our cast, tells the peer why, and releases the encoder, the media plane and the
     * foreground service. Safe to call when no cast runs. */
    internal fun stopCast(reason: String = "The phone stopped the cast.", notifyPeer: Boolean = true) {
        stopReceiving(reason, notifyPeer)
        val id = castId ?: return
        DebugLog.write("stopCast: id=$id reason=$reason")
        val session = meshSession?.takeIf { meshPeerUuid == castPeerUuid }

        castId = null
        castCapturePaused = false
        castPeerUuid = null
        castConsent = null
        castReady = null
        castSettings = null

        caster?.stop()
        caster = null
        castProjection = null // ScreenCaster.stop() already released it
        runCatching { castChannel?.close() }
        castChannel = null
        waitingCastWriter?.close()
        waitingCastWriter = null
        CastService.stop(this)
        refreshCastControls()

        if (notifyPeer && session != null) lifecycleScope.launch {
            withContext(Dispatchers.IO) { runCatching { session.send(CastStop(id, reason)) } }
        }
    }

    /**
     * A control on this phone moved: apply the whole record here and send it to the peer. The
     * record is replicated whole on every change from whichever side made it, so there is
     * nothing to merge.
     */
    internal fun updateCastSettings(settings: CastSettings) = applyCastSettings(settings, fromPeer = false)

    private fun applyCastSettings(settings: CastSettings, fromPeer: Boolean) {
        val id = castId ?: return
        val previous = castSettings
        castSettings = settings

        if (previous?.quality != settings.quality) {
            caster?.applyQuality(settings.quality)
        }
        if (previous?.audio != settings.audio) applyCastAudio(settings.audio)

        refreshCastControls()

        if (!fromPeer) {
            val session = meshSession?.takeIf { meshPeerUuid == castPeerUuid } ?: return
            val accepted = castSettings ?: return
            lifecycleScope.launch {
                withContext(Dispatchers.IO) { runCatching { session.send(CastSettingsUpdate(id, accepted)) } }
            }
        }
    }

    private fun applyCastAudio(enabled: Boolean) {
        if (!enabled) {
            caster?.setAudioEnabled(false)
            return
        }
        castAudioError = ""
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            == PackageManager.PERMISSION_GRANTED
        ) {
            caster?.setAudioEnabled(true)
        } else {
            castAudioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    /** Both halves are in: the peer's media listener and the user's consent. Brings up the
     * foreground service (Android 14 and newer refuse a projection without one), the media
     * plane and the encoder. */
    private fun beginCastIfReady() {
        val id = castId ?: return
        val consent = castConsent ?: return
        val identityPair = identity ?: return
        val peerUuid = castPeerUuid ?: return
        if (caster != null) return

        // The projection may only be taken once this service is really in the foreground — see
        // CastService. Taking it earlier throws, and tearing the service down to recover from
        // that throw is what killed the app.
        CastService.start(this, peerDisplayName()) { failure ->
            if (failure != null) stopCast(failure)
            else if (castId == id) runCastPipeline(id, consent, identityPair, peerUuid)
        }
    }

    private fun runCastPipeline(
        id: String,
        consent: Intent,
        identityPair: Pair<X509Certificate, PrivateKey>,
        peerUuid: String
    ) {
        lifecycleScope.launch {
            val projection = try {
                getSystemService(MediaProjectionManager::class.java)
                    .getMediaProjection(RESULT_OK, consent)
            } catch (e: Exception) {
                stopCast("The phone could not start sharing its screen: ${e.message}")
                return@launch
            }
            if (projection == null) {
                stopCast("The phone could not start sharing its screen.")
                return@launch
            }
            castProjection = projection

            val endpoint = resolvePeerEndpoint(peerUuid, meshPeerEndpoint)
            val fingerprint = try { dao().findByUuid(peerUuid)?.fingerprint }
            catch (e: CancellationException) { projection.stop(); throw e }
            catch (_: Exception) { null }
            if (fingerprint == null) {
                projection.stop()
                stopCast("Pair the receiving device again before casting.")
                return@launch
            }
            val ready = castReady?.takeIf { it.castId == id }
            val channel: CastFrameWriter = if (ready != null) try {
                withContext(Dispatchers.IO) {
                    CastChannel.connect(identityPair, endpoint.first, ready.port, ready.token, fingerprint)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                WaitingCastWriter().also { waitingCastWriter = it }
            } else WaitingCastWriter().also { waitingCastWriter = it }
            if (castId != id) { // stopped while the channel was coming up
                runCatching { channel.close() }
                runCatching { projection.stop() }
                return@launch
            }
            val sender = CastSender(channel, reconnect = {
                val latestEndpoint = withContext(Dispatchers.Main) { resolvePeerEndpoint(peerUuid, meshPeerEndpoint) }
                val latestReady = castReady?.takeIf { it.castId == id }
                    ?: throw IOException("The receiving device is not accepting this cast yet.")
                CastChannel.connect(identityPair, latestEndpoint.first,
                    latestReady.port, latestReady.token, fingerprint)
            }, initiallyConnected = channel !is WaitingCastWriter)
            waitingCastWriter?.takeIf { castReady?.castId == id }?.close()
            castChannel = sender

            val metrics = screenMetrics()
            val draft = castDraft(peerUuid)
            val defaultPlacement = draft.placement.mode == CastPlacementMode.WINDOW &&
                draft.placement.width == CastWindowSize.IN_APP &&
                draft.placement.height == CastWindowSize.IN_APP &&
                draft.placement.monitorId.isBlank()
            val settings = (castSettings ?: draft).copy(quality = draft.quality,
                audio = draft.audio, placement = if (defaultPlacement)
                    castSettings?.placement ?: draft.placement else draft.placement)
            castSettings = settings

            val screenCaster = ScreenCaster(projection, sender, lifecycleScope, metrics.densityDpi)
            screenCaster.onVisibilityChanged = { visible -> runOnUiThread {
                if (castId == id) {
                    castCapturePaused = !visible
                    refreshCastControls()
                }
            } }
            screenCaster.onAudioFailed = { reason -> runOnUiThread {
                if (castId == id) {
                    castAudioError = reason
                    castSettings?.let { applyCastSettings(it.copy(audio = false), fromPeer = false) }
                }
            } }
            sender.onReconnected = { lifecycleScope.launch(Dispatchers.Main) { screenCaster.requestKeyframe() } }
            sender.onConnectionChanged = { lifecycleScope.launch(Dispatchers.Main) {
                if (castId == id) refreshCastControls()
            } }
            screenCaster.onEnded = { reason ->
                runOnUiThread { stopCast(reason) }
            }
            caster = screenCaster
            screenCaster.start(settings.quality, metrics.widthPixels, metrics.heightPixels)
            if (settings.audio) applyCastAudio(true)
            applyCastSettings(settings, fromPeer = false)
            refreshCastControls()
        }
    }

    /** The whole screen is what a cast carries, so a rotation changes the encoder's dimensions.
     * The activity keeps running through it (see configChanges in the manifest). */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val mode = newConfig.uiMode and Configuration.UI_MODE_NIGHT_MASK
        val locale = newConfig.locales[0].toLanguageTag()
        val uiChanged = mode != lastUiMode || locale != lastLocale
        lastUiMode = mode
        lastLocale = locale
        // AppCompat applies the new locale/theme resources without destroying this Activity.
        // Reinflate only the visible views: the Mesh session and listener must keep running.
        if (uiChanged) window.decorView.post {
            if (isFinishing || isDestroyed || supportFragmentManager.isStateSaved) return@post
            setTheme(R.style.AppTheme)
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = if (mode == Configuration.UI_MODE_NIGHT_NO)
                View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR else 0
            window.statusBarColor = getColor(R.color.bg_header)
            window.navigationBarColor = getColor(R.color.bg_screen)
            val settings = settingsFragment()
            val draftName = settings?.draftDeviceName()
            settings?.dismissNow()
            val current = supportFragmentManager.findFragmentById(R.id.fragmentContainer)
            val replacement = when (current) {
                is DeviceFragment -> current.recreatedForUi()
                is DevicesFragment -> DevicesFragment()
                else -> null
            }
            if (replacement != null) supportFragmentManager.beginTransaction()
                .replace(R.id.fragmentContainer, replacement).commitNow()
            (findViewById<View>(android.R.id.content) as? android.view.ViewGroup)
                ?.getChildAt(0)?.setBackgroundColor(getColor(R.color.bg_screen))
            if (settings != null) SettingsFragment().apply {
                arguments = Bundle().apply { putString("draft_name", draftName) }
            }.showNow(supportFragmentManager, "settings")
        }
        val quality = castSettings?.quality ?: return
        val metrics = screenMetrics()
        caster?.applyScreenSize(quality, metrics.widthPixels, metrics.heightPixels)
    }

    @Suppress("DEPRECATION") // getRealMetrics is the one call that works from API 26 up
    private fun screenMetrics(): DisplayMetrics {
        val metrics = DisplayMetrics()
        windowManager.defaultDisplay.getRealMetrics(metrics)
        return metrics
    }

    private fun refreshCastControls() {
        devicesFragment()?.renderDeviceList()
        deviceFragment()?.refreshCastSection()
    }

    private var receivingId: String? = null
    private var receivingPeerUuid: String? = null
    internal var lastCastResult = ""
        private set
    internal val isTelevision: Boolean get() = resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK == Configuration.UI_MODE_TYPE_TELEVISION
    private var receivingSession: MeshSession? = null
    private var receiver: CastReceiver? = null
    private var receiverDialog: CastReceiverDialog? = null
    private var receivingSettings: CastSettings? = null
    private var inlineReceiverSurface: android.view.Surface? = null
    private val receiverNotificationId = 3
    private val receiverChannelId = "mesh_incoming_cast"
    private val ACTION_RESUME_RECEIVER = "com.mesh.action.RESUME_RECEIVER"

    internal fun isReceivingMinimized(uuid: String): Boolean =
        receivingId != null && receivingPeerUuid == uuid && receiverDialog?.isViewing == false

    internal fun isReceiving(uuid: String): Boolean = receivingId != null && receivingPeerUuid == uuid

    internal fun bindInlineReceiver(uuid: String, surface: android.view.Surface?) {
        if (receivingPeerUuid != null && receivingPeerUuid != uuid) return
        inlineReceiverSurface = surface
        if (receivingPeerUuid == uuid && receiverDialog?.isViewing != true)
            receiver?.outputSurface = surface
    }

    internal fun resumeReceiving() {
        if (receivingId == null) return
        receivingPeerUuid?.let { peer -> receivingSettings?.let { current ->
            updateIncomingCastSettings(peer, current.copy(placement = current.placement.copy(
                mode = CastPlacementMode.FULLSCREEN)))
        } }
        receiverDialog?.show()
        devicesFragment()?.renderDeviceList()
        refreshCastControls()
    }

    private fun notifyIncomingCast(peerName: String) {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(receiverChannelId) == null)
            manager.createNotificationChannel(NotificationChannel(receiverChannelId,
                "Incoming Mesh cast", NotificationManager.IMPORTANCE_HIGH))
        val intent = Intent(this, MainActivity::class.java)
            .setAction(ACTION_RESUME_RECEIVER)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val pending = PendingIntent.getActivity(this, 3, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        manager.notify(receiverNotificationId, NotificationCompat.Builder(this, receiverChannelId)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("Mesh — $peerName")
            .setContentText("Screen sharing is active. Tap to watch.")
            .setContentIntent(pending).setOngoing(true).build())
    }

    private fun sendReceiver(message: MeshMessage) {
        val session = receivingSession ?: return
        lifecycleScope.launch {
            try { withContext(Dispatchers.IO) { session.send(message) } }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { if (receivingSession === session) stopReceiving("The control connection ended.", false) }
        }
    }

    private suspend fun receiveCast(message: CastStart, peerUuid: String, peerName: String, session: MeshSession) {
        if (castDirection(peerUuid) != 1 || (isTelevision && visibleReceiveTabPeer != peerUuid)) {
            pendingCastOffer = PendingCastOffer(message, peerUuid, peerName, session)
            devicesFragment()?.renderDeviceList()
            refreshCastControls()
            return
        }
        if (receivingId == message.castId && receivingSession === session) return
        if (receivingId != null || castId != null || message.castId.isBlank()) {
            withContext(Dispatchers.IO) { runCatching { session.send(CastStop(message.castId, "Open Mesh on the receiver and stop any current cast first.")) } }
            return
        }
        // Reserve before a suspending database read: concurrent offers cannot open two receivers.
        receivingId = message.castId; receivingSession = session; receivingPeerUuid = peerUuid
        lastCastResult = ""; devicesFragment()?.renderStatus()
        val fingerprint = try { dao().findByUuid(peerUuid)?.fingerprint } catch (_: Exception) { null }
        val identityPair = identity
        if (receivingId != message.castId || receivingSession !== session) return
        if (fingerprint == null || identityPair == null || session !== meshSession) {
            stopReceiving("Pair this device again and keep Mesh open."); return
        }
        pendingCastOffer = null
        // The authenticated, paired control session authorizes receiving without another prompt.
        val metrics = screenMetrics()
        val draft = incomingCastSettings(peerUuid)
        receivingSettings = draft.copy(
            placement = draft.placement.copy(monitorId = "screen"),
            monitors = listOf(CastMonitor("screen", "This screen",
                metrics.widthPixels, metrics.heightPixels, true)))
        val dialog = CastReceiverDialog(this, peerName,
            surfaceAvailable = { surface ->
                receiver?.outputSurface = surface ?: inlineReceiverSurface
            },
            stopped = { if (receivingId == message.castId) stopReceiving("The receiver stopped the cast.") },
            minimized = {
                receiver?.outputSurface = inlineReceiverSurface
                receivingSettings?.let { current ->
                    updateIncomingCastSettings(peerUuid, current.copy(placement = current.placement.copy(
                        mode = CastPlacementMode.WINDOW,
                        width = CastWindowSize.IN_APP, height = CastWindowSize.IN_APP)))
                }
                devicesFragment()?.renderDeviceList()
                refreshCastControls()
            },
            sound = { enabled ->
                if (receivingId == message.castId) {
                    receivingSettings?.let { updateIncomingCastSettings(peerUuid, it.copy(audio = enabled)) }
                }
            },
            settingsChanged = { next ->
                if (receivingId == message.castId) {
                    updateIncomingCastSettings(peerUuid, next)
                }
            })
        receiverDialog = dialog
        receivingSettings?.let(dialog::renderSettings)
        try {
            val active = CastReceiver(identityPair, fingerprint, inlineReceiverSurface, lifecycleScope,
                state = { text -> runOnUiThread { if (receivingId == message.castId) {
                    receiverDialog?.showState(text)
                    deviceFragment()?.receivingChild()?.showIncomingState(text)
                } } },
                size = { w, h -> runOnUiThread { if (receivingId == message.castId) {
                    receiverDialog?.videoSize(w, h)
                    deviceFragment()?.receivingChild()?.showIncomingSize(w, h)
                } } },
                jpeg = { bytes -> runOnUiThread { if (receivingId == message.castId) {
                    if (receiverDialog?.isViewing == true) receiverDialog?.showJpeg(bytes)
                    else deviceFragment()?.receivingChild()?.showIncomingJpeg(bytes)
                } } },
                audioFailure = { text -> runOnUiThread { if (receivingId == message.castId) { receiverDialog?.setSound(false); receiverDialog?.showAudioError(text) } } },
                ended = { text -> runOnUiThread { if (receivingId == message.castId) stopReceiving(text) } })
            receiver = active
            active.start()
            sendReceiver(CastSettingsUpdate(message.castId, receivingSettings!!))
            sendReceiver(CastReady(message.castId, active.port, active.token))
        } catch (e: Exception) {
            stopReceiving("Cannot start receiver: ${e.message}")
            return
        }
        runCatching { notifyIncomingCast(peerName) }
            .onFailure { DebugLog.write("Incoming cast notification unavailable: ${it.message}") }
        devicesFragment()?.renderDeviceList()
        refreshCastControls()
        lifecycleScope.launch {
            delay(30_000)
            if (receivingId == message.castId && receiver == null) stopReceiving("The receiving request timed out. Start casting again.")
        }
    }

    private fun updateReceiving(settings: CastSettings) {
        val id = receivingId ?: return
        val current = receivingSettings ?: return
        val sameReceiverMonitors = settings.monitors.map { it.id } == current.monitors.map { it.id }
        val requested = if (sameReceiverMonitors) settings else current.copy(
            quality = settings.quality, audio = settings.audio)
        // A sender's source-monitor list is not the receiver's placement authority.
        val allowedAudio = if (requested.audio != current.audio)
            receiverDialog?.setSound(requested.audio, notify = false) ?: false
        else current.audio
        val corrected = requested.copy(audio = allowedAudio)
        receivingSettings = corrected
        receivingPeerUuid?.let { incomingCastDrafts[it] = corrected }
        receiverDialog?.renderSettings(corrected)
        if (corrected.placement.mode == CastPlacementMode.FULLSCREEN &&
            receiverDialog?.isViewing == false) receiverDialog?.show()
        receiver?.audioEnabled = corrected.audio
        refreshCastControls()
        if (corrected != settings) sendReceiver(CastSettingsUpdate(id, corrected))
    }

    private fun stopReceiving(reason: String, notifyPeer: Boolean = true) {
        val id = receivingId ?: return
        val session = receivingSession
        receivingPeerUuid?.let { peer -> receivingSettings?.let { incomingCastDrafts[peer] = it } }
        receivingId = null; receivingSession = null; receivingSettings = null; receivingPeerUuid = null
        getSystemService(NotificationManager::class.java).cancel(receiverNotificationId)
        receiver?.close(); receiver = null
        receiverDialog?.dismiss(); receiverDialog = null
        devicesFragment()?.renderDeviceList()
        refreshCastControls()
        if (reason.isNotBlank()) { lastCastResult = reason; setStatus(reason) }
        if (notifyPeer && session != null) lifecycleScope.launch {
            withContext(Dispatchers.IO) { runCatching { session.send(CastStop(id, reason)) } }
        }
    }

    private fun onCastReadyReceived(message: CastReady) {
        if (message.castId != castId) return
        castReady = message
        waitingCastWriter?.close()
        waitingCastWriter = null
        // A static screen may produce no new frames. Wake the writer so a newly
        // ready receiver is connected without requiring a quality/placement change.
        caster?.requestKeyframe()
        beginCastIfReady()
    }

    private fun onCastSettingsReceived(message: CastSettingsUpdate) {
        if (message.castId != castId) return
        applyCastSettings(message.settings, fromPeer = true)
    }

    private fun onCastStopReceived(message: CastStop) {
        if (pendingCastOffer?.message?.castId == message.castId) {
            pendingCastOffer = null
            devicesFragment()?.renderDeviceList()
            refreshCastControls()
        }
        if (message.castId == receivingId) { stopReceiving(message.reason, notifyPeer = false); return }
        if (message.castId != castId) return
        val reason = message.reason
        stopCast(reason, notifyPeer = false)
        if (reason.isNotEmpty()) setStatus(reason)
    }

    private fun onMeshMessageReceived(message: MeshMessage, peerUuid: String, peerName: String, session: MeshSession) {
        // Called on MeshSession's read loop (IO thread); lifecycleScope.launch marshals to Main.
        when (message) {
            is ClipboardMessage -> lifecycleScope.launch(Dispatchers.Main) {
                if (session === meshSession) clipboardPeer?.receive(message.packet)
            }
            is ControlMessage -> lifecycleScope.launch(Dispatchers.Main) {
                if (session === meshSession) controlPeer?.receive(message.packet)
            }
            is ExplorerMessage -> {
                lifecycleScope.launch(Dispatchers.Main) {
                    if (session === meshSession) explorerPeer?.receive(message.packet)
                }
            }
            is ShareState -> lifecycleScope.launch(Dispatchers.Main) {
                if (session === meshSession) {
                    val firstShareState = shareStatePeers.add(peerUuid)
                    if (firstShareState && devices.none { it.uuid == peerUuid && it.supportsShareState })
                        lifecycleScope.launch(Dispatchers.IO) {
                            runCatching { session.send(ShareState(sharingEnabled(peerUuid))) }
                        }
                    getSharedPreferences("mesh_sharing", MODE_PRIVATE).edit()
                        .putBoolean("remote_$peerUuid", message.enabled)
                        .putBoolean("grant_$peerUuid", message.enabled ||
                            getSharedPreferences("mesh_sharing", MODE_PRIVATE).getBoolean("grant_$peerUuid", false))
                        .putString("name_$peerUuid", peerName).apply()
                    contentResolver.notifyChange(DocumentsContract.buildRootsUri("$packageName.network"), null)
                    startFolderMirror()
                    refreshSharedTab(peerUuid)
                }
            }
            is ShareRequest -> lifecycleScope.launch(Dispatchers.Main) {
                if (session === meshSession && meshPeerUuid == peerUuid) {
                    val dialog = AlertDialog.Builder(this@MainActivity, R.style.DarkAlertDialog)
                        .setTitle(R.string.share_request_title)
                        .setMessage(getString(R.string.share_request_message, peerName))
                        .setNegativeButton(R.string.decline_share) { _, _ ->
                            lifecycleScope.launch(Dispatchers.IO) { runCatching { session.send(ShareReply(false)) } }
                        }
                        .setPositiveButton(R.string.allow_share) { _, _ ->
                            try {
                                withFileAccess(onDenied = {
                                    lifecycleScope.launch(Dispatchers.IO) { runCatching { session.send(ShareReply(false)) } }
                                }) {
                                    if (session === meshSession && meshPeerUuid == peerUuid) {
                                        setSharing(peerUuid, true)
                                        lifecycleScope.launch(Dispatchers.IO) { runCatching { session.send(ShareReply(true)) } }
                                    }
                                }
                            } catch (e: Exception) {
                                Toast.makeText(this@MainActivity, e.message ?: getString(R.string.share_folder_inaccessible), Toast.LENGTH_SHORT).show()
                                lifecycleScope.launch(Dispatchers.IO) { runCatching { session.send(ShareReply(false)) } }
                            }
                        }.show()
                    dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setTextColor(getColor(DarkPopup.colorFor(getString(R.string.decline_share))))
                    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(getColor(DarkPopup.colorFor(getString(R.string.allow_share))))
                }
            }
            is ShareReply -> lifecycleScope.launch(Dispatchers.Main) {
                if (session === meshSession && meshPeerUuid == peerUuid) {
                    if (message.accepted) {
                        getSharedPreferences("mesh_sharing", MODE_PRIVATE).edit()
                            .putBoolean("grant_$peerUuid", true).putBoolean("remote_$peerUuid", true)
                            .putString("name_$peerUuid", peerName).apply()
                        refreshSharedTab(peerUuid)
                        startFolderMirror()
                    } else Toast.makeText(this@MainActivity, R.string.share_request_declined, Toast.LENGTH_SHORT).show()
                }
            }
            is Goodbye -> lifecycleScope.launch(Dispatchers.Main) { onPeerGoodbye(session) }
            is ChatSend -> lifecycleScope.launch(Dispatchers.Main) { onChatSendReceived(message, peerUuid, peerName) }
            is ChatHistorySync -> lifecycleScope.launch(Dispatchers.Main) { onChatHistorySyncReceived(message, peerUuid) }
            is ChatEdit -> lifecycleScope.launch(Dispatchers.Main) { onChatEditReceived(message, peerUuid) }
            is ChatDelete -> lifecycleScope.launch(Dispatchers.Main) { onChatDeleteReceived(message, peerUuid) }
            is CastStart -> lifecycleScope.launch(Dispatchers.Main) {
                if (session === meshSession) receiveCast(message, peerUuid, peerName, session)
            }
            is CastReady -> lifecycleScope.launch(Dispatchers.Main) { if (session === meshSession) onCastReadyReceived(message) }
            is CastSettingsUpdate -> lifecycleScope.launch(Dispatchers.Main) {
                if (session === meshSession) {
                    if (message.castId == receivingId) updateReceiving(message.settings) else onCastSettingsReceived(message)
                }
            }
            is CastStop -> lifecycleScope.launch(Dispatchers.Main) { if (session === meshSession) onCastStopReceived(message) }
            is CastState -> lifecycleScope.launch(Dispatchers.Main) {
                if (session === meshSession) onCastStateReceived(message, peerUuid, peerName, session)
            }
            else -> {}
        }
    }

    private suspend fun onChatSendReceived(message: ChatSend, peerUuid: String, peerName: String) {
        if (message.text.length > MAX_CHAT_TEXT_LENGTH) return
        val entry = ChatMessage(
            msgId = message.id, peerUuid = peerUuid, senderUuid = peerUuid, senderLabel = peerName,
            text = message.text, timestamp = message.timestamp)
        val inserted = try {
            chatMessageDao().insertAndEvict(entry)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            setStatus("Could not save chat message: ${e.message}")
            return
        }
        if (inserted) notifyChatChanged(peerUuid)
    }

    private suspend fun onChatHistorySyncReceived(message: ChatHistorySync, peerUuid: String) {
        var anyInserted = false
        val dao = chatMessageDao()
        for (entry in message.entries) {
            if (entry.text.length > MAX_CHAT_TEXT_LENGTH) continue
            val senderLabel = if (entry.senderUuid == peerUuid) peerDisplayName() else selfName
            val chatEntry = ChatMessage(
                msgId = entry.id, peerUuid = peerUuid, senderUuid = entry.senderUuid, senderLabel = senderLabel,
                text = entry.text, timestamp = entry.timestamp)
            try {
                if (dao.insertAndEvict(chatEntry)) anyInserted = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                setStatus("Could not save chat history: ${e.message}")
            }
        }
        if (anyInserted) notifyChatChanged(peerUuid)
    }

    private suspend fun onChatEditReceived(message: ChatEdit, peerUuid: String) {
        if (message.text.length > MAX_CHAT_TEXT_LENGTH) return
        try {
            chatMessageDao().updateText(peerUuid, message.id, message.text)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            setStatus("Could not save chat edit: ${e.message}")
            return
        }
        notifyChatChanged(peerUuid)
    }

    private suspend fun onChatDeleteReceived(message: ChatDelete, peerUuid: String) {
        try {
            chatMessageDao().deleteMessage(peerUuid, message.id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            setStatus("Could not save chat delete: ${e.message}")
            return
        }
        notifyChatChanged(peerUuid)
    }

    // PairingPrompt ---------------------------------------------------------------------------

    override suspend fun confirmCertificateChanged(peerName: String): Boolean =
        PinConfirmDialog.confirmCertificateChanged(this, peerName)

    override suspend fun confirmPin(peerName: String, pin: String): Boolean =
        PinConfirmDialog.confirmPin(
            this, peerName, pin,
            onShown = { pendingPinDialog = it },
            onCancelWhileConnecting = { pendingIncomingSession?.close() })

    // Dialer side, first-time pairing only: the listener has just approved, so swap the
    // "Connecting..." placeholder for the real text-entry prompt.
    override suspend fun enterPin(peerName: String): String? {
        pendingConnectingDialog?.dismiss()
        pendingConnectingDialog = null
        return PinConfirmDialog.enterPin(this, peerName)
    }

    // Listener side, already-trusted peer, manual Connect only: lightweight "allow?" with no PIN.
    override suspend fun confirmReconnect(peerName: String): Boolean =
        PinConfirmDialog.confirmReconnect(this, peerName)
}
