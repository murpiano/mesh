package com.mesh.core

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.ChannelResult
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select

/** A decoder tick must not cancel a receive that has already consumed a reference frame. */
@OptIn(ExperimentalCoroutinesApi::class)
internal suspend fun ReceiveChannel<CastFrame>.receiveCastFrameOrTick(): ChannelResult<CastFrame>? =
    select {
        onReceiveCatching { it }
        onTimeout(10) { null }
    }
