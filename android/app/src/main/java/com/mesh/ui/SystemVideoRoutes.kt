package com.mesh.ui

import android.content.Context
import android.media.MediaRouter

data class SystemVideoRoute(val id: String, val name: String, val supportsAudio: Boolean)

/** Only routes the Android system already exposes as live video; no Wi-Fi settings changes. */
class SystemVideoRoutes(context: Context, private val changed: () -> Unit) {
    private val router = context.getSystemService(Context.MEDIA_ROUTER_SERVICE) as MediaRouter
    private val callback = object : MediaRouter.SimpleCallback() {
        override fun onRouteAdded(router: MediaRouter, info: MediaRouter.RouteInfo) = changed()
        override fun onRouteRemoved(router: MediaRouter, info: MediaRouter.RouteInfo) = changed()
        override fun onRouteChanged(router: MediaRouter, info: MediaRouter.RouteInfo) = changed()
        override fun onRouteSelected(router: MediaRouter, type: Int, info: MediaRouter.RouteInfo) = changed()
        override fun onRouteUnselected(router: MediaRouter, type: Int, info: MediaRouter.RouteInfo) = changed()
        override fun onRoutePresentationDisplayChanged(router: MediaRouter, info: MediaRouter.RouteInfo) = changed()
    }
    fun start(activeScan: Boolean = false) = router.addCallback(
        MediaRouter.ROUTE_TYPE_LIVE_VIDEO, callback,
        if (activeScan) MediaRouter.CALLBACK_FLAG_PERFORM_ACTIVE_SCAN else 0)
    fun stop() = router.removeCallback(callback)

    fun list(): List<SystemVideoRoute> = (0 until router.routeCount).map { router.getRouteAt(it) }
        .filter { it !== router.defaultRoute && it.isEnabled &&
            it.supportedTypes and MediaRouter.ROUTE_TYPE_LIVE_VIDEO != 0 }
        .map { SystemVideoRoute(System.identityHashCode(it).toString(), it.getName().toString(),
            it.supportedTypes and MediaRouter.ROUTE_TYPE_LIVE_AUDIO != 0) }

    fun hasActiveDisplay(): Boolean = router.defaultRoute.getPresentationDisplay() != null

    private fun route(id: String): MediaRouter.RouteInfo =
        (0 until router.routeCount).map { router.getRouteAt(it) }
            .firstOrNull { System.identityHashCode(it).toString() == id && it.isEnabled &&
                it.supportedTypes and MediaRouter.ROUTE_TYPE_LIVE_VIDEO != 0 }
            ?: throw IllegalStateException("This TV is no longer available. Refresh devices.")

    fun select(id: String, audio: Boolean) {
        val route = route(id)
        router.selectRoute(MediaRouter.ROUTE_TYPE_LIVE_VIDEO, route)
        setAudio(id, audio)
    }

    fun isSelected(id: String): Boolean =
        router.getSelectedRoute(MediaRouter.ROUTE_TYPE_LIVE_VIDEO) === route(id)

    fun setAudio(id: String, enabled: Boolean) {
        val route = route(id)
        if (route.supportedTypes and MediaRouter.ROUTE_TYPE_LIVE_AUDIO == 0) {
            if (enabled) throw IllegalStateException("This TV does not support live audio routing.")
            return
        }
        router.selectRoute(MediaRouter.ROUTE_TYPE_LIVE_AUDIO,
            if (enabled) route else router.defaultRoute)
    }

    fun stopCasting() {
        val selected = router.getSelectedRoute(MediaRouter.ROUTE_TYPE_LIVE_VIDEO)
        if (selected === router.defaultRoute) return
        if (router.getSelectedRoute(MediaRouter.ROUTE_TYPE_LIVE_AUDIO) === selected)
            router.selectRoute(MediaRouter.ROUTE_TYPE_LIVE_AUDIO, router.defaultRoute)
        router.selectRoute(MediaRouter.ROUTE_TYPE_LIVE_VIDEO, router.defaultRoute)
    }
}
