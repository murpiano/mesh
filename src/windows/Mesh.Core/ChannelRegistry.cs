using System.Collections.Concurrent;

namespace Mesh.Core;

/// <summary>
/// The picture and terminal channels this device is expecting on its main port. A channel is let
/// in only with the one-time token handed out over the session and only from the certificate it
/// was handed to; everything else is hung up on. Mirrors ChannelRegistry.kt.
/// </summary>
public sealed class ChannelRegistry
{
    private sealed record Expected(string Fingerprint, Action<CastChannel> Accept, DateTimeOffset Expires);

    private readonly ConcurrentDictionary<string, Expected> _expected = new();

    /// <summary>How long a token is worth presenting. The other device dials right after it gets
    /// one, so a minute covers even a slow link.</summary>
    public TimeSpan Lifetime { get; init; } = TimeSpan.FromSeconds(60);

    /// <summary>Hands out a token. <paramref name="reusable"/> keeps it valid until
    /// <see cref="Forget"/>, for a channel whose owner redials on its own when the link drops.</summary>
    public string Expect(string fingerprint, Action<CastChannel> accept, bool reusable = false)
    {
        foreach (var (key, value) in _expected)
            if (value.Expires < DateTimeOffset.UtcNow) _expected.TryRemove(key, out _);
        var token = CastChannelListener.NewToken();
        _expected[token] = new Expected(fingerprint, accept,
            reusable ? DateTimeOffset.MaxValue : DateTimeOffset.UtcNow + Lifetime);
        return token;
    }

    public void Forget(string token) => _expected.TryRemove(token, out _);

    /// <summary>Gives the channel to whoever is expecting it. False when nobody is — the caller
    /// closes it.</summary>
    public bool TryDeliver(string token, string fingerprint, CastChannel channel)
    {
        if (!_expected.TryGetValue(token, out var expected) || expected.Fingerprint != fingerprint) return false;
        if (expected.Expires < DateTimeOffset.UtcNow)
        {
            _expected.TryRemove(token, out _);
            return false;
        }
        // A one-time token is spent by whoever removes it first.
        if (expected.Expires != DateTimeOffset.MaxValue && !_expected.TryRemove(token, out _)) return false;
        expected.Accept(channel);
        return true;
    }
}
