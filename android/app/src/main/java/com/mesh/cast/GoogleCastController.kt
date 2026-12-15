package com.mesh.cast

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.mediarouter.media.MediaRouter
import androidx.mediarouter.app.MediaRouteButton
import com.google.android.gms.cast.CastDevice
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaLoadRequestData
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastButtonFactory
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.SessionManagerListener
import java.util.concurrent.Executors

data class GoogleCastRoute(val id: String, val name: String, val connected: Boolean, val connecting: Boolean,
    val ipAddress: String = "")

/** Main-thread owner of Cast discovery/session state. Independent of Mesh pairing and trust. */
class GoogleCastController(context: Context, private val changed: () -> Unit,
    private val connected: () -> Unit, private val ended: () -> Unit) : AutoCloseable {
    private val app = context.applicationContext
    private val executor = Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper())
    private val router = MediaRouter.getInstance(app)
    private var cast: CastContext? = null
    private var closed = false
    private var visible = false
    private var listening = false
    private var initializing = false
    private var pendingRoute: String? = null
    private var timedOut = false
    private var loadGeneration = 0
    private var initializationGeneration = 0
    var status = "Preparing Google Cast…"
        private set
    var routes: List<GoogleCastRoute> = emptyList()
        private set
    val session: CastSession? get() = cast?.sessionManager?.currentCastSession?.takeIf { it.isConnected }
    val selectedRouteId: String? get() = router.selectedRoute.id.takeIf { session != null }

    private val searchTimeout = Runnable {
        timedOut = true
        if (listening) {
            router.removeCallback(callback)
            cast?.mergedSelector?.let { router.addCallback(it, callback, MediaRouter.CALLBACK_FLAG_REQUEST_DISCOVERY) }
        }
        refresh()
    }
    private val connectTimeout = Runnable {
        if (pendingRoute != null) {
            disconnect()
            status = "Google Cast connection timed out. Check the TV and try again."
            changed()
        }
    }
    private val callback = object : MediaRouter.Callback() {
        override fun onRouteAdded(router: MediaRouter, route: MediaRouter.RouteInfo) = refresh()
        override fun onRouteRemoved(router: MediaRouter, route: MediaRouter.RouteInfo) = refresh()
        override fun onRouteChanged(router: MediaRouter, route: MediaRouter.RouteInfo) = refresh()
        override fun onRouteSelected(router: MediaRouter, route: MediaRouter.RouteInfo) = refresh()
        override fun onRouteUnselected(router: MediaRouter, route: MediaRouter.RouteInfo) = refresh()
    }
    private val sessions = object : SessionManagerListener<CastSession> {
        override fun onSessionStarting(session: CastSession) { status = "Connecting to Google Cast…"; refresh(false) }
        override fun onSessionStarted(session: CastSession, id: String) = ready()
        override fun onSessionResumed(session: CastSession, suspended: Boolean) = ready()
        override fun onSessionStartFailed(session: CastSession, error: Int) = failed(error)
        override fun onSessionResumeFailed(session: CastSession, error: Int) = failed(error)
        override fun onSessionEnding(session: CastSession) { ended() }
        override fun onSessionEnded(session: CastSession, error: Int) {
            pendingRoute = null; handler.removeCallbacks(connectTimeout); ended(); refresh()
        }
        override fun onSessionResuming(session: CastSession, id: String) { status = "Reconnecting Google Cast…"; refresh(false) }
        override fun onSessionSuspended(session: CastSession, reason: Int) {
            status = "Google Cast disconnected; reconnecting…"; refresh(false)
        }
    }

    fun initialize() {
        if (closed || initializing || cast != null) return
        initializing = true
        val attempt = ++initializationGeneration
        handler.postDelayed({
            if (!closed && initializing && attempt == initializationGeneration) {
                initializing = false; initializationGeneration++
                status = "Google Cast initialization timed out. Check Google Play services and tap Refresh."
                changed()
            }
        }, 20_000)
        status = "Preparing Google Cast…"; changed()
        try {
            CastContext.getSharedInstance(app, executor)
                .addOnSuccessListener { value ->
                    if (closed || attempt != initializationGeneration) return@addOnSuccessListener
                    initializing = false
                    if (!closed) {
                        cast = value
                        value.sessionManager.addSessionManagerListener(sessions, CastSession::class.java)
                        updateDiscovery()
                    }
                }.addOnFailureListener {
                    if (closed || attempt != initializationGeneration) return@addOnFailureListener
                    initializing = false
                    if (!closed) {
                        status = "Google Cast unavailable. Check Google Play services and tap Refresh. Mesh still works."
                        changed()
                    }
                }
        } catch (_: Exception) {
            initializing = false
            status = "Google Cast unavailable. Check Google Play services and tap Refresh."
            changed()
        }
    }

    fun setVisible(value: Boolean) { visible = value; updateDiscovery() }
    fun bindButton(button: MediaRouteButton) {
        if (cast != null && button.tag != "cast-bound") {
            CastButtonFactory.setUpMediaRouteButton(button.context, button)
            button.tag = "cast-bound"
        }
    }
    fun retry() {
        timedOut = false
        if (cast == null) initialize() else { stopDiscovery(); updateDiscovery() }
    }

    private fun updateDiscovery() {
        val context = cast ?: return
        val selector = context.mergedSelector ?: return
        if (visible && !closed && !listening) {
            listening = true; timedOut = false
            router.addCallback(selector, callback, MediaRouter.CALLBACK_FLAG_REQUEST_DISCOVERY or MediaRouter.CALLBACK_FLAG_PERFORM_ACTIVE_SCAN)
            handler.postDelayed(searchTimeout, 15_000)
            refresh()
        } else if (!visible) stopDiscovery()
    }

    private fun stopDiscovery() {
        if (listening) router.removeCallback(callback)
        listening = false; handler.removeCallbacks(searchTimeout)
    }

    private fun refresh(updateStatus: Boolean = true) {
        if (closed) return
        val selector = cast?.mergedSelector ?: return
        routes = router.routes.filter { route ->
            !route.isDefault && route.isEnabled && route.matchesSelector(selector) &&
                CastDevice.getFromBundle(route.extras)?.hasCapability(CastDevice.CAPABILITY_VIDEO_OUT) == true
        }.distinctBy { it.id }.map {
            GoogleCastRoute(it.id, it.name, it.isSelected && session != null,
                pendingRoute == it.id || it.isConnecting,
                CastDevice.getFromBundle(it.extras)?.ipAddress?.hostAddress ?: "")
        }.sortedBy { it.name.lowercase() }
        if (updateStatus) status = when {
            pendingRoute != null -> "Connecting to Google Cast…"
            session != null -> "Google Cast connected. Tap the TV to choose a photo or video."
            routes.isNotEmpty() -> "Google Cast TVs are listed below. No Mesh installation needed on the TV."
            !timedOut -> "Searching for Google Cast TVs…"
            else -> "No Google Cast TVs found. Use the same Wi-Fi router; phone hotspot discovery may not work."
        }
        changed()
    }

    fun connect(id: String) {
        if (closed || pendingRoute != null) return
        if (selectedRouteId == id) { connected(); return }
        val route = router.routes.firstOrNull { it.id == id && routes.any { item -> item.id == id } }
        if (route == null) { status = "This TV is no longer available. Tap Refresh."; changed(); return }
        // Do not switch silently away from another active TV.
        if (session != null) { status = "Disconnect the current Google Cast TV first."; changed(); return }
        pendingRoute = id
        handler.postDelayed(connectTimeout, 30_000)
        router.selectRoute(route)
        refresh()
    }

    private fun ready() {
        val requested = pendingRoute != null
        pendingRoute = null; handler.removeCallbacks(connectTimeout)
        refresh()
        if (requested && visible) connected()
    }

    private fun failed(code: Int) {
        pendingRoute = null; handler.removeCallbacks(connectTimeout); ended()
        status = "Google Cast could not connect (code $code). Check the TV and try again."
        refresh(false)
    }

    fun disconnect() {
        loadGeneration++
        pendingRoute = null; handler.removeCallbacks(connectTimeout)
        ended()
        cast?.sessionManager?.endCurrentSession(true)
        router.unselect(MediaRouter.UNSELECT_REASON_STOPPED)
        refresh()
    }

    fun load(url: String, mime: String, name: String, onFailure: () -> Unit) {
        val request = ++loadGeneration
        val active = session
        val client = active?.remoteMediaClient
        if (client == null) { onFailure(); status = "Connect a Google Cast TV first."; changed(); return }
        val metadata = MediaMetadata(if (mime.startsWith("image/")) MediaMetadata.MEDIA_TYPE_PHOTO else MediaMetadata.MEDIA_TYPE_MOVIE)
        metadata.putString(MediaMetadata.KEY_TITLE, name)
        val info = MediaInfo.Builder(url).setContentType(mime)
            .setStreamType(MediaInfo.STREAM_TYPE_BUFFERED).setMetadata(metadata).build()
        status = "Sending media to the TV…"; changed()
        client.load(MediaLoadRequestData.Builder().setMediaInfo(info).setAutoplay(true).build())
            .setResultCallback { result ->
                if (!closed && request == loadGeneration && session === active) {
                    status = if (result.status.isSuccess) "Media loaded on the TV. Keep Mesh open for local playback."
                        else "The TV could not load this file (code ${result.status.statusCode}). Try MP4 or JPEG."
                    if (!result.status.isSuccess) onFailure()
                    changed()
                }
            }
    }

    fun pauseOrPlay() {
        session?.remoteMediaClient?.let { if (it.isPlaying) it.pause() else it.play() }
    }
    fun stopPlayback() { loadGeneration++; session?.remoteMediaClient?.stop(); ended(); status = "Playback stopped."; changed() }

    override fun close() {
        if (session != null) session?.remoteMediaClient?.stop()
        closed = true; stopDiscovery(); handler.removeCallbacksAndMessages(null)
        cast?.sessionManager?.removeSessionManagerListener(sessions, CastSession::class.java)
        executor.shutdown(); ended()
    }
}
