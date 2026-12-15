namespace Mesh.Core;

/// <summary>Local files reachable with this process's OS permissions. Uploads commit atomically.</summary>
public sealed class ExplorerStore : IDisposable
{
    private sealed record Upload(string Destination, string Temporary, string Expected, long Size, FileStream Stream);
    private readonly Dictionary<string, Upload> _uploads = new();
    private readonly string[] _roots;
    private readonly SemaphoreSlim _gate = new(1);
    private bool _disposed;
    public ExplorerStore(IEnumerable<string>? roots = null) => _roots = (roots ?? DriveInfo.GetDrives().Where(d => d.IsReady).Select(d => d.RootDirectory.FullName))
        .Select(Path.GetFullPath).ToArray();
    public async Task<ExplorerPacket> ExecuteAsync(ExplorerPacket request, CancellationToken token = default)
    {
        await _gate.WaitAsync(token);
        try
        {
            if (_disposed) throw new ObjectDisposedException(nameof(ExplorerStore));
            return await Task.Run(() => Execute(request), token);
        }
        catch (Exception ex) when (ex is not OperationCanceledException)
        { return new(request.Id, request.Op, Reply: true, Error: ex.Message); }
        finally { _gate.Release(); }
    }
    private ExplorerPacket Execute(ExplorerPacket q)
    {
        ExplorerPacket Answer(string path = "", string target = "", long size = 0, byte[]? data = null, IReadOnlyList<ExplorerEntry>? entries = null, string version = "") =>
            new(q.Id, q.Op, true, path, target, Size: size, Version: version, Data: data, Entries: entries);
        switch (q.Op)
        {
            case ExplorerOp.List:
            {
                if (q.Offset < 0 || q.Offset > int.MaxValue) throw new IOException("Invalid page offset.");
                var path = q.Path.Length == 0 ? "" : Resolve(q.Path);
                var items = path.Length == 0 ? _roots.Select(Entry).ToArray() : new DirectoryInfo(path).EnumerateFileSystemInfos()
                    .Where(f => !f.Name.StartsWith(".mesh-upload-", StringComparison.Ordinal)).Select(f => SafeEntry(f.FullName)).OfType<ExplorerEntry>()
                    .OrderByDescending(f => f.Directory).ThenBy(f => f.Name, StringComparer.OrdinalIgnoreCase).ToArray();
                return Answer(path, path.Length == 0 || IsRoot(path) ? "" : Path.GetDirectoryName(path) ?? "", items.Length,
                    entries: ExplorerProtocol.Page(items.Skip((int)q.Offset)));
            }
            case ExplorerOp.Stat: return Answer(entries: new[] { Entry(Resolve(q.Path)) });
            case ExplorerOp.Read:
            {
                var path = Resolve(q.Path); var before = Entry(path);
                if (before.Directory || before.Version != q.Version) throw new IOException("File changed. Refresh and try again.");
                if (q.Offset < 0 || q.Offset > before.Size) throw new IOException("Invalid read offset.");
                using var file = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.Read);
                file.Position = q.Offset;
                var bytes = new byte[(int)Math.Min(ExplorerProtocol.ChunkSize, before.Size - q.Offset)];
                file.ReadExactly(bytes);
                if (Entry(path).Version != q.Version) throw new IOException("File changed during transfer.");
                return Answer(path, size: before.Size, data: bytes, version: before.Version);
            }
            case ExplorerOp.BeginWrite:
            {
                if (_uploads.Count >= 4) throw new IOException("Too many unfinished transfers. Cancel a transfer first.");
                if (q.Size < 0) throw new IOException("Invalid file size.");
                var destination = Child(q.Path, q.Target);
                CheckVersion(destination, q.Version);
                var id = Guid.NewGuid().ToString("N");
                var temporary = Path.Combine(Path.GetDirectoryName(destination)!, ".mesh-upload-" + id + ".tmp");
                var stream = new FileStream(temporary, FileMode.CreateNew, FileAccess.Write, FileShare.None);
                _uploads.Add(id, new(destination, temporary, q.Version, q.Size, stream));
                return Answer(target: id);
            }
            case ExplorerOp.Write:
            {
                var u = UploadFor(q.Path); var data = q.Data ?? Array.Empty<byte>();
                if (data.Length > ExplorerProtocol.ChunkSize || u.Stream.Position != q.Offset || data.Length > u.Size - q.Offset)
                    throw new IOException("Transfer offset or length mismatch.");
                u.Stream.Write(data); return Answer(size: u.Stream.Position);
            }
            case ExplorerOp.Commit:
            {
                var u = UploadFor(q.Path);
                if (u.Stream.Position != u.Size) throw new IOException("Transfer is incomplete.");
                CheckVersion(u.Destination, u.Expected);
                u.Stream.Flush(true); u.Stream.Dispose();
                try { File.Move(u.Temporary, u.Destination, overwrite: u.Expected != "missing"); }
                catch { Abort(q.Path); throw; }
                _uploads.Remove(q.Path); return Answer(u.Destination, entries: new[] { Entry(u.Destination) });
            }
            case ExplorerOp.Abort: Abort(q.Path); return Answer();
            case ExplorerOp.Mkdir:
            {
                var path = Child(q.Path, q.Target);
                if (File.Exists(path) || Directory.Exists(path)) throw new IOException("An item with this name already exists.");
                Directory.CreateDirectory(path); return Answer(path, entries: new[] { Entry(path) });
            }
            case ExplorerOp.Rename:
            {
                var source = Resolve(q.Path); ProtectRoot(source); CheckVersion(source, q.Version);
                var destination = Child(Path.GetDirectoryName(source)!, q.Target);
                if (Directory.Exists(source)) Directory.Move(source, destination); else File.Move(source, destination);
                return Answer(destination, entries: new[] { Entry(destination) });
            }
            case ExplorerOp.Delete:
            {
                var path = Resolve(q.Path); ProtectRoot(path); CheckVersion(path, q.Version);
                if (Directory.Exists(path)) { if (q.Size == 1) DeleteDirectory(path); else Directory.Delete(path, false); } else File.Delete(path);
                return Answer();
            }
            default: throw new IOException("Unsupported file operation.");
        }
    }
    private static void DeleteDirectory(string path)
    {
        foreach (var item in new DirectoryInfo(path).EnumerateFileSystemInfos())
        {
            if ((item.Attributes & FileAttributes.ReparsePoint) != 0) throw new IOException("Symbolic links cannot be deleted recursively.");
            if (item is DirectoryInfo) DeleteDirectory(item.FullName); else item.Delete();
        }
        Directory.Delete(path);
    }
    private Upload UploadFor(string id) => _uploads.TryGetValue(id, out var value) ? value : throw new IOException("Transfer expired or disconnected. Start again.");
    private void Abort(string id)
    {
        if (!_uploads.Remove(id, out var u)) return;
        u.Stream.Dispose(); try { File.Delete(u.Temporary); } catch (IOException) { }
    }
    private string Child(string parent, string name)
    {
        if (parent.Length == 0) throw new IOException("Choose a destination folder first.");
        var stem = name.Split('.')[0].ToUpperInvariant();
        if (stem is "CON" or "PRN" or "AUX" or "NUL" || (stem.Length == 4 && (stem.StartsWith("COM") || stem.StartsWith("LPT")) && stem[3] is >= '1' and <= '9'))
            throw new IOException("This name is reserved by Windows.");
        if (string.IsNullOrWhiteSpace(name) || name is "." or ".." || name.EndsWith('.') || name.EndsWith(' ') || name.IndexOfAny(Path.GetInvalidFileNameChars()) >= 0 || name.Contains('/') || name.Contains('\\'))
            throw new IOException("Enter a valid file name without path separators.");
        var path = Resolve(parent);
        if (!Directory.Exists(path)) throw new IOException("Choose a destination folder.");
        return Resolve(Path.Combine(path, name));
    }
    private string Resolve(string value)
    {
        if (value.StartsWith("\\\\", StringComparison.Ordinal) || value.Contains(':') && !Path.IsPathFullyQualified(value)) throw new IOException("Use a local drive path.");
        var path = Path.GetFullPath(value);
        if (!_roots.Any(root => Within(path, root))) throw new UnauthorizedAccessException("Path is outside this device's storage.");
        for (string? part = path; part != null; part = Path.GetDirectoryName(part))
        {
            if ((File.Exists(part) || Directory.Exists(part)) && (File.GetAttributes(part) & FileAttributes.ReparsePoint) != 0)
                throw new IOException("Symbolic links and junctions are not supported.");
            if (IsRoot(part)) break;
        }
        // NTFS alternate data streams are not ordinary files.
        if (path.AsSpan(Math.Min(2, path.Length)).Contains(':')) throw new IOException("Alternate data streams are not supported.");
        return path;
    }
    private static bool Within(string path, string root) => string.Equals(path.TrimEnd(Path.DirectorySeparatorChar), root.TrimEnd(Path.DirectorySeparatorChar), StringComparison.OrdinalIgnoreCase) ||
        path.StartsWith(root.TrimEnd(Path.DirectorySeparatorChar) + Path.DirectorySeparatorChar, StringComparison.OrdinalIgnoreCase);
    private bool IsRoot(string path) => _roots.Any(r => string.Equals(r.TrimEnd(Path.DirectorySeparatorChar), path.TrimEnd(Path.DirectorySeparatorChar), StringComparison.OrdinalIgnoreCase));
    private void ProtectRoot(string path) { if (IsRoot(path)) throw new IOException("A storage root cannot be changed."); }
    private static ExplorerEntry? SafeEntry(string path) { try { return Entry(path); } catch (Exception ex) when (ex is IOException or UnauthorizedAccessException) { return null; } }
    private static ExplorerEntry Entry(string path)
    {
        var directory = Directory.Exists(path);
        FileSystemInfo item = directory ? new DirectoryInfo(path) : new FileInfo(path);
        if (!item.Exists) throw new FileNotFoundException("File or folder no longer exists.", path);
        var size = item is FileInfo file ? file.Length : 0;
        var stamp = new DateTimeOffset(item.LastWriteTimeUtc).ToUnixTimeMilliseconds();
        var version = $"{item.LastWriteTimeUtc.Ticks}:{size}";
        return new(string.IsNullOrEmpty(item.Name) ? path : item.Name, path, directory, size, stamp, version);
    }
    private static void CheckVersion(string path, string expected)
    {
        var exists = File.Exists(path) || Directory.Exists(path);
        if (expected == "missing") { if (exists) throw new IOException("An item with this name already exists."); }
        else if (!exists || string.IsNullOrEmpty(expected) || Entry(path).Version != expected) throw new IOException("File changed. Refresh before overwriting or deleting it.");
    }
    public void Dispose()
    {
        _gate.Wait();
        try { _disposed = true; foreach (var id in _uploads.Keys.ToArray()) Abort(id); }
        finally { _gate.Release(); }
    }
}
