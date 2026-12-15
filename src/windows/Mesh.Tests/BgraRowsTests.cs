using Mesh.Core;

namespace Mesh.Tests;

public class BgraRowsTests
{
    [Fact]
    public void BottomUpRowsBecomeTopDownWithoutMirroringLeftAndRight()
    {
        byte[] pixels = { 5, 6, 7, 8, 3, 4, 9, 10, 1, 2, 11, 12 };
        BgraRows.FlipVertical(pixels, 4, 3);
        Assert.Equal(new byte[] { 1, 2, 11, 12, 3, 4, 9, 10, 5, 6, 7, 8 }, pixels);
    }

    [Fact]
    public void TwoFlipsRestoreTheOriginalIncludingRowPadding()
    {
        var original = Enumerable.Range(0, 24).Select(i => (byte)i).ToArray();
        var pixels = original.ToArray();
        BgraRows.FlipVertical(pixels, 8, 3);
        BgraRows.FlipVertical(pixels, 8, 3);
        Assert.Equal(original, pixels);
    }

    [Fact]
    public void IncompleteBufferIsRejected() =>
        Assert.Throws<ArgumentOutOfRangeException>(() => BgraRows.FlipVertical(new byte[7], 4, 2));
}
