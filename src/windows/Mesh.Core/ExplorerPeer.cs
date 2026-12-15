using System.Collections.Concurrent;
using System.Threading.Channels;

namespace Mesh.Core;

public sealed class ExplorerEndpoint(Func<ExplorerPacket, CancellationToken, Task<ExplorerPacket>> request)
{
    public async Task<ExplorerPacket> RequestAsync(ExplorerPacket packet, CancellationToken token = default)
    {
        var reply = await request(packet, token);
        if (reply.Error.Length > 0) throw new IOException(reply.Error);
        return reply;
    }
}

/// <summary>Correlated, non-replayed file RPC. File I/O never blocks the session reader.</summary>
public sealed class ExplorerPeer : IDisposable
{
    private readonly ExplorerStore _store;
    private readonly Func<ExplorerPacket, Task> _send;
    private readonly ConcurrentDictionary<string, TaskCompletionSource<ExplorerPacket>> _pending = new();
    private readonly Channel<ExplorerPacket> _requests = Channel.CreateBounded<ExplorerPacket>(32);
    private readonly CancellationTokenSource _lifetime = new();
    public ExplorerEndpoint Remote { get; }
    public ExplorerEndpoint Local { get; }
    public bool RemoteSupported { get; set; }
    public ExplorerPeer(ExplorerStore store, Func<ExplorerPacket, Task> send)
    {
        _store = store; _send = send;
        Local = new ExplorerEndpoint((packet, token) => _store.ExecuteAsync(packet, token));
        Remote = new ExplorerEndpoint(RequestAsync);
        _ = Task.Run(ServeAsync);
    }
    public void Receive(ExplorerPacket packet)
    {
        if (_lifetime.IsCancellationRequested) return;
        if (packet.Reply) { if (_pending.TryRemove(packet.Id, out var waiting)) waiting.TrySetResult(packet); }
        else if (!_requests.Writer.TryWrite(packet)) _ = ReplyBusyAsync(packet);
    }
    private async Task ReplyBusyAsync(ExplorerPacket p)
    { try { await _send(new(p.Id, p.Op, Reply: true, Error: "Explorer is busy. Try again.")); } catch { } }
    private async Task<ExplorerPacket> RequestAsync(ExplorerPacket packet, CancellationToken token)
    {
        using var timeout = CancellationTokenSource.CreateLinkedTokenSource(token, _lifetime.Token);
        timeout.CancelAfter(TimeSpan.FromSeconds(45));
        packet = packet with { Id = Guid.NewGuid().ToString("N"), Reply = false };
        var completion = new TaskCompletionSource<ExplorerPacket>(TaskCreationOptions.RunContinuationsAsynchronously);
        _pending[packet.Id] = completion;
        try { timeout.Token.ThrowIfCancellationRequested(); await _send(packet); return await completion.Task.WaitAsync(timeout.Token); }
        finally { _pending.TryRemove(packet.Id, out _); }
    }
    private async Task ServeAsync()
    {
        try
        {
            await foreach (var packet in _requests.Reader.ReadAllAsync(_lifetime.Token))
            {
                var reply = await _store.ExecuteAsync(packet, _lifetime.Token);
                try { await _send(reply); } catch { }
            }
        }
        catch (OperationCanceledException) { }
        finally { _store.Dispose(); }
    }
    public void Dispose()
    {
        _lifetime.Cancel(); _requests.Writer.TryComplete();
        foreach (var pending in _pending.Values) pending.TrySetException(new IOException("Device disconnected. Refresh to reconnect. The last operation may need checking."));
        _pending.Clear();
    }
}
