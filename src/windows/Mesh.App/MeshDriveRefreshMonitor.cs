using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Runtime.InteropServices;
using System.Threading;
using System.Threading.Tasks;
using Mesh.Core;

namespace Mesh.App;

/// <summary>Watches the phone folder while its drive is mapped. Windows WebDAV caches file
/// contents even when the server returns no-cache; invalidate that cache after phone edits.</summary>
internal sealed class MeshDriveRefreshMonitor : IDisposable
{
    private const uint UpdatedDirectory = 0x00001000;
    private const uint UpdatedItem = 0x00002000;
    private const uint DeletedItem = 0x00000004;
    private const uint PathW = 0x0005;
    private readonly MeshDriveManager _drives;
    private CancellationTokenSource? _stop;

    public MeshDriveRefreshMonitor(MeshDriveManager drives) => _drives = drives;

    public void Start(string peer, ExplorerEndpoint endpoint)
    {
        Stop();
        var stop = new CancellationTokenSource();
        _stop = stop;
        _ = Task.Run(() => MonitorAsync(peer, endpoint, stop.Token));
    }

    public void Stop()
    {
        _stop?.Cancel();
        _stop = null;
    }

    public void Dispose() => Stop();

    private async Task MonitorAsync(string peer, ExplorerEndpoint endpoint, CancellationToken token)
    {
        Dictionary<string, string>? previous = null;
        while (!token.IsCancellationRequested)
        {
            try
            {
                var drive = _drives.LetterFor(peer);
                if (drive == null) previous = null;
                else
                {
                    var current = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
                    var root = (await ExplorerFiles.ListAsync(endpoint, "", token)).Entries.Single();
                    await CollectAsync(endpoint, root.Path, "", current, token);
                    var changes = previous == null ? current.Keys.ToArray()
                        : current.Where(item => !previous.TryGetValue(item.Key, out var version) || version != item.Value)
                            .Select(item => item.Key).Concat(previous.Keys.Except(current.Keys, StringComparer.OrdinalIgnoreCase)).ToArray();
                    var changedDirectories = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
                    foreach (var path in changes)
                    {
                        token.ThrowIfCancellationRequested();
                        var url = $"http://127.0.0.1:{MeshWebDavBridge.Port}/{peer}/" +
                            string.Join('/', path.Split('/').Select(Uri.EscapeDataString));
                        var result = DavInvalidateCache(url);
                        if (result != 0) DebugLog.Write($"WebDAV cache invalidation failed: {path} error={result}");
                        var parent = Path.GetDirectoryName(path.Replace('/', '\\')) ?? "";
                        changedDirectories.Add(Path.Combine(drive + "\\", parent));
                        var parentUrl = $"http://127.0.0.1:{MeshWebDavBridge.Port}/{peer}/" +
                            (parent.Length == 0 ? "" : string.Join('/', parent.Replace('\\', '/').Split('/').Select(Uri.EscapeDataString)) + "/");
                        var parentResult = DavInvalidateCache(parentUrl);
                        if (parentResult != 0) DebugLog.Write($"WebDAV parent cache invalidation failed: {parent} error={parentResult}");
                        SHChangeNotify(UpdatedDirectory, PathW, Path.Combine(drive + "\\", parent), IntPtr.Zero);
                        if (current.ContainsKey(path))
                            SHChangeNotify(UpdatedItem, PathW, Path.Combine(drive + "\\", path.Replace('/', '\\')), IntPtr.Zero);
                        else
                            SHChangeNotify(DeletedItem, PathW, Path.Combine(drive + "\\", path.Replace('/', '\\')), IntPtr.Zero);
                    }
                    // The WebDAV redirector can keep a stale existence entry until the parent is
                    // enumerated, even after DavInvalidateCache succeeds. Refresh that listing.
                    foreach (var directory in changedDirectories)
                    {
                        try { _ = Directory.GetFileSystemEntries(directory); }
                        catch (IOException) { /* The phone may disconnect between poll and refresh. */ }
                        SHChangeNotify(UpdatedDirectory, PathW, directory, IntPtr.Zero);
                    }
                    previous = current;
                }
            }
            catch (OperationCanceledException) when (token.IsCancellationRequested) { break; }
            catch (Exception ex) { DebugLog.Write("Network drive refresh: " + ex.Message); }
            try { await Task.Delay(TimeSpan.FromSeconds(5), token); }
            catch (OperationCanceledException) { break; }
        }
    }

    private static async Task CollectAsync(ExplorerEndpoint endpoint, string folder, string relative,
        Dictionary<string, string> files, CancellationToken token, int depth = 0)
    {
        if (depth > 64 || files.Count > 10_000) throw new IOException("Shared folder scan limit exceeded.");
        foreach (var entry in (await ExplorerFiles.ListAsync(endpoint, folder, token)).Entries)
        {
            var path = relative.Length == 0 ? entry.Name : relative + "/" + entry.Name;
            if (entry.Directory) await CollectAsync(endpoint, entry.Path, path, files, token, depth + 1);
            else files[path] = entry.Version;
        }
    }

    [DllImport("Davclnt.dll", CharSet = CharSet.Unicode)]
    private static extern uint DavInvalidateCache(string urlName);

    [DllImport("shell32.dll", CharSet = CharSet.Unicode)]
    private static extern void SHChangeNotify(uint eventId, uint flags, string item1, IntPtr item2);
}
