namespace Mesh.Core;

/// <summary>Five resolution ceilings shared by every Mesh cast control. Values remain in the
/// existing 0..100 wire field so older paired builds continue to understand settings.</summary>
public static class CastQualityTier
{
    public static readonly int[] Values = [0, 25, 50, 75, 100];
    public static readonly string[] Labels = ["144p", "360p", "720p", "1080p", "1440p"];
    public static readonly (int Width, int Height)[] Bounds =
        [(256, 144), (640, 360), (1280, 720), (1920, 1080), (2560, 1440)];

    public static int Index(int quality)
    {
        var index = 0;
        for (var i = 1; i < Values.Length; i++)
            if (Math.Abs(Values[i] - quality) < Math.Abs(Values[index] - quality)) index = i;
        return index;
    }

    public static (int Width, int Height) Fit(int sourceWidth, int sourceHeight, int quality)
    {
        var bounds = Bounds[Index(quality)];
        var shortSide = Math.Min(bounds.Width, bounds.Height);
        var sourceShort = Math.Min(sourceWidth, sourceHeight);
        if (sourceShort <= 0) return (2, 2);
        var scale = Math.Min(1.0, (double)shortSide / sourceShort);
        return (Math.Max(2, (int)Math.Round(sourceWidth * scale) & ~1),
            Math.Max(2, (int)Math.Round(sourceHeight * scale) & ~1));
    }
}
