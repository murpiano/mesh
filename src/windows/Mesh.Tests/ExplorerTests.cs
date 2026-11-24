using System.Security.Cryptography;
using Mesh.Core;

namespace Mesh.Tests;

public sealed class ExplorerTests : IDisposable
{
    private readonly string _root = Path.Combine(Path.GetTempPath(), "mesh-explorer-tests-" + Guid.NewGuid().ToString("N"));
    public ExplorerTests() => Directory.CreateDirectory(_root);
    public void Dispose() => Directory.Delete(_root, true);
    private ExplorerStore Store() => new(new[] { _root });
    private static ExplorerEndpoint Endpoint(ExplorerStore store) => new((q, ct) => store.ExecuteAsync(q, ct));

    [Fact]
    public async Task ProtocolRoundTripsUnicodeAndBinaryChunks()
    {
        var p = new ExplorerPacket("request-1", ExplorerOp.Write, true, "/папка", "target", 42, 123, "version", new byte[] { 0, 1, 255 },
            new[] { new ExplorerEntry("файл.txt", "/папка/файл.txt", false, 3, 1_234_567_890, "v1") });
        using var stream = new MemoryStream();
        await MeshMessage.WriteAsync(stream, new ExplorerMessage(p)); Assert.Equal("CwAAAJUFAQAAAAlyZXF1ZXN0LTEAAAALL9C/0LDQv9C60LAAAAAGdGFyZ2V0AAAAAAAAACoAAAAAAAAAewAAAAd2ZXJzaW9uAAAAAAAAAAMAAf8AAAABAAAADNGE0LDQudC7LnR4dAAAABgv0L/QsNC/0LrQsC/RhNCw0LnQuy50eHQAAAAAAAAAAAMAAAAASZYC0gAAAAJ2MQ==", Convert.ToBase64String(stream.ToArray())); stream.Position = 0;
        var read = Assert.IsType<ExplorerMessage>(await MeshMessage.ReadAsync(stream)).Packet;
        Assert.Equal(p.Id, read.Id); Assert.Equal(p.Path, read.Path); Assert.Equal(p.Op, read.Op);
        Assert.Equal(p.Data, read.Data); Assert.Equal(p.Entries, read.Entries); Assert.Equal(p.Offset, read.Offset);
    }
    [Theory]
    [InlineData(-1)]
    [InlineData(ExplorerProtocol.MaxPacketBytes + 1)]
    public async Task HostileLengthsRejectedBeforeAllocation(int size)
    {
        using var stream = new MemoryStream(); var bytes = new byte[4]; System.Buffers.Binary.BinaryPrimitives.WriteInt32BigEndian(bytes, size);
        stream.Write(bytes); stream.Position = 0;
        await Assert.ThrowsAsync<InvalidDataException>(() => ExplorerProtocol.ReadAsync(stream));
    }
    [Fact]
    public async Task PartialAndStaleWritesNeverReplaceTheOriginal()
    {
        using var store = Store(); var e = Endpoint(store);
        var path = Path.Combine(_root, "note.txt"); await File.WriteAllTextAsync(path, "old");
        var original = (await e.RequestAsync(new(Op: ExplorerOp.Stat, Path: path))).Entries!.Single();
        var begin = await e.RequestAsync(new(Op: ExplorerOp.BeginWrite, Path: _root, Target: "note.txt", Size: 6, Version: original.Version));
        await e.RequestAsync(new(Op: ExplorerOp.Write, Path: begin.Target, Data: "new"u8.ToArray()));
        Assert.Equal("old", await File.ReadAllTextAsync(path));
        await Assert.ThrowsAsync<IOException>(() => e.RequestAsync(new(Op: ExplorerOp.Commit, Path: begin.Target)));
        await e.RequestAsync(new(Op: ExplorerOp.Abort, Path: begin.Target));
        Assert.Empty(Directory.GetFiles(_root, ".mesh-upload-*"));
        begin = await e.RequestAsync(new(Op: ExplorerOp.BeginWrite, Path: _root, Target: "note.txt", Size: 3, Version: original.Version));
        await e.RequestAsync(new(Op: ExplorerOp.Write, Path: begin.Target, Data: "new"u8.ToArray()));
        await File.WriteAllTextAsync(path, "external edit");
        await Assert.ThrowsAsync<IOException>(() => e.RequestAsync(new(Op: ExplorerOp.Commit, Path: begin.Target)));
        await e.RequestAsync(new(Op: ExplorerOp.Abort, Path: begin.Target));
        Assert.Equal("external edit", await File.ReadAllTextAsync(path));
    }
    [Fact]
    public async Task CreateRenameReadDeleteAndPagedList()
    {
        using var store = Store(); var e = Endpoint(store);
        for (int i = 0; i < 270; i++) await File.WriteAllTextAsync(Path.Combine(_root, $"file-{i:D3}.txt"), "a");
        var listing = await ExplorerFiles.ListAsync(e, _root); Assert.Equal(270, listing.Entries.Count);
        var dir = await e.RequestAsync(new(Op: ExplorerOp.Mkdir, Path: _root, Target: "папка"));
        using var content = new MemoryStream("hello"u8.ToArray());
        var file = await ExplorerFiles.WriteAsync(e, dir.Path, "note.txt", 5, "missing", content);
        Assert.Equal("hello", ExplorerFiles.DecodeText(await ExplorerFiles.ReadAllAsync(e, file)));
        var renamed = await e.RequestAsync(new(Op: ExplorerOp.Rename, Path: file.Path, Target: "renamed.txt", Version: file.Version));
        Assert.True(File.Exists(renamed.Path));
        await e.RequestAsync(new(Op: ExplorerOp.Delete, Path: renamed.Path, Version: renamed.Entries!.Single().Version));
        await e.RequestAsync(new(Op: ExplorerOp.Delete, Path: dir.Path, Version: (await e.RequestAsync(new(Op: ExplorerOp.Stat, Path: dir.Path))).Entries!.Single().Version));
        Assert.False(Directory.Exists(dir.Path));
    }
    [Fact]
    public async Task LargeRecursiveMoveAcrossDevicesIsVerifiedAndLeavesNoTemporaryFiles()
    {
        var sourceRoot = Path.Combine(_root, "source"); var destRoot = Path.Combine(_root, "destination");
        Directory.CreateDirectory(sourceRoot); Directory.CreateDirectory(destRoot);
        var nested = Path.Combine(sourceRoot, "folder", "nested"); Directory.CreateDirectory(nested);
        var bytes = RandomNumberGenerator.GetBytes(3 * 1024 * 1024 + 7); await File.WriteAllBytesAsync(Path.Combine(nested, "large.bin"), bytes);
        using var a = new ExplorerStore(new[] { sourceRoot }); using var b = new ExplorerStore(new[] { destRoot });
        var ea = Endpoint(a); var eb = Endpoint(b);
        var entry = (await ExplorerFiles.ListAsync(ea, sourceRoot)).Entries.Single();
        await ExplorerFiles.CopyAsync(ea, entry, eb, destRoot, _ => Task.FromResult(true), null, default, move: true);
        Assert.Equal(SHA256.HashData(bytes), SHA256.HashData(await File.ReadAllBytesAsync(Path.Combine(destRoot, "folder", "nested", "large.bin"))));
        Assert.Empty(Directory.GetFileSystemEntries(sourceRoot));
        Assert.Empty(Directory.GetFiles(destRoot, ".mesh-upload-*", SearchOption.AllDirectories));
    }
    [Fact]
    public async Task TraversalAndSymbolicLinksAreRejectedAndNonemptyMoveSourceIsPreserved()
    {
        using var store = Store(); var e = Endpoint(store);
        await Assert.ThrowsAsync<IOException>(() => e.RequestAsync(new(Path: Path.GetDirectoryName(_root)!)));
        await Assert.ThrowsAsync<IOException>(() => e.RequestAsync(new(Op: ExplorerOp.Mkdir, Path: _root, Target: "../escape")));
        var nested = Path.Combine(_root, "nested"); Directory.CreateDirectory(nested); await File.WriteAllTextAsync(Path.Combine(nested, "keep.txt"), "keep");
        var item = (await e.RequestAsync(new(Op: ExplorerOp.Stat, Path: nested))).Entries!.Single();
        await Assert.ThrowsAsync<IOException>(() => e.RequestAsync(new(Op: ExplorerOp.Delete, Path: nested, Version: item.Version)));
        Assert.True(File.Exists(Path.Combine(nested, "keep.txt")));
        if (!OperatingSystem.IsWindows())
        {
            var link = Path.Combine(_root, "link"); Directory.CreateSymbolicLink(link, Path.GetTempPath());
            await Assert.ThrowsAsync<IOException>(() => e.RequestAsync(new(Path: link)));
            Directory.Delete(link);
        }
    }
    [Fact]
    public async Task DisposeRemovesAnUnfinishedTransfer()
    {
        var store = Store(); var e = Endpoint(store);
        await e.RequestAsync(new(Op: ExplorerOp.BeginWrite, Path: _root, Target: "new.bin", Size: 100, Version: "missing"));
        store.Dispose(); Assert.Empty(Directory.GetFiles(_root));
    }
}
