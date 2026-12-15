using Mesh.Core;

namespace Mesh.Tests;

public class AacConfigurationTests
{
    [Fact]
    public void AndroidStereoConfigurationIs44100Hz() =>
        Assert.Equal(new AacConfiguration(44100, 2), AacConfiguration.Parse(new byte[] { 0x12, 0x10 }));

    [Fact]
    public void Mono48000HzIsAccepted() =>
        Assert.Equal(new AacConfiguration(48000, 1), AacConfiguration.Parse(new byte[] { 0x11, 0x88 }));

    [Theory]
    [InlineData(new byte[] { })]
    [InlineData(new byte[] { 0x12 })]
    [InlineData(new byte[] { 0xff, 0xff })]
    [InlineData(new byte[] { 0x12, 0x00 })]
    public void InvalidConfigurationIsRejected(byte[] bytes) =>
        Assert.Throws<InvalidDataException>(() => AacConfiguration.Parse(bytes));
}
