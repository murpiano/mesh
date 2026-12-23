package com.mesh.core

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException

/** Where the receiving device puts the cast window. */
enum class CastPlacementMode(val tag: Int) {
    /** An ordinary window, at [CastPlacement.x]/[CastPlacement.y]. */
    WINDOW(1),

    /** Filling the monitor named by [CastPlacement.monitorId]. */
    FULLSCREEN(2),

    /** Spanning every monitor the receiver has. */
    ALL_MONITORS(3);

    companion object {
        fun fromTag(tag: Int): CastPlacementMode =
            entries.firstOrNull { it.tag == tag } ?: throw IOException("Peer sent an unknown placement mode: $tag.")
    }
}

/** One monitor of the receiving device, as this device shows it in its own controls. The
 * receiver is the authority on this list — it sends it, and it corrects a placement that names
 * a monitor that has since gone away. */
data class CastMonitor(
    val id: String,
    val name: String,
    val width: Int,
    val height: Int,
    val isPrimary: Boolean
)

/** Where the receiver opens the window. Presets reset the rectangle; manual movement stays local. */
data class CastPlacement(
    val mode: CastPlacementMode,
    val monitorId: String,
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int
)

/** Receiver-relative sizes encoded in the existing signed window dimensions. Older receivers
 * fall back to their ordinary window without rejecting the cast. Keep in sync with C# core. */
object CastWindowSize {
    const val HALF = -1
    const val QUARTER = -2
    const val IN_APP = -3

    fun resolve(placement: CastPlacement, screenWidth: Int, screenHeight: Int,
        defaultWidth: Int, defaultHeight: Int): Pair<Int, Int> {
        if (placement.width == HALF && placement.height == HALF)
            return screenWidth / 2 to screenHeight
        if (placement.width == QUARTER && placement.height == QUARTER)
            return screenWidth / 2 to screenHeight / 2
        return (if (placement.width > 0) placement.width else screenWidth) to
            (if (placement.height > 0) placement.height else screenHeight)
    }
}

/**
 * Everything about a running cast that either device can change: how the picture is encoded,
 * whether audio comes with it, and the monitor used for display or source. The whole record is
 * replicated on every change from whichever side made it (last write wins) — it is small and
 * changes only when a human moves a control, so there is nothing to merge.
 *
 * MUST stay wire-compatible with src/windows/Mesh.Core/CastSettings.cs.
 */
data class CastSettings(
    val quality: Int,
    val audio: Boolean,
    val placement: CastPlacement,
    val monitors: List<CastMonitor>
) {
    companion object {
        /** Four resolution presets use 0, 25, 50 and 100. Legacy values are mapped to the
         * nearest preset by the encoder. Clamped on read for wire compatibility. */
        const val MIN_QUALITY = 0
        const val MAX_QUALITY = 100

        /** More monitors than any desk has. A longer list is a protocol error, not a
         * truncation, so the two sides never disagree about what was sent. */
        const val MAX_MONITORS = 16

        /**
         * The receiving device is the authority on its own monitors: a placement naming one
         * that is no longer there falls back to the primary monitor, and everything else is
         * kept as the other device asked. The corrected record goes back over the control
         * plane, so the two sides end up agreeing on what actually happened.
         */
        fun correctPlacement(placement: CastPlacement, monitors: List<CastMonitor>): CastPlacement {
            if (monitors.isEmpty()) return placement
            if (monitors.any { it.id == placement.monitorId }) return placement
            val primary = monitors.firstOrNull { it.isPrimary } ?: monitors[0]
            return placement.copy(monitorId = primary.id)
        }

        fun write(output: DataOutputStream, settings: CastSettings) {
            require(settings.monitors.size <= MAX_MONITORS) {
                "Cast settings carry ${settings.monitors.size} monitors (max $MAX_MONITORS)."
            }

            PairingProtocol.writeByte(output, settings.quality.coerceIn(MIN_QUALITY, MAX_QUALITY))
            PairingProtocol.writeByte(output, if (settings.audio) PairingProtocol.YES else PairingProtocol.NO)

            PairingProtocol.writeByte(output, settings.placement.mode.tag)
            PairingProtocol.writeString(output, settings.placement.monitorId)
            output.writeInt(settings.placement.x) // DataOutputStream.writeInt is big-endian
            output.writeInt(settings.placement.y)
            output.writeInt(settings.placement.width)
            output.writeInt(settings.placement.height)

            PairingProtocol.writeByte(output, settings.monitors.size)
            for (monitor in settings.monitors) {
                PairingProtocol.writeString(output, monitor.id)
                PairingProtocol.writeString(output, monitor.name)
                output.writeInt(monitor.width)
                output.writeInt(monitor.height)
                PairingProtocol.writeByte(output, if (monitor.isPrimary) PairingProtocol.YES else PairingProtocol.NO)
            }
        }

        fun read(input: DataInputStream): CastSettings {
            val quality = PairingProtocol.readByte(input).coerceIn(MIN_QUALITY, MAX_QUALITY)
            val audio = PairingProtocol.readByte(input) == PairingProtocol.YES

            val placement = CastPlacement(
                CastPlacementMode.fromTag(PairingProtocol.readByte(input)),
                PairingProtocol.readString(input),
                input.readInt(),
                input.readInt(),
                input.readInt(),
                input.readInt()
            )

            val count = PairingProtocol.readByte(input)
            if (count > MAX_MONITORS) throw IOException("Peer sent $count monitors (max $MAX_MONITORS).")
            val monitors = (0 until count).map {
                CastMonitor(
                    PairingProtocol.readString(input),
                    PairingProtocol.readString(input),
                    input.readInt(),
                    input.readInt(),
                    PairingProtocol.readByte(input) == PairingProtocol.YES
                )
            }

            return CastSettings(quality, audio, placement, monitors)
        }
    }
}
