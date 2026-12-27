package com.mesh.core

/** Recent authenticated contact supplements discovery; it never grants trust. Main-thread owned. */
class PeerPresence(private val lifetimeMs: Long = 45_000) {
    private val contacts = mutableMapOf<String, Long>()
    fun seen(uuid: String, now: Long) { contacts[uuid] = now }
    fun online(uuid: String, discovered: Boolean, connected: Boolean, now: Long): Boolean =
        discovered || connected || contacts[uuid]?.let { now - it in 0 until lifetimeMs } == true
    fun expire(now: Long): Boolean = contacts.entries.removeAll { now - it.value !in 0 until lifetimeMs }
}
