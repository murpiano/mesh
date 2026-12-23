using System;
using System.IO;
using System.Linq;
using System.Net;
using System.Threading;
using System.Threading.Tasks;
using Mesh.Core;
using RikRealization.ClassicCast.Media;
using RikRealization.ClassicCast.Protocol.Discovery;

namespace Mesh.App;

/// <summary>Starts the Cast Streaming receiver already built into Google Cast TVs.</summary>
internal static class GoogleCastMirror
{
    public static bool IsEncoderAvailable => FindFfmpeg() != null;

    public static async Task<MirroringSession> StartAsync(DiscoveredDevice route,
        CastSettings settings, CancellationToken token)
    {
        var ffmpeg = FindFfmpeg() ?? throw new IOException(
            "FFmpeg is missing. Install FFmpeg or put ffmpeg.exe next to Mesh.App.exe.");
        if (!IPAddress.TryParse(route.IpAddress, out var address))
            throw new IOException("The TV has no valid network address.");

        var display = DisplayEnumerator.Enumerate()
            .FirstOrDefault(d => d.Name == settings.Placement.MonitorId);
        if (display == null)
            throw new IOException("The selected screen is no longer available.");

        var device = new CastDevice
        {
            Id = route.Uuid.Replace("google-cast:", "", StringComparison.Ordinal),
            FriendlyName = route.Name,
            Model = "Google Cast TV",
            Address = address,
            Port = route.Port,
            InstanceName = route.Uuid,
            Txt = new System.Collections.Generic.Dictionary<string, string> { ["ca"] = "4" }
        };

        var tier = CastQualityTier.Index(settings.Quality);
        var options = new MirroringOptions
        {
            FfmpegPath = ffmpeg,
            IncludeAudio = settings.Audio,
            // Keep the high-resolution tier at 30 fps for broad receiver compatibility.
            FrameRate = tier == 3 ? 30 : 60,
            BitRateKbps = new[] { 400, 1000, 4600, 5000 }[tier],
            TargetDelay = TimeSpan.FromMilliseconds(40),
            Scale = CastQualityTier.Fit(display.Width, display.Height, settings.Quality)
        };
        return await MirroringSession.StartAsync(device, CaptureTarget.FromDisplay(display), options, token);
    }

    private static string? FindFfmpeg()
    {
        var local = Path.Combine(AppContext.BaseDirectory, "ffmpeg.exe");
        if (File.Exists(local)) return local;

        var path = Environment.GetEnvironmentVariable("PATH") ?? "";
        foreach (var directory in path.Split(Path.PathSeparator, StringSplitOptions.RemoveEmptyEntries))
        {
            try
            {
                var candidate = Path.Combine(directory.Trim('"'), "ffmpeg.exe");
                if (File.Exists(candidate)) return candidate;
            }
            catch (ArgumentException) { }
        }
        return null;
    }
}
