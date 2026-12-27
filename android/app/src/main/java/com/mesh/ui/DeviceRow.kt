package com.mesh.ui

/**
 * One row in the unified device list: every paired device (whether or not it is currently
 * visible over mDNS) plus every currently-discovered-but-unpaired device. Mirrors Windows'
 * Mesh.App/DeviceRow.cs. Rebuilt wholesale in [MainActivity.rebuildDeviceRows] whenever anything
 * changes (mDNS, pairing, session state).
 */
data class DeviceRow(
    val uuid: String,
    val name: String,
    val isOnline: Boolean,
    val isPaired: Boolean,
    val isConnectedNow: Boolean,
    val isConnecting: Boolean,
    val ipAddress: String,
    val port: Int,
    val supportsCast: Boolean = false,
    val googleCastRouteId: String? = null,
    val isTelevision: Boolean = false,
    val systemCastRouteId: String? = null,
    val isPhone: Boolean = false
) {
    /** Reconcile cached discovery rows with the live authenticated session, never a probe. */
    fun withMeshSession(connectedPeerUuid: String?, connectingPeerUuid: String?): DeviceRow {
        if (!hasMesh) return this
        val connected = isPaired && uuid == connectedPeerUuid
        return copy(isConnectedNow = connected,
            isConnecting = !connected && uuid == connectingPeerUuid,
            isOnline = isOnline || connected)
    }

    enum class MeshCastSetup { PAIR, CONNECT, OFFLINE }
    val isGoogleCastOnly: Boolean get() = uuid.startsWith("google-cast:")
    val isSystemCastOnly: Boolean get() = uuid.startsWith("system-cast:")
    val isLanOnly: Boolean get() = uuid.startsWith("lan:")
    val hasMesh: Boolean get() = !isGoogleCastOnly && !isSystemCastOnly && !isLanOnly
    val hasCastOption: Boolean get() = supportsCast || googleCastRouteId != null || systemCastRouteId != null
    val meshCastSetup: MeshCastSetup?
        get() = when {
            !hasMesh || isConnectedNow -> null
            !isPaired && supportsCast -> MeshCastSetup.PAIR
            isPaired && !isOnline -> MeshCastSetup.OFFLINE
            isPaired -> MeshCastSetup.CONNECT
            else -> null
        }
    /** The "Состояние" column text (see raw/design/1.jpg): empty when never paired, otherwise
     * whichever of Connecting/Connected/Trusted currently applies. */
    val stateLabel: String
        get() = when {
            isLanOnly -> "Available"
            isGoogleCastOnly || isSystemCastOnly -> "Available"
            !isPaired -> "Available"
            isConnecting -> "Connecting"
            isConnectedNow -> "Connected"
            else -> "Trusted"
        }

}
