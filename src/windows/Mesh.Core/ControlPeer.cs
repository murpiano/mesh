using System.Collections.Concurrent;

namespace Mesh.Core;

/// <summary>
/// The control RPC of one session: requests going out, matched to their answers, and requests
/// coming in, answered one by one beside each other — a question waiting for a person must not
/// hold up the next one. Nothing is ever replayed. Mirrors ControlPeer.kt.
/// </summary>
public sealed class ControlPeer : IDisposable
{
    /// <summary>Long enough for a person on the other device to answer the permission question;
    /// a dead link ends the session, and every request with it, well before that.</summary>
    public static readonly TimeSpan RequestTimeout = TimeSpan.FromSeconds(75);

    private const int MaxConcurrentRequests = 16;

    private readonly Func<ControlPacket, Task> _send;
    private readonly Func<ControlPacket, CancellationToken, Task<ControlPacket>> _serve;
    private readonly ConcurrentDictionary<string, TaskCompletionSource<ControlPacket>> _pending = new();
    private readonly CancellationTokenSource _lifetime = new();
    private int _serving;

    public ControlPeer(Func<ControlPacket, Task> send,
        Func<ControlPacket, CancellationToken, Task<ControlPacket>> serve)
    {
        _send = send;
        _serve = serve;
    }

    /// <summary>Sends a request and returns the answer. Throws <see cref="IOException"/> with the
    /// other device's own words when it refused.</summary>
    public async Task<ControlPacket> RequestAsync(ControlOp op, string text = "", string arg = "", long number = 0,
        CancellationToken ct = default, IReadOnlyList<ControlItem>? items = null)
    {
        using var timeout = CancellationTokenSource.CreateLinkedTokenSource(ct, _lifetime.Token);
        timeout.CancelAfter(RequestTimeout);
        var id = Guid.NewGuid().ToString("N");
        var completion = new TaskCompletionSource<ControlPacket>(TaskCreationOptions.RunContinuationsAsynchronously);
        _pending[id] = completion;
        try
        {
            if (_lifetime.IsCancellationRequested) throw new IOException("Device disconnected.");
            await _send(new ControlPacket(id, op, Reply: false, text, arg, number, items));
            var reply = await completion.Task.WaitAsync(timeout.Token);
            if (reply.Error.Length > 0) throw new IOException(reply.Error);
            return reply;
        }
        catch (OperationCanceledException) when (!ct.IsCancellationRequested)
        {
            throw new IOException(_lifetime.IsCancellationRequested
                ? "Device disconnected." : "The other device did not answer.");
        }
        finally
        {
            _pending.TryRemove(id, out _);
        }
    }

    public void Receive(ControlPacket packet)
    {
        if (_lifetime.IsCancellationRequested) return;
        if (packet.Reply)
        {
            if (_pending.TryRemove(packet.Id, out var waiting)) waiting.TrySetResult(packet);
            return;
        }
        if (Interlocked.Increment(ref _serving) > MaxConcurrentRequests)
        {
            Interlocked.Decrement(ref _serving);
            _ = ReplyAsync(packet, new ControlPacket(Error: "Too many requests. Try again."));
            return;
        }
        _ = Task.Run(async () =>
        {
            ControlPacket reply;
            try { reply = await _serve(packet, _lifetime.Token); }
            catch (Exception ex) { reply = new ControlPacket(Error: ex.Message.Length > 0 ? ex.Message : "Failed."); }
            finally { Interlocked.Decrement(ref _serving); }
            await ReplyAsync(packet, reply);
        });
    }

    private async Task ReplyAsync(ControlPacket request, ControlPacket reply)
    {
        try { await _send(reply with { Id = request.Id, Op = request.Op, Reply = true }); }
        catch (Exception) { /* the session is gone, and the request with it */ }
    }

    public void Dispose()
    {
        _lifetime.Cancel();
        foreach (var pending in _pending.Values) pending.TrySetException(new IOException("Device disconnected."));
        _pending.Clear();
    }
}
