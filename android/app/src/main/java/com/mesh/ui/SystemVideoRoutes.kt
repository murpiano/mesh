package com.mesh.ui

import android.content.Context
import android.media.MediaRouter

data class SystemVideoRoute(val id: String, val name: String)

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
    fun start() = router.addCallback(MediaRouter.ROUTE_TYPE_LIVE_VIDEO, callback)
    fun stop() = router.removeCallback(callback)

    fun list(): List<SystemVideoRoute> = (0 until router.routeCount).map { router.getRouteAt(it) }
        .filter { it !== router.defaultRoute && it.isEnabled &&
            it.supportedTypes and MediaRouter.ROUTE_TYPE_LIVE_VIDEO != 0 }
        .map { SystemVideoRoute(System.identityHashCode(it).toString(), it.getName().toString()) }

    fun hasActiveDisplay(): Boolean = router.defaultRoute.getPresentationDisplay() != null

    fun select(id: String) {
        val route = (0 until router.routeCount).map { router.getRouteAt(it) }
            .firstOrNull { System.identityHashCode(it).toString() == id && it.isEnabled &&
                it.supportedTypes and MediaRouter.ROUTE_TYPE_LIVE_VIDEO != 0 }
            ?: throw IllegalStateException("This TV is no longer available. Refresh devices.")
        router.selectRoute(MediaRouter.ROUTE_TYPE_LIVE_VIDEO, route)
    }
}
