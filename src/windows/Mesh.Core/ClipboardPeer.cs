namespace Mesh.Core;

/// <summary>One pending request per session; unsolicited and late responses cannot overwrite a clipboard.</summary>
public sealed class ClipboardPeer(Func<ClipboardPacket, Task> send, Func<string> readText) : IDisposable
{
    private readonly object _gate = new();
    private TaskCompletionSource<ClipboardPacket>? _pending;
    private string? _id;
    private bool _disposed, _reading;

    public async Task<string> RequestAsync(CancellationToken token = default)
    {
        var id = Guid.NewGuid().ToString("N");
        var completion = new TaskCompletionSource<ClipboardPacket>(TaskCreationOptions.RunContinuationsAsynchronously);
        lock (_gate)
        {
            if (_disposed) throw new IOException("Device disconnected.");
            if (_pending != null) throw new IOException("A clipboard request is already in progress.");
            _id = id; _pending = completion;
        }
        try
        {
            using var timeout = CancellationTokenSource.CreateLinkedTokenSource(token);
            timeout.CancelAfter(TimeSpan.FromSeconds(15));
            timeout.Token.ThrowIfCancellationRequested();
            await send(new ClipboardPacket(id)).WaitAsync(timeout.Token);
            var result = await completion.Task.WaitAsync(timeout.Token);
            if (result.Error.Length > 0) throw new IOException(result.Error);
            return result.Text;
        }
        catch (OperationCanceledException) when (!token.IsCancellationRequested)
        { throw new TimeoutException("No clipboard reply within 15 seconds."); }
        finally { lock (_gate) { if (_id == id) { _id = null; _pending = null; } } }
    }

    public async Task ReceiveAsync(ClipboardPacket packet)
    {
        lock (_gate)
        {
            if (_disposed) return;
            if (packet.Reply)
            {
                if (_id == packet.Id) _pending?.TrySetResult(packet);
                return;
            }
            if (_reading) return;
            _reading = true;
        }
        try
        {
            ClipboardPacket reply;
            try
            {
                var text = readText();
                if (System.Text.Encoding.UTF8.GetByteCount(text) > ClipboardProtocol.MaxTextBytes)
                    throw new IOException("Clipboard text is larger than 1 MiB.");
                reply = new(packet.Id, Reply: true, Text: text);
            }
            catch (Exception ex)
            {
                // Known user-facing read errors contain no clipboard data.
                reply = new(packet.Id, Reply: true, Error: ex is IOException ? ex.Message : "Cannot read the clipboard. Try again on the other device.");
            }
            try { await send(reply); } catch { /* The requester observes a disconnect or timeout. */ }
        }
        finally { lock (_gate) _reading = false; }
    }

    public void Dispose()
    {
        lock (_gate)
        {
            _disposed = true;
            _pending?.TrySetException(new IOException("Device disconnected. Request the clipboard again after reconnecting."));
            _pending = null; _id = null;
        }
    }
}
