using System.Text;

namespace Mesh.Core;

public static class ExplorerFiles
{
    public const int TextLimit = 1024 * 1024;
    public static async Task<(string Path, string Parent, IReadOnlyList<ExplorerEntry> Entries)> ListAsync(ExplorerEndpoint endpoint, string path, CancellationToken token = default)
    {
        var items = new List<ExplorerEntry>(); ExplorerPacket response;
        do
        {
            response = await endpoint.RequestAsync(new(Path: path, Offset: items.Count), token);
            var page = response.Entries ?? Array.Empty<ExplorerEntry>();
            items.AddRange(page);
            if (page.Count == 0) break;
        } while (items.Count < response.Size);
        return (response.Path, response.Target, items);
    }
    public static async Task<byte[]> ReadAllAsync(ExplorerEndpoint endpoint, ExplorerEntry entry, CancellationToken token = default)
    {
        if (entry.Size > TextLimit) throw new IOException("Text editor supports files up to 1 MiB. Copy larger files to edit in another app.");
        using var memory = new MemoryStream();
        await ReadToAsync(endpoint, entry, memory, null, token);
        return memory.ToArray();
    }
    public static string DecodeText(byte[] bytes)
    {
        if (bytes.Contains((byte)0)) throw new IOException("This is a binary file. Copy it to open in another app.");
        try { return new UTF8Encoding(false, true).GetString(bytes); }
        catch (DecoderFallbackException) { throw new IOException("The text editor supports UTF-8 files. Copy this file to edit in another app."); }
    }
    public static async Task ReadToAsync(ExplorerEndpoint endpoint, ExplorerEntry entry, Stream output, Action<long>? progress, CancellationToken token)
    {
        for (long offset = 0; offset < entry.Size;)
        {
            var reply = await endpoint.RequestAsync(new(Op: ExplorerOp.Read, Path: entry.Path, Offset: offset, Version: entry.Version), token);
            var data = reply.Data ?? Array.Empty<byte>();
            if (data.Length == 0 || data.Length > entry.Size - offset) throw new IOException("File changed or transfer ended early.");
            await output.WriteAsync(data, token); offset += data.Length; progress?.Invoke(offset);
        }
    }
    public static async Task<ExplorerEntry> WriteAsync(ExplorerEndpoint endpoint, string folder, string name, long size, string expected, Stream input,
        Action<long>? progress = null, CancellationToken token = default)
    {
        var begun = await endpoint.RequestAsync(new(Op: ExplorerOp.BeginWrite, Path: folder, Target: name, Size: size, Version: expected), token);
        bool committed = false;
        try
        {
            var buffer = new byte[ExplorerProtocol.ChunkSize]; long offset = 0;
            while (offset < size)
            {
                int count = await input.ReadAsync(buffer.AsMemory(0, (int)Math.Min(buffer.Length, size - offset)), token);
                if (count == 0) throw new IOException("Source file changed or ended early.");
                await endpoint.RequestAsync(new(Op: ExplorerOp.Write, Path: begun.Target, Offset: offset, Data: buffer.AsSpan(0, count).ToArray()), token);
                offset += count; progress?.Invoke(offset);
            }
            token.ThrowIfCancellationRequested();
            var completed = await endpoint.RequestAsync(new(Op: ExplorerOp.Commit, Path: begun.Target), token);
            committed = true; return completed.Entries!.Single();
        }
        finally
        {
            if (!committed) { try { await endpoint.RequestAsync(new(Op: ExplorerOp.Abort, Path: begun.Target)); } catch { } }
        }
    }
    public static async Task CopyAsync(ExplorerEndpoint source, ExplorerEntry entry, ExplorerEndpoint destination, string folder,
        Func<ExplorerEntry, Task<bool>> replace, Action<string, long, long>? progress, CancellationToken token, bool move = false, int depth = 0)
    {
        if (depth > 64) throw new IOException("Folder nesting is too deep.");
        if (folder.Length == 0) throw new IOException("Choose a destination folder first.");
        if (ReferenceEquals(source, destination) && (folder.Equals(entry.Path, StringComparison.OrdinalIgnoreCase) ||
            folder.StartsWith(entry.Path.TrimEnd('\\', '/') + "\\", StringComparison.OrdinalIgnoreCase) ||
            folder.StartsWith(entry.Path.TrimEnd('\\', '/') + "/", StringComparison.OrdinalIgnoreCase)))
            throw new IOException("A folder cannot be copied into itself.");
        var listing = await ListAsync(destination, folder, token);
        var existing = listing.Entries.FirstOrDefault(e => e.Name == entry.Name);
        if (ReferenceEquals(source, destination) && existing?.Path == entry.Path) throw new IOException("Source and destination are the same. Choose another folder.");
        if (entry.Directory)
        {
            string target;
            if (existing != null)
            {
                if (!existing.Directory) throw new IOException("A file already uses this folder name.");
                target = existing.Path;
            }
            else target = (await destination.RequestAsync(new(Op: ExplorerOp.Mkdir, Path: folder, Target: entry.Name), token)).Path;
            var children = await ListAsync(source, entry.Path, token);
            foreach (var child in children.Entries) await CopyAsync(source, child, destination, target, replace, progress, token, move, depth + 1);
        }
        else
        {
            if (existing != null && (existing.Directory || !await replace(existing))) throw new OperationCanceledException("Replacement cancelled.");
            // Relay one bounded chunk at a time: the complete file never lives in RAM.
            await using var relay = new ExplorerReadStream(source, entry, token);
            await WriteAsync(destination, folder, entry.Name, entry.Size, existing?.Version ?? "missing", relay,
                done => progress?.Invoke(entry.Name, done, entry.Size), token);
        }
        if (move)
        {
            var current = entry.Directory ? (await source.RequestAsync(new(Op: ExplorerOp.Stat, Path: entry.Path), token)).Entries!.Single() : entry;
            await source.RequestAsync(new(Op: ExplorerOp.Delete, Path: current.Path, Version: current.Version), token);
        }
    }
    private sealed class ExplorerReadStream(ExplorerEndpoint endpoint, ExplorerEntry entry, CancellationToken token) : Stream
    {
        private long _position;
        public override async ValueTask<int> ReadAsync(Memory<byte> buffer, CancellationToken cancellationToken = default)
        {
            if (_position >= entry.Size) return 0;
            var p = await endpoint.RequestAsync(new(Op: ExplorerOp.Read, Path: entry.Path, Offset: _position, Version: entry.Version), token);
            var bytes = p.Data ?? Array.Empty<byte>();
            if (bytes.Length > buffer.Length || bytes.Length > entry.Size - _position || bytes.Length == 0) throw new IOException("Source changed during transfer.");
            bytes.AsMemory().CopyTo(buffer); _position += bytes.Length; return bytes.Length;
        }
        public override bool CanRead => true; public override bool CanSeek => false; public override bool CanWrite => false;
        public override long Length => entry.Size; public override long Position { get => _position; set => throw new NotSupportedException(); }
        public override int Read(byte[] buffer, int offset, int count) => throw new NotSupportedException();
        public override void Flush() { } public override long Seek(long offset, SeekOrigin origin) => throw new NotSupportedException();
        public override void SetLength(long value) => throw new NotSupportedException(); public override void Write(byte[] buffer, int offset, int count) => throw new NotSupportedException();
    }
}
