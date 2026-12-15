using Mesh.Core;

namespace Mesh.Tests;

public sealed class ControlProtocolTests
{
    [Fact]
    public async Task WireFixtureMatchesAndroidAndCommandsNeverReplay()
    {
        var packet = new ControlPacket(Id: "q");
        using var stream = new MemoryStream();
        await MeshMessage.WriteAsync(stream, new ControlMessage(packet));
        var expected = "0C0000001F" + "0100" + "0000000171" + "00000000" +
            "00000000" + "0000000000000000" + "00000000" + "00000000";
        Assert.Equal(expected, Convert.ToHexString(stream.ToArray()));
        stream.Position = 0;
        var result = Assert.IsType<ControlMessage>(await MeshMessage.ReadAsync(stream));
        Assert.Equal(ControlProtocol.Encode(packet), ControlProtocol.Encode(result.Packet));
        Assert.False(result.Replayable);
    }

    [Fact]
    public void ReplyUnicodeListsSignedValuesAndUnknownOperationsRoundTrip()
    {
        var packet = new ControlPacket("request", (ControlOp)255, true, "Экран 👋", "window", -2,
            [new ControlItem("id", "Окно", "detail", -1)], "denied");
        var result = ControlProtocol.Decode(ControlProtocol.Encode(packet));
        Assert.Equal(packet.Text, result.Text);
        Assert.Equal(packet.Number, result.Number);
        Assert.Equal(packet.Op, result.Op);
        Assert.Equal(packet.List[0], result.List[0]);
        Assert.Equal(ControlProtocol.Encode(packet), ControlProtocol.Encode(result));
    }

    [Fact]
    public async Task InvalidFlagsTrailingBytesTruncationAndLengthsAreRejected()
    {
        var valid = ControlProtocol.Encode(new ControlPacket(Id: "q"));
        var flag = (byte[])valid.Clone(); flag[1] = 2;
        var stringLength = (byte[])valid.Clone(); stringLength[2] = 127;
        var count = (byte[])valid.Clone(); count[^1] = 255;
        foreach (var bytes in new[] { flag, valid.Concat(new byte[] { 0 }).ToArray(), valid[..^1], stringLength, count })
            Assert.True(Record.Exception(() => ControlProtocol.Decode(bytes)) is InvalidDataException or EndOfStreamException);
        foreach (var length in new[] { -1, ControlProtocol.MaxPacketBytes + 1 })
        {
            var bytes = new byte[4];
            System.Buffers.Binary.BinaryPrimitives.WriteInt32BigEndian(bytes, length);
            using var stream = new MemoryStream(bytes);
            await Assert.ThrowsAsync<InvalidDataException>(() => ControlProtocol.ReadAsync(stream));
        }
    }

    [Fact]
    public async Task OutboundBoundsFailBeforeWritingPartialMessage()
    {
        var large = new string('x', ControlProtocol.MaxStringBytes);
        var packets = new[] {
            new ControlPacket(Text: large + "x"),
            new ControlPacket(Items: Enumerable.Repeat(new ControlItem("", ""), ControlProtocol.MaxItems + 1).ToArray()),
            new ControlPacket(Text: large, Arg: large, Items: [new ControlItem(large, large)])
        };
        foreach (var packet in packets)
        {
            using var stream = new MemoryStream();
            await Assert.ThrowsAsync<InvalidDataException>(() => MeshMessage.WriteAsync(stream, new ControlMessage(packet)));
            Assert.Equal(0, stream.Length);
        }
    }
}
