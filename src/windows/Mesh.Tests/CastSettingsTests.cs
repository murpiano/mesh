using Mesh.Core;
using Xunit;

namespace Mesh.Tests;

public class CastSettingsTests
{
    [Theory]
    [InlineData(0, 144)]
    [InlineData(25, 360)]
    [InlineData(50, 720)]
    [InlineData(75, 1080)]
    [InlineData(100, 1440)]
    public void QualityPresets_CapShortScreenSide(int quality, int expected)
    {
        var (width, height) = CastQualityTier.Fit(1600, 3560, quality);
        Assert.Equal(expected, width);
        Assert.True(height > width);
        Assert.Equal(0, height % 2);
    }

    [Fact]
    public void QualityPresets_DoNotUpscaleSmallerScreens()
    {
        Assert.Equal((720, 1280), CastQualityTier.Fit(720, 1280, 100));
    }

    private static CastSettings Sample() => new(
        Quality: 73,
        Audio: true,
        Placement: new CastPlacement(CastPlacementMode.Window, "monitor-2", 10, 20, 1280, 720),
        Monitors: new[]
        {
            new CastMonitor("monitor-1", "Dell U2720Q", 3840, 2160, true),
            new CastMonitor("monitor-2", "Laptop", 1920, 1080, false)
        });

    [Fact]
    public async Task EveryField_RoundTrips()
    {
        using var stream = new MemoryStream();
        var sent = Sample();
        await MeshMessage.WriteAsync(stream, new CastSettingsMessage("cast-1", sent));
        stream.Position = 0;

        var received = Assert.IsType<CastSettingsMessage>(await MeshMessage.ReadAsync(stream));

        Assert.Equal("cast-1", received.CastId);
        Assert.Equal(sent.Quality, received.Settings.Quality);
        Assert.True(received.Settings.Audio);
        Assert.Equal(sent.Placement, received.Settings.Placement);
        Assert.Equal(sent.Monitors, received.Settings.Monitors);
    }

    [Theory]
    [InlineData(CastWindowSize.Half, 960, 1080)]
    [InlineData(CastWindowSize.Quarter, 960, 540)]
    public async Task ReceiverRelativeWindowSize_RoundTripsAndUsesReceiverScreen(
        int preset, int expectedWidth, int expectedHeight)
    {
        var sent = Sample() with { Placement = CastWindowSize.Window(Sample().Placement, preset) };
        using var stream = new MemoryStream();
        await MeshMessage.WriteAsync(stream, new CastSettingsMessage("cast-1", sent));
        stream.Position = 0;

        var received = Assert.IsType<CastSettingsMessage>(await MeshMessage.ReadAsync(stream));
        Assert.Equal(sent.Placement, received.Settings.Placement);
        Assert.Equal((expectedWidth, expectedHeight),
            CastWindowSize.Resolve(received.Settings.Placement, 1920, 1080, 960, 540));
    }

    [Fact]
    public async Task InAppPlacement_RoundTripsWithoutChangingTheWireMode()
    {
        var sent = Sample() with { Placement = CastWindowSize.Window(Sample().Placement, CastWindowSize.InApp) };
        using var stream = new MemoryStream();
        await MeshMessage.WriteAsync(stream, new CastSettingsMessage("cast-1", sent));
        stream.Position = 0;
        var received = Assert.IsType<CastSettingsMessage>(await MeshMessage.ReadAsync(stream));
        Assert.Equal(CastPlacementMode.Window, received.Settings.Placement.Mode);
        Assert.Equal(CastWindowSize.InApp, received.Settings.Placement.Width);
        Assert.Equal(sent.Placement, received.Settings.Placement);
    }

    [Fact]
    public void NormalWindow_FillsScreenAndResetsMovedPositionAcrossPresets()
    {
        var moved = Sample().Placement with { X = 120, Y = 80 };
        Assert.Equal((1920, 1080), CastWindowSize.Resolve(
            CastWindowSize.Window(moved, 0), 1920, 1080, 960, 540));
        var quarter = CastWindowSize.Window(moved, CastWindowSize.Quarter);
        Assert.Equal((0, 0), (quarter.X, quarter.Y));
        Assert.Equal((960, 540), CastWindowSize.Resolve(quarter, 1920, 1080, 960, 540));
    }

    [Fact]
    public void WindowPresets_OpenAtChosenMonitorOrigin()
    {
        var previous = Sample().Placement with { MonitorId = "monitor-2", X = 120, Y = 80 };
        Assert.Equal((1920, 0), CastWindowSize.Position(previous, 1920, 0, 1920, 1080, 960, 540));
        var moved = previous with { X = 2100, Y = 100 };
        Assert.Equal((1920, 0), CastWindowSize.Position(moved, 1920, 0, 1920, 1080, 960, 540));
        Assert.Equal((1920, 0), CastWindowSize.Position(moved with { X = 3800, Y = 1000 },
            1920, 0, 1920, 1080, 960, 540));
    }

    [Theory]
    [InlineData(-5, 0)]
    [InlineData(250, 100)]
    [InlineData(50, 50)]
    public async Task Quality_IsClampedOnRead(int written, int expected)
    {
        using var stream = new MemoryStream();
        await MeshMessage.WriteAsync(stream, new CastSettingsMessage("cast-1", Sample() with { Quality = written }));
        stream.Position = 0;

        var received = Assert.IsType<CastSettingsMessage>(await MeshMessage.ReadAsync(stream));

        Assert.Equal(expected, received.Settings.Quality);
    }

    [Fact]
    public async Task MonitorList_LongerThanTheCap_IsRejected()
    {
        var monitors = Enumerable.Range(0, CastSettings.MaxMonitors + 1)
            .Select(i => new CastMonitor($"monitor-{i}", $"Screen {i}", 1920, 1080, i == 0))
            .ToArray();
        using var stream = new MemoryStream();

        await Assert.ThrowsAsync<ArgumentException>(() =>
            MeshMessage.WriteAsync(stream, new CastSettingsMessage("cast-1", Sample() with { Monitors = monitors })));
    }
}
