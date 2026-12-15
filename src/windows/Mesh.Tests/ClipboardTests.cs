using Mesh.Core;

namespace Mesh.Tests;

public sealed class ClipboardTests
{
    [Fact]
    public async Task WireFormatMatchesAndroidAndRoundTripsUnicode()
    {
        using var stream = new MemoryStream();
        var packet = new ClipboardPacket("q", true, "Hi");
        await MeshMessage.WriteAsync(stream, new ClipboardMessage(packet));
        Assert.Equal("0D00000001710100000002486900000000", Convert.ToHexString(stream.ToArray()));
        stream.Position = 0;
        Assert.Equal(packet, Assert.IsType<ClipboardMessage>(await MeshMessage.ReadAsync(stream)).Packet);
        stream.SetLength(0);
        packet = packet with { Text = "Буфер 👋\nстрока" };
        await MeshMessage.WriteAsync(stream, new ClipboardMessage(packet)); stream.Position = 0;
        Assert.Equal(packet, Assert.IsType<ClipboardMessage>(await MeshMessage.ReadAsync(stream)).Packet);
        Assert.False(new ClipboardMessage(packet).Replayable);
    }

    [Theory]
    [InlineData("0D000000017101FFFFFFFF")]
    [InlineData("0D00000001710100100001")]
    [InlineData("0D00000001710200000000")]
    public async Task RejectsInvalidLengthsAndReplyFlags(string hex)
    {
        using var stream = new MemoryStream(Convert.FromHexString(hex));
        await Assert.ThrowsAsync<InvalidDataException>(() => MeshMessage.ReadAsync(stream));
    }

    [Fact]
    public async Task OversizedOrMalformedRequestDoesNotWritePartialFrame()
    {
        using var stream = new MemoryStream();
        await Assert.ThrowsAsync<InvalidDataException>(() => MeshMessage.WriteAsync(stream,
            new ClipboardMessage(new ClipboardPacket("q", true, new string('x', ClipboardProtocol.MaxTextBytes + 1)))));
        await Assert.ThrowsAsync<InvalidDataException>(() => MeshMessage.WriteAsync(stream,
            new ClipboardMessage(new ClipboardPacket("q", Text: "not a request"))));
        Assert.Equal(0, stream.Length);
    }

    [Fact]
    public async Task RequestCopiesOnlyRequestedTextAndPropagatesForegroundError()
    {
        ClipboardPeer? a = null, b = null;
        a = new ClipboardPeer(packet => b!.ReceiveAsync(packet), () => "PC text");
        b = new ClipboardPeer(packet => a.ReceiveAsync(packet), () => "Телефон");
        using (a) using (b)
        {
            Assert.Equal("Телефон", await a.RequestAsync());
            Assert.Equal("PC text", await b.RequestAsync());
        }
        ClipboardPeer? requester = null;
        using var phone = new ClipboardPeer(packet => requester!.ReceiveAsync(packet),
            () => throw new IOException("Open Mesh on the phone."));
        using var caller = requester = new ClipboardPeer(phone.ReceiveAsync, () => "unused");
        Assert.Equal("Open Mesh on the phone.", (await Assert.ThrowsAsync<IOException>(() => caller.RequestAsync())).Message);
    }

    [Fact]
    public async Task UnsolicitedRepliesAreIgnoredAndDisconnectCancelsPendingRequest()
    {
        using var peer = new ClipboardPeer(_ => Task.CompletedTask, () => "unused");
        var request = peer.RequestAsync();
        await peer.ReceiveAsync(new("wrong-id", true, "must not be copied"));
        Assert.False(request.IsCompleted);
        await Assert.ThrowsAsync<IOException>(() => peer.RequestAsync());
        peer.Dispose();
        await Assert.ThrowsAsync<IOException>(() => request);
    }
}
