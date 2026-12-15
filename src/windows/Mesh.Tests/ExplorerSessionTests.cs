using System.Security.Cryptography;
using Mesh.Core;

namespace Mesh.Tests;

public sealed class ExplorerSessionTests : IClassFixture<TwoIdentitiesFixture>
{
    private readonly TwoIdentitiesFixture _identities;
    public ExplorerSessionTests(TwoIdentitiesFixture identities) => _identities = identities;
    [Fact]
    public async Task FileRpcTransfersBinaryOverTlsAndNeverQueuesAFileCommandAfterDisconnect()
    {
        var root = Path.Combine(Path.GetTempPath(), "mesh-explorer-tls-" + Guid.NewGuid().ToString("N")); Directory.CreateDirectory(root);
        using var listener = new PairingListener();
        var accept = listener.AcceptAsync(_identities.CertA);
        using var dialing = await PairingSession.ConnectAsync(_identities.CertB, "127.0.0.1", listener.Port);
        using var accepting = await accept;
        var a = accepting.DetachTransport(); var b = dialing.DetachTransport();
        MeshSession? server = null, client = null;
        using var storeServer = new ExplorerStore(new[] { root }); using var storeClient = new ExplorerStore(new[] { root });
        using var peerServer = new ExplorerPeer(storeServer, packet => server!.SendAsync(new ExplorerMessage(packet)));
        using var peerClient = new ExplorerPeer(storeClient, packet => client!.SendAsync(new ExplorerMessage(packet)));
        server = MeshSession.FromTransport(a.Client, a.Stream, "client", "127.0.0.1", listener.Port,
            message => { if (message is ExplorerMessage p) peerServer.Receive(p.Packet); }, heartbeatInterval: TimeSpan.FromMilliseconds(100), idleTimeout: TimeSpan.FromSeconds(3));
        client = MeshSession.FromTransport(b.Client, b.Stream, "server", "127.0.0.1", listener.Port,
            message => { if (message is ExplorerMessage p) peerClient.Receive(p.Packet); }, heartbeatInterval: TimeSpan.FromMilliseconds(100), idleTimeout: TimeSpan.FromSeconds(3));
        try
        {
            var bytes = RandomNumberGenerator.GetBytes(2 * 1024 * 1024 + 31);
            using var input = new MemoryStream(bytes);
            var written = await ExplorerFiles.WriteAsync(peerClient.Remote, root, "network.bin", bytes.Length, "missing", input);
            using var downloaded = new MemoryStream();
            await ExplorerFiles.ReadToAsync(peerClient.Remote, written, downloaded, null, default);
            Assert.Equal(SHA256.HashData(bytes), SHA256.HashData(downloaded.ToArray()));
            Assert.Equal(MeshSessionState.Connected, client.State);
            Assert.Equal(MeshSessionState.Connected, server.State);
            server.Dispose();
            for (int i = 0; i < 100 && client.State == MeshSessionState.Connected; i++) await Task.Delay(10);
            Assert.NotEqual(MeshSessionState.Connected, client.State);
            await Assert.ThrowsAnyAsync<Exception>(() => client.SendAsync(new ExplorerMessage(new(Op: ExplorerOp.Delete, Path: written.Path, Version: written.Version))));
            Assert.DoesNotContain(await client.DrainPendingSendsAsync(), p => p is ExplorerMessage);
            await Assert.ThrowsAnyAsync<Exception>(() => client.SendAsync(new ClipboardMessage(new ClipboardPacket("late"))));
            Assert.DoesNotContain(await client.DrainPendingSendsAsync(), p => p is ClipboardMessage);
            await Assert.ThrowsAnyAsync<Exception>(() => client.SendAsync(new CastStartMessage("expired")));
            Assert.DoesNotContain(await client.DrainPendingSendsAsync(), p => p is CastStartMessage);
            Assert.True(File.Exists(written.Path));
        }
        finally { server.Dispose(); client.Dispose(); peerServer.Dispose(); peerClient.Dispose(); storeServer.Dispose(); storeClient.Dispose(); Directory.Delete(root, true); }
    }
}
