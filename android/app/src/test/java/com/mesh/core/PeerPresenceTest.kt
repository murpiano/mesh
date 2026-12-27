package com.mesh.core

import org.junit.Assert.*
import org.junit.Test

class PeerPresenceTest {
    @Test fun `connected peer stays online without discovery`() {
        assertTrue(PeerPresence().online("pc", false, true, 100_000))
    }
    @Test fun `successful contact expires without hiding a discovered peer`() {
        val presence = PeerPresence()
        presence.seen("pc", 1_000)
        assertTrue(presence.online("pc", false, false, 45_999))
        assertFalse(presence.online("pc", false, false, 46_000))
        assertTrue(presence.online("pc", true, false, 46_000))
        assertTrue(presence.expire(46_000))
        assertFalse(presence.expire(46_001))
    }
    @Test fun `new contact extends only that peer presence`() {
        val presence = PeerPresence()
        presence.seen("pc", 0)
        presence.seen("tv", 0)
        presence.seen("pc", 30_000)
        presence.expire(46_000)
        assertTrue(presence.online("pc", false, false, 46_000))
        assertFalse(presence.online("tv", false, false, 46_000))
    }
}
