using Mesh.Core;

namespace Mesh.Tests;

public sealed class SharedFolderTests : IDisposable
{
    private readonly string _root = Path.Combine(Path.GetTempPath(), "mesh-shared-" + Guid.NewGuid().ToString("N"));
    public void Dispose() { if (Directory.Exists(_root)) Directory.Delete(_root, true); }

    [Fact]
    public async Task BothViewsSeeOneFolderAndCannotAccessAnotherPair()
    {
        var root = SharedFolder.Open(_root, "phone-a");
        var otherRoot = SharedFolder.Open(_root, "phone-b");
        await File.WriteAllTextAsync(Path.Combine(otherRoot, "private.txt"), "not shared with a");
        using var store = new ExplorerStore(new[] { root });
        var host = new ExplorerEndpoint((q, token) => store.ExecuteAsync(q, token));
        using var remote = new ExplorerStore(new[] { Path.Combine(_root, "unused") });
        ExplorerPeer? server = null, client = null;
        server = new ExplorerPeer(store, packet => { client!.Receive(packet); return Task.CompletedTask; });
        client = new ExplorerPeer(remote, packet => { server.Receive(packet); return Task.CompletedTask; });
        using (server) using (client)
        {
            var listing = await ExplorerFiles.ListAsync(client.Remote, "");
            Assert.Equal(root, listing.Entries.Single().Path);
            await client.Remote.RequestAsync(new(Op: ExplorerOp.Mkdir, Path: root, Target: "from-phone"));
            Assert.Equal("from-phone", (await ExplorerFiles.ListAsync(host, root)).Entries.Single().Name);
            await Assert.ThrowsAsync<IOException>(() => client.Remote.RequestAsync(new(Op: ExplorerOp.List, Path: otherRoot)));
            await Assert.ThrowsAsync<IOException>(() => client.Remote.RequestAsync(new(Op: ExplorerOp.List, Path: Path.Combine(root, ".."))));
            await Assert.ThrowsAsync<IOException>(() => client.Remote.RequestAsync(new(Op: ExplorerOp.Delete, Path: root)));
        }
        Assert.True(Directory.Exists(Path.Combine(SharedFolder.Open(_root, "phone-a"), "from-phone")));
        Assert.True(File.Exists(Path.Combine(otherRoot, "private.txt")));
    }

    [Fact]
    public void HostIsStableAndPeerNamesCannotEscapeTheDataFolder()
    {
        Assert.True(SharedFolder.IsHost("a", "b"));
        Assert.False(SharedFolder.IsHost("b", "a"));
        var path = SharedFolder.Open(_root, "../../unsafe");
        Assert.Equal(Path.Combine(_root, "Shared"), Path.GetDirectoryName(path));
        Assert.Equal(path, SharedFolder.Open(_root, "../../unsafe"));
        Assert.NotEqual(path, SharedFolder.Open(_root, "different-peer"));
    }
}
