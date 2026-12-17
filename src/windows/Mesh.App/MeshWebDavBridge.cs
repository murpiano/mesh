using System;
using System.IO;
using System.Linq;
using System.Net;
using System.Text;
using System.Threading;
using System.Threading.Tasks;
using System.Xml.Linq;
using Mesh.Core;

namespace Mesh.App;

/// <summary>Loopback WebDAV gateway. The Windows redirector sees a network drive; all file
/// operations go through the paired Mesh session. No phone content is mirrored on the PC.</summary>
internal sealed class MeshWebDavBridge : IDisposable
{
    public const int Port = 59331;
    private static readonly XNamespace Dav = "DAV:";
    private readonly Func<string, ExplorerEndpoint?> _endpointForPeer;
    private readonly HttpListener _listener = new();
    private readonly CancellationTokenSource _stop = new();

    public MeshWebDavBridge(Func<string, ExplorerEndpoint?> endpointForPeer)
    {
        _endpointForPeer = endpointForPeer;
        _listener.Prefixes.Add($"http://127.0.0.1:{Port}/");
        _listener.Start();
        _ = Task.Run(ListenAsync);
    }

    public void Dispose() { _stop.Cancel(); _listener.Close(); }

    private async Task ListenAsync()
    {
        while (!_stop.IsCancellationRequested)
        {
            HttpListenerContext context;
            try { context = await _listener.GetContextAsync(); }
            catch (Exception) when (_stop.IsCancellationRequested) { break; }
            _ = Task.Run(() => HandleAsync(context));
        }
    }

    private async Task HandleAsync(HttpListenerContext context)
    {
        var request = context.Request;
        var response = context.Response;
        response.AddHeader("Cache-Control", "no-store, no-cache, must-revalidate");
        response.AddHeader("MS-Author-Via", "DAV");
        try
        {
            if (request.HttpMethod == "OPTIONS")
            {
                response.AddHeader("DAV", "1,2");
                response.AddHeader("Allow", "OPTIONS, PROPFIND, HEAD, GET, PUT, MKCOL, DELETE, MOVE, COPY, LOCK, UNLOCK, PROPPATCH");
                response.StatusCode = 200;
                return;
            }
            var (peer, segments) = ParsePath(request.Url!);
            var endpoint = _endpointForPeer(peer);
            if (endpoint == null) { response.StatusCode = 503; response.StatusDescription = "Mesh device is offline"; return; }
            var (root, entry) = await ResolveAsync(endpoint, segments, _stop.Token);
            var path = entry?.Path ?? root.Path;
            switch (request.HttpMethod)
            {
                case "PROPFIND":
                {
                    if (entry == null && segments.Length > 0) { response.StatusCode = 404; break; }
                    var target = entry ?? root;
                    var depth = request.Headers["Depth"];
                    var children = target.Directory && depth != "0"
                        ? (await ExplorerFiles.ListAsync(endpoint, target.Path, _stop.Token)).Entries
                        : Array.Empty<ExplorerEntry>();
                    var rootHref = request.Url!.GetLeftPart(UriPartial.Authority) + request.Url.AbsolutePath.TrimEnd('/') + "/";
                    var xml = new XElement(Dav + "multistatus",
                        PropertyResponse(target, request.Url.GetLeftPart(UriPartial.Authority) + request.Url.AbsolutePath),
                        children.Select(child => PropertyResponse(child, rootHref + Uri.EscapeDataString(child.Name) + (child.Directory ? "/" : ""))));
                    await WriteXmlAsync(response, xml, 207);
                    break;
                }
                case "HEAD":
                case "GET":
                {
                    if (entry == null || entry.Directory) { response.StatusCode = 404; break; }
                    response.ContentType = "application/octet-stream";
                    response.ContentLength64 = entry.Size;
                    response.AddHeader("ETag", '"' + entry.Version + '"');
                    if (request.HttpMethod == "GET") await ExplorerFiles.ReadToAsync(endpoint, entry, response.OutputStream, null, _stop.Token);
                    break;
                }
                case "PUT":
                {
                    if (segments.Length == 0) { response.StatusCode = 403; break; }
                    var parent = await ParentAsync(endpoint, root, segments, _stop.Token);
                    var size = request.ContentLength64;
                    if (size >= 0)
                        await ExplorerFiles.WriteAsync(endpoint, parent.Path, segments[^1], size,
                            entry?.Version ?? "missing", request.InputStream, token: _stop.Token);
                    else
                    {
                        var temp = Path.GetTempFileName();
                        try
                        {
                            await using (var output = File.Create(temp)) await request.InputStream.CopyToAsync(output, _stop.Token);
                            await using var input = File.OpenRead(temp);
                            await ExplorerFiles.WriteAsync(endpoint, parent.Path, segments[^1], input.Length,
                                entry?.Version ?? "missing", input, token: _stop.Token);
                        }
                        finally { File.Delete(temp); }
                    }
                    response.StatusCode = entry == null ? 201 : 204;
                    break;
                }
                case "MKCOL":
                {
                    if (entry != null) { response.StatusCode = 405; break; }
                    var parent = await ParentAsync(endpoint, root, segments, _stop.Token);
                    await endpoint.RequestAsync(new(Op: ExplorerOp.Mkdir, Path: parent.Path, Target: segments[^1]), _stop.Token);
                    response.StatusCode = 201;
                    break;
                }
                case "DELETE":
                {
                    if (entry == null) { response.StatusCode = 404; break; }
                    if (segments.Length == 0) { response.StatusCode = 403; break; }
                    await endpoint.RequestAsync(new(Op: ExplorerOp.Delete, Path: path, Version: entry.Version,
                        Size: entry.Directory ? 1 : 0), _stop.Token);
                    response.StatusCode = 204;
                    break;
                }
                case "MOVE":
                case "COPY":
                {
                    if (entry == null || segments.Length == 0) { response.StatusCode = 404; break; }
                    var destination = new Uri(request.Headers["Destination"] ?? throw new IOException("Destination missing."));
                    var (destinationPeer, destinationSegments) = ParsePath(destination);
                    if (destinationPeer != peer || destinationSegments.Length == 0)
                        throw new IOException("Destination is outside this shared folder.");
                    if (segments.SequenceEqual(destinationSegments, StringComparer.OrdinalIgnoreCase))
                    { response.StatusCode = request.HttpMethod == "MOVE" ? 204 : 403; break; }
                    var destinationParent = await ParentAsync(endpoint, root, destinationSegments, _stop.Token);
                    var (_, existing) = await ResolveAsync(endpoint, destinationSegments, _stop.Token);
                    if (existing != null)
                    {
                        if (request.Headers["Overwrite"] == "F") { response.StatusCode = 412; break; }
                        await endpoint.RequestAsync(new(Op: ExplorerOp.Delete, Path: existing.Path,
                            Version: existing.Version, Size: existing.Directory ? 1 : 0), _stop.Token);
                    }
                    if (request.HttpMethod == "MOVE" && segments.SkipLast(1).SequenceEqual(destinationSegments.SkipLast(1)))
                        await endpoint.RequestAsync(new(Op: ExplorerOp.Rename, Path: entry.Path,
                            Target: destinationSegments[^1], Version: entry.Version), _stop.Token);
                    else
                    {
                        await ExplorerFiles.CopyAsync(endpoint, entry, endpoint, destinationParent.Path,
                            _ => Task.FromResult(true), null, _stop.Token, move: request.HttpMethod == "MOVE");
                        if (entry.Name != destinationSegments[^1])
                        {
                            var copied = (await ExplorerFiles.ListAsync(endpoint, destinationParent.Path, _stop.Token)).Entries
                                .First(e => e.Name == entry.Name);
                            await endpoint.RequestAsync(new(Op: ExplorerOp.Rename, Path: copied.Path,
                                Target: destinationSegments[^1], Version: copied.Version), _stop.Token);
                        }
                    }
                    response.StatusCode = existing == null ? 201 : 204;
                    break;
                }
                case "LOCK":
                {
                    var token = "opaquelocktoken:" + Guid.NewGuid().ToString("D");
                    response.AddHeader("Lock-Token", "<" + token + ">");
                    response.AddHeader("Timeout", "Second-3600");
                    await WriteXmlAsync(response, new XElement(Dav + "prop",
                        new XElement(Dav + "lockdiscovery", new XElement(Dav + "activelock",
                            new XElement(Dav + "locktype", new XElement(Dav + "write")),
                            new XElement(Dav + "lockscope", new XElement(Dav + "exclusive")),
                            new XElement(Dav + "depth", "0"),
                            new XElement(Dav + "locktoken", new XElement(Dav + "href", token))))), 200);
                    break;
                }
                case "UNLOCK": response.StatusCode = 204; break;
                case "PROPPATCH":
                    await WriteXmlAsync(response, new XElement(Dav + "multistatus",
                        PropertyResponse(entry ?? root, request.Url!.ToString())), 207);
                    break;
                default: response.StatusCode = 405; break;
            }
        }
        catch (FileNotFoundException) { response.StatusCode = 404; }
        catch (DirectoryNotFoundException) { response.StatusCode = 404; }
        catch (OperationCanceledException) { response.StatusCode = 503; }
        catch (Exception ex)
        {
            DebugLog.Write("WebDAV " + request.HttpMethod + " " + request.RawUrl + ": " + ex);
            response.StatusCode = ex is IOException ? 409 : 500;
        }
        finally { try { response.Close(); } catch { } }
    }

    private static (string Peer, string[] Segments) ParsePath(Uri uri)
    {
        if (uri.Host != "127.0.0.1" || uri.Port != Port) throw new IOException("Invalid WebDAV destination.");
        var parts = uri.AbsolutePath.Split('/', StringSplitOptions.RemoveEmptyEntries)
            .Select(Uri.UnescapeDataString).ToArray();
        if (parts.Length == 0 || !Guid.TryParse(parts[0], out _)) throw new IOException("Unknown Mesh device.");
        if (parts.Any(p => p is "." or ".." || p.IndexOfAny(['\\', '\0', ':']) >= 0))
            throw new IOException("Invalid file name.");
        return (parts[0], parts.Skip(1).ToArray());
    }

    private static async Task<(ExplorerEntry Root, ExplorerEntry? Entry)> ResolveAsync(
        ExplorerEndpoint endpoint, string[] segments, CancellationToken token)
    {
        var roots = await ExplorerFiles.ListAsync(endpoint, "", token);
        var root = roots.Entries.FirstOrDefault(e => e.Directory && e.Name.StartsWith("mesh-", StringComparison.OrdinalIgnoreCase))
            ?? roots.Entries.FirstOrDefault(e => e.Directory && e.Name.Equals("my-mesh", StringComparison.OrdinalIgnoreCase))
            ?? throw new DirectoryNotFoundException("Device Mesh folder unavailable.");
        ExplorerEntry current = root;
        foreach (var segment in segments)
        {
            if (!current.Directory) return (root, null);
            var children = await ExplorerFiles.ListAsync(endpoint, current.Path, token);
            current = children.Entries.FirstOrDefault(e => e.Name.Equals(segment, StringComparison.OrdinalIgnoreCase))!;
            if (current == null) return (root, null);
        }
        return (root, current);
    }

    private static async Task<ExplorerEntry> ParentAsync(ExplorerEndpoint endpoint, ExplorerEntry root,
        string[] segments, CancellationToken token)
    {
        if (segments.Length == 0) throw new IOException("Cannot change the shared root.");
        var (_, parent) = await ResolveAsync(endpoint, segments.SkipLast(1).ToArray(), token);
        return parent is { Directory: true } ? parent : throw new DirectoryNotFoundException("Parent folder unavailable.");
    }

    private static XElement PropertyResponse(ExplorerEntry entry, string href)
    {
        if (entry.Directory && !href.EndsWith('/')) href += "/";
        return new XElement(Dav + "response", new XElement(Dav + "href", href),
            new XElement(Dav + "propstat", new XElement(Dav + "prop",
                new XElement(Dav + "displayname", entry.Name),
                new XElement(Dav + "resourcetype", entry.Directory ? new XElement(Dav + "collection") : null),
                new XElement(Dav + "getcontentlength", entry.Directory ? "0" : entry.Size.ToString()),
                new XElement(Dav + "getlastmodified", DateTimeOffset.FromUnixTimeMilliseconds(entry.Modified).ToString("R")),
                new XElement(Dav + "getetag", '"' + entry.Version + '"')),
                new XElement(Dav + "status", "HTTP/1.1 200 OK")));
    }

    private static async Task WriteXmlAsync(HttpListenerResponse response, XElement xml, int status)
    {
        var bytes = Encoding.UTF8.GetBytes("<?xml version=\"1.0\" encoding=\"utf-8\"?>" + xml);
        response.StatusCode = status;
        response.ContentType = "application/xml; charset=utf-8";
        response.ContentLength64 = bytes.Length;
        await response.OutputStream.WriteAsync(bytes);
    }
}
