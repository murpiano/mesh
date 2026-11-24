namespace Mesh.Core;

/// <summary>Centered, aspect-preserving video bounds, including deliberate Fill cropping.</summary>
public static class CastViewport
{
    public static (double X, double Y, double Width, double Height) Arrange(
        double viewportWidth, double viewportHeight, double pictureWidth, double pictureHeight, bool fill)
    {
        if (viewportWidth <= 0 || viewportHeight <= 0 || pictureWidth <= 0 || pictureHeight <= 0)
            return (0, 0, 0, 0);
        var sx = viewportWidth / pictureWidth;
        var sy = viewportHeight / pictureHeight;
        var scale = fill ? Math.Max(sx, sy) : Math.Min(sx, sy);
        var width = pictureWidth * scale;
        var height = pictureHeight * scale;
        return ((viewportWidth - width) / 2, (viewportHeight - height) / 2, width, height);
    }
}
