using Mesh.Core;
using Xunit;

namespace Mesh.Tests;

public class CastViewportTests
{
    [Theory]
    [InlineData(1920, 1080, 2672, 1200, true)]
    [InlineData(1920, 1080, 1200, 2672, true)]
    [InlineData(960, 540, 2672, 1200, false)]
    [InlineData(360, 900, 2672, 1200, true)]
    [InlineData(1920, 1080, 1920, 864, true)]
    public void PictureAndCropStayCentered(double vw, double vh, double pw, double ph, bool fill)
    {
        var bounds = CastViewport.Arrange(vw, vh, pw, ph, fill);
        Assert.Equal(vw / 2, bounds.X + bounds.Width / 2, 6);
        Assert.Equal(vh / 2, bounds.Y + bounds.Height / 2, 6);
        Assert.Equal(pw / ph, bounds.Width / bounds.Height, 6);
        if (fill) { Assert.True(bounds.Width >= vw - .001); Assert.True(bounds.Height >= vh - .001); }
        else { Assert.True(bounds.Width <= vw + .001); Assert.True(bounds.Height <= vh + .001); }
    }
}
