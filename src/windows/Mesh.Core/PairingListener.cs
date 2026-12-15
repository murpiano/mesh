using System.Net;
using System.Net.Sockets;
using System.Security.Cryptography.X509Certificates;

namespace Mesh.Core;

/// <summary>
/// Long-lived TCP listener for incoming connections. Binds once (port 0 = OS picks a free
/// ephemeral port; advertise <see cref="Port"/> via mDNS) and stays bound for the app's lifetime.
/// Each accepted connection is handled and closed independently, so a failed/timed-out attempt
/// never leaks or blocks the listening port.
/// </summary>
public sealed class PairingListener : IDisposable
{
    /// <summary>How many connections may be in the TLS handshake at once, in total and from one
    /// address. The port may be open to the internet, and whoever is slow to say hello must not
    /// be able to keep the paired device out.</summary>
    private const int MaxHandshakes = 32;
    private const int MaxHandshakesPerAddress = 6;

    private readonly TcpListener _listener;
    private readonly object _gate = new();
    private readonly Dictionary<IPAddress, int> _handshakes = new();
    private int _handshakeCount;

    public int Port { get; }

    /// <summary>Channels expected on this port; see <see cref="ChannelRegistry"/>.</summary>
    public ChannelRegistry Channels { get; } = new();

    public PairingListener(int port = 0)
    {
        _listener = Start(port);
        Port = ((IPEndPoint)_listener.LocalEndpoint).Port;
    }

    /// <summary>Binds <paramref name="port"/>, or any free one when something else has it.</summary>
    public static PairingListener Open(int port)
    {
        try { return new PairingListener(port); }
        catch (SocketException) when (port != 0) { return new PairingListener(); }
    }

    /// <summary>IPv6 and IPv4 on one socket; IPv4 only where IPv6 is switched off.</summary>
    private static TcpListener Start(int port)
    {
        if (Socket.OSSupportsIPv6)
        {
            var dual = TcpListener.Create(port);
            try
            {
                dual.Start();
                return dual;
            }
            catch (SocketException ex) when (ex.SocketErrorCode is SocketError.AddressFamilyNotSupported
                or SocketError.AddressNotAvailable)
            {
                dual.Dispose();
            }
        }
        var listener = new TcpListener(IPAddress.Any, port);
        listener.Start();
        return listener;
    }

    /// <summary>
    /// Waits (indefinitely, until <paramref name="ct"/>) for one incoming connection and
    /// performs the TLS handshake (bounded by 10 s). The returned session is owned by the
    /// caller. If the handshake fails the accepted socket is closed before rethrowing.
    /// </summary>
    public async Task<PairingSession> AcceptAsync(X509Certificate2 identity, CancellationToken ct = default)
    {
        var client = await _listener.AcceptTcpClientAsync(ct);
        return await PairingSession.AcceptAsync(client, identity);
    }

    /// <summary>
    /// Accept loop: handshakes run side by side, channels go straight to
    /// <see cref="Channels"/>, and everything else reaches <paramref name="handler"/> one
    /// connection at a time, until <paramref name="ct"/> is cancelled or the listener is
    /// disposed. Handshake failures from a peer are reported through <paramref name="onError"/>
    /// and do not stop the loop. The session passed to the handler is disposed after the handler
    /// returns. <paramref name="admit"/> is asked once the peer has proven which certificate it
    /// has and before anything is said to it. Await it from the thread the handler belongs on.
    /// </summary>
    public async Task RunAcceptLoopAsync(X509Certificate2 identity, Func<PairingSession, Task> handler,
        Action<Exception>? onError = null, CancellationToken ct = default,
        Func<IPAddress, string, bool>? admit = null)
    {
        var turn = new SemaphoreSlim(1, 1);
        while (!ct.IsCancellationRequested)
        {
            TcpClient client;
            try
            {
                client = await _listener.AcceptTcpClientAsync(ct);
            }
            catch (OperationCanceledException) when (ct.IsCancellationRequested)
            {
                return;
            }
            catch (ObjectDisposedException)
            {
                return; // listener stopped
            }
            catch (SocketException) when (ct.IsCancellationRequested)
            {
                return;
            }
            catch (Exception ex)
            {
                onError?.Invoke(ex);
                // A connection reset before it was accepted lands here; so would a listener
                // that cannot accept at all, and that must not spin.
                try { await Task.Delay(50, ct); } catch (OperationCanceledException) { return; }
                continue;
            }
            _ = ServeAsync(client, identity, handler, onError, admit, turn, ct);
        }
    }

    private async Task ServeAsync(TcpClient client, X509Certificate2 identity, Func<PairingSession, Task> handler,
        Action<Exception>? onError, Func<IPAddress, string, bool>? admit, SemaphoreSlim turn, CancellationToken ct)
    {
        try
        {
            IPAddress address;
            try { address = ((IPEndPoint)client.Client.RemoteEndPoint!).Address; }
            catch (Exception) { client.Dispose(); return; }
            if (!EnterHandshake(address)) { client.Dispose(); return; }

            PairingSession session;
            try
            {
                session = await PairingSession.AcceptAsync(client, identity);
            }
            finally
            {
                LeaveHandshake(address);
            }

            using (session)
            {
                if (admit != null && !admit(address, session.PeerFingerprint)) return;
                if (session.IsChannel)
                {
                    var token = await session.ReadChannelTokenAsync();
                    var channel = session.DetachChannel();
                    if (!Channels.TryDeliver(token, session.PeerFingerprint, channel)) channel.Dispose();
                    return;
                }
                await turn.WaitAsync(ct);
                try { await handler(session); }
                finally { turn.Release(); }
            }
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested) { }
        catch (ObjectDisposedException) when (ct.IsCancellationRequested) { }
        catch (Exception ex)
        {
            onError?.Invoke(ex); // e.g. TLS handshake timeout from a stalled peer
        }
    }

    private bool EnterHandshake(IPAddress address)
    {
        lock (_gate)
        {
            var own = _handshakes.GetValueOrDefault(address);
            if (_handshakeCount >= MaxHandshakes || own >= MaxHandshakesPerAddress) return false;
            _handshakes[address] = own + 1;
            _handshakeCount++;
            return true;
        }
    }

    private void LeaveHandshake(IPAddress address)
    {
        lock (_gate)
        {
            _handshakeCount--;
            var own = _handshakes.GetValueOrDefault(address) - 1;
            if (own <= 0) _handshakes.Remove(address);
            else _handshakes[address] = own;
        }
    }

    public void Dispose() => _listener.Stop();
}
