using System.Buffers.Binary;

namespace Mesh.Core;

/// <summary>Where the receiving device puts the cast window.</summary>
public enum CastPlacementMode
{
    /// <summary>An ordinary window, at <see cref="CastPlacement.X"/>/<see cref="CastPlacement.Y"/>.</summary>
    Window = 1,
    /// <summary>Filling the monitor named by <see cref="CastPlacement.MonitorId"/>.</summary>
    Fullscreen = 2,
    /// <summary>Spanning every monitor the receiver has.</summary>
    AllMonitors = 3
}

/// <summary>One monitor available to a cast. For phone-to-PC it belongs to the receiver and
/// controls window placement; for PC-to-phone it belongs to the sender and selects the source.</summary>
public sealed record CastMonitor(string Id, string Name, int Width, int Height, bool IsPrimary);

/// <summary>Where the receiver window opens, or which PC monitor is the outbound source.
/// Window presets reset the rectangle; dragging and resizing the open window stay local.</summary>
public sealed record CastPlacement(CastPlacementMode Mode, string MonitorId, int X, int Y, int Width, int Height);

/// <summary>Receiver-relative window presets. Negative sizes remain valid signed placement
/// fields on the wire; older peers display their ordinary window instead of disconnecting.</summary>
public static class CastWindowSize
{
    public const int Half = -1;
    public const int Quarter = -2;
    public const int InApp = -3;

    public static CastPlacement Window(CastPlacement placement, int preset) => placement with
    {
        Mode = CastPlacementMode.Window,
        X = 0, Y = 0, Width = preset, Height = preset
    };

    public static (int Width, int Height) Resolve(CastPlacement placement, int screenWidth,
        int screenHeight, int defaultWidth, int defaultHeight)
    {
        if (placement.Width == Half && placement.Height == Half)
            return (screenWidth / 2, screenHeight);
        if (placement.Width == Quarter && placement.Height == Quarter)
            return (screenWidth / 2, screenHeight / 2);
        return (placement.Width > 0 ? placement.Width : screenWidth,
            placement.Height > 0 ? placement.Height : screenHeight);
    }

    public static (int X, int Y) Position(CastPlacement placement, int monitorX, int monitorY,
        int monitorWidth, int monitorHeight, int windowWidth, int windowHeight)
    {
        // A new preset always opens at the chosen monitor's origin. The user can then
        // move the WPF window freely without that temporary geometry entering settings.
        return (monitorX, monitorY);
    }
}

/// <summary>
/// Everything about a running cast that either device can change: how the picture is encoded,
/// whether audio comes with it, and where the receiving device shows it. The whole record is
/// replicated on every change from whichever side made it (last write wins) — it is small and
/// changes only when a human moves a control, so there is nothing to merge.
///
/// Mirrors the Android app's CastSettings.kt byte for byte.
/// </summary>
public sealed record CastSettings(
    int Quality,
    bool Audio,
    CastPlacement Placement,
    IReadOnlyList<CastMonitor> Monitors)
{
    /// <summary>0 is the smooth end (high frame rate, scaled down), 100 the sharp end (native
    /// resolution, few frames). Clamped on read so a peer can never push it out of range.</summary>
    public const int MinQuality = 0;
    public const int MaxQuality = 100;

    /// <summary>More monitors than any desk has. A longer list is a protocol error, not a
    /// truncation, so the two sides never disagree about what was sent.</summary>
    public const int MaxMonitors = 16;

    /// <summary>
    /// The receiving device is the authority on its own monitors: a placement naming one that
    /// is no longer there falls back to the primary monitor, and everything else is kept as the
    /// other device asked. The corrected record goes back over the control plane, so the two
    /// sides end up agreeing on what actually happened.
    /// </summary>
    public static CastPlacement CorrectPlacement(CastPlacement placement, IReadOnlyList<CastMonitor> monitors)
    {
        if (monitors.Count == 0) return placement;
        if (monitors.Any(m => m.Id == placement.MonitorId)) return placement;
        var primary = monitors.FirstOrDefault(m => m.IsPrimary) ?? monitors[0];
        return placement with { MonitorId = primary.Id };
    }

    public static async Task WriteAsync(Stream stream, CastSettings settings)
    {
        if (settings.Monitors.Count > MaxMonitors)
            throw new ArgumentException($"Cast settings carry {settings.Monitors.Count} monitors (max {MaxMonitors}).");

        await PairingProtocol.WriteByteAsync(stream, (byte)Math.Clamp(settings.Quality, MinQuality, MaxQuality));
        await PairingProtocol.WriteByteAsync(stream, settings.Audio ? PairingProtocol.Yes : PairingProtocol.No);

        await PairingProtocol.WriteByteAsync(stream, (byte)settings.Placement.Mode);
        await PairingProtocol.WriteStringAsync(stream, settings.Placement.MonitorId);
        await WriteInt32Async(stream, settings.Placement.X);
        await WriteInt32Async(stream, settings.Placement.Y);
        await WriteInt32Async(stream, settings.Placement.Width);
        await WriteInt32Async(stream, settings.Placement.Height);

        await PairingProtocol.WriteByteAsync(stream, (byte)settings.Monitors.Count);
        foreach (var monitor in settings.Monitors)
        {
            await PairingProtocol.WriteStringAsync(stream, monitor.Id);
            await PairingProtocol.WriteStringAsync(stream, monitor.Name);
            await WriteInt32Async(stream, monitor.Width);
            await WriteInt32Async(stream, monitor.Height);
            await PairingProtocol.WriteByteAsync(stream, monitor.IsPrimary ? PairingProtocol.Yes : PairingProtocol.No);
        }
    }

    public static async Task<CastSettings> ReadAsync(Stream stream)
    {
        var quality = Math.Clamp((int)await PairingProtocol.ReadByteAsync(stream), MinQuality, MaxQuality);
        var audio = await PairingProtocol.ReadByteAsync(stream) == PairingProtocol.Yes;

        var mode = (CastPlacementMode)await PairingProtocol.ReadByteAsync(stream);
        if (!Enum.IsDefined(mode)) throw new InvalidDataException($"Peer sent an unknown placement mode: {(int)mode}.");
        var placement = new CastPlacement(
            mode,
            await PairingProtocol.ReadStringAsync(stream),
            await ReadInt32Async(stream),
            await ReadInt32Async(stream),
            await ReadInt32Async(stream),
            await ReadInt32Async(stream));

        var count = await PairingProtocol.ReadByteAsync(stream);
        if (count > MaxMonitors)
            throw new InvalidDataException($"Peer sent {count} monitors (max {MaxMonitors}).");
        var monitors = new List<CastMonitor>(count);
        for (var i = 0; i < count; i++)
        {
            monitors.Add(new CastMonitor(
                await PairingProtocol.ReadStringAsync(stream),
                await PairingProtocol.ReadStringAsync(stream),
                await ReadInt32Async(stream),
                await ReadInt32Async(stream),
                await PairingProtocol.ReadByteAsync(stream) == PairingProtocol.Yes));
        }

        return new CastSettings(quality, audio, placement, monitors);
    }

    private static async Task WriteInt32Async(Stream stream, int value)
    {
        var bytes = new byte[4];
        BinaryPrimitives.WriteInt32BigEndian(bytes, value);
        await PairingProtocol.WriteBytesAsync(stream, bytes);
    }

    private static async Task<int> ReadInt32Async(Stream stream) =>
        BinaryPrimitives.ReadInt32BigEndian(await PairingProtocol.ReadBytesAsync(stream, 4));
}
