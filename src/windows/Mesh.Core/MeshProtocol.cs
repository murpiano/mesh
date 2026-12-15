using System.Net;
using System.Net.Security;
using System.Net.Sockets;

namespace Mesh.Core;

/// <summary>
/// The names two builds agree on during the TLS handshake (ALPN). A build that predates them
/// offers none, the handshake works exactly as before, and neither side sends that peer anything
/// it would not understand. Mirrors MeshProtocol.kt.
/// </summary>
public static class MeshProtocol
{
    /// <summary>A pairing or session connection from a build that understands control messages.</summary>
    public const string Session = "mesh/2";

    /// <summary>A picture or terminal channel opened on the session's own port, so that one open
    /// port is enough to reach a device over the internet.</summary>
    public const string Channel = "mesh-channel/1";

    /// <summary>The port a device listens on unless told otherwise. Fixed, because an address a
    /// person types or a router forwards has to keep working after a restart. A debug build is a
    /// second app on the same PC and takes the next one.</summary>
#if DEBUG
    public const int DefaultPort = 47322;
#else
    public const int DefaultPort = 47321;
#endif

    internal static readonly SslApplicationProtocol SessionAlpn = new(Session);
    internal static readonly SslApplicationProtocol ChannelAlpn = new(Channel);

    /// <summary>
    /// Whether an address can only be somebody close by: this machine, the local network or a VPN
    /// (Tailscale hands out 100.64.0.0/10, which is also what a carrier uses internally). A device
    /// that has never been paired is only let in from one of these.
    /// </summary>
    public static bool IsLocalAddress(IPAddress address)
    {
        if (address.IsIPv4MappedToIPv6) address = address.MapToIPv4();
        if (IPAddress.IsLoopback(address)) return true;
        if (address.AddressFamily == AddressFamily.InterNetworkV6)
            return address.IsIPv6LinkLocal || address.IsIPv6SiteLocal || (address.GetAddressBytes()[0] & 0xFE) == 0xFC;
        var b = address.GetAddressBytes();
        return b[0] == 10 || (b[0] == 172 && b[1] is >= 16 and <= 31) || (b[0] == 192 && b[1] == 168)
            || (b[0] == 169 && b[1] == 254) || (b[0] == 100 && b[1] is >= 64 and <= 127);
    }
}

/// <summary>A host (name, IPv4 or IPv6) and a port, as a person types it. Mirrors MeshAddress.kt.</summary>
public sealed record MeshAddress(string Host, int Port)
{
    /// <summary>Accepts <c>host</c>, <c>host:port</c>, <c>1.2.3.4:port</c>, <c>[v6]:port</c> and a
    /// bare IPv6 address. Null when it is none of them.</summary>
    public static MeshAddress? Parse(string? text, int defaultPort = 47321)
    {
        var value = text?.Trim() ?? "";
        if (value.Length is 0 or > 260 || value.Any(char.IsWhiteSpace) || value.Contains('/')) return null;
        string host;
        var port = defaultPort;
        if (value[0] == '[')
        {
            var end = value.IndexOf(']');
            if (end < 2) return null;
            host = value[1..end];
            if (!IPAddress.TryParse(host, out var v6) || v6.AddressFamily != AddressFamily.InterNetworkV6) return null;
            var rest = value[(end + 1)..];
            if (rest.Length > 0 && (rest[0] != ':' || !TryPort(rest[1..], out port))) return null;
        }
        else if (value.Count(c => c == ':') > 1)
        {
            host = value;
            if (!IPAddress.TryParse(host, out _)) return null;
        }
        else
        {
            var colon = value.IndexOf(':');
            host = colon < 0 ? value : value[..colon];
            if (colon >= 0 && !TryPort(value[(colon + 1)..], out port)) return null;
            if (host.Length == 0 || host.Length > 253 ||
                !host.All(c => char.IsLetterOrDigit(c) || c is '.' or '-' or '_')) return null;
        }
        return new MeshAddress(host, port);
    }

    private static bool TryPort(string text, out int port) =>
        int.TryParse(text, System.Globalization.NumberStyles.None, null, out port) && port is >= 1 and <= 65535;

    public override string ToString() => Host.Contains(':') ? $"[{Host}]:{Port}" : $"{Host}:{Port}";
}
