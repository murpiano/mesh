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

    [Fact]
    public void LocalFolderIsOnePerDevice()
    {
        var path = SharedFolder.OpenLocal(_root);
        Assert.Equal(Path.Combine(_root, "my-mesh"), path);
        Assert.True(Directory.Exists(path));
        Assert.Equal(path, SharedFolder.OpenLocal(_root));
    }

    [Fact]
    public void LocalFolderFollowsDeviceNameWithoutLosingFiles()
    {
        var old = SharedFolder.OpenLocal(_root, "PC");
        File.WriteAllText(Path.Combine(old, "note.txt"), "kept");
        var renamed = SharedFolder.OpenLocal(_root, "Studio PC", "PC");
        Assert.Equal(Path.Combine(_root, "mesh-Studio PC"), renamed);
        Assert.Equal("kept", File.ReadAllText(Path.Combine(renamed, "note.txt")));
        Assert.False(Directory.Exists(old));
    }

    [Fact]
    public void ExistingTargetKeepsBothFilesWhenDeviceIsRenamed()
    {
        var old = SharedFolder.OpenLocal(_root, "Old");
        File.WriteAllText(Path.Combine(old, "note.txt"), "old");
        var target = Path.Combine(_root, "mesh-New");
        Directory.CreateDirectory(target);
        File.WriteAllText(Path.Combine(target, "note.txt"), "new");
        SharedFolder.OpenLocal(_root, "New", "Old");
        Assert.Equal("new", File.ReadAllText(Path.Combine(target, "note.txt")));
        Assert.Equal("old", File.ReadAllText(Path.Combine(target, "note.txt (from previous 1)")));
    }
}
