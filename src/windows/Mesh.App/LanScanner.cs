using System;
using System.Collections.Generic;
using System.Linq;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Threading;
using System.Threading.Tasks;

namespace Mesh.App;

/// <summary>Finds responding hosts on at most two directly attached private IPv4 /24 LANs.</summary>
internal static class LanScanner
{
    internal static HashSet<string> LocalAddresses() => NetworkInterface.GetAllNetworkInterfaces()
        .SelectMany(n => n.GetIPProperties().UnicastAddresses)
        .Where(a => a.Address.AddressFamily == AddressFamily.InterNetwork)
        .Select(a => a.Address.ToString()).ToHashSet(StringComparer.Ordinal);

    public static async Task<IReadOnlyList<string>> ScanAsync(CancellationToken token)
    {
        var ownAddresses = LocalAddresses();
        var networks = NetworkInterface.GetAllNetworkInterfaces()
            .Where(n => n.OperationalStatus == OperationalStatus.Up &&
                n.NetworkInterfaceType is not (NetworkInterfaceType.Loopback or NetworkInterfaceType.Tunnel))
            .OrderByDescending(n => n.GetIPProperties().GatewayAddresses.Any(g =>
                g.Address.AddressFamily == AddressFamily.InterNetwork))
            .ThenByDescending(n => n.NetworkInterfaceType == NetworkInterfaceType.Wireless80211)
            .SelectMany(n => n.GetIPProperties().UnicastAddresses)
            .Where(a => a.Address.AddressFamily == AddressFamily.InterNetwork)
            // A VPN often reports a private /32 address. It has no directly attached /24 LAN.
            .Where(a => a.IPv4Mask is { } mask &&
                !mask.GetAddressBytes().SequenceEqual(new byte[] { 255, 255, 255, 255 }))
            .Select(a => a.Address)
            .Select(a => a.GetAddressBytes())
            .Where(a => a[0] == 10 || a[0] == 172 && a[1] is >= 16 and <= 31 ||
                a[0] == 192 && a[1] == 168)
            .DistinctBy(a => $"{a[0]}.{a[1]}.{a[2]}").Take(2).ToList();
        using var limit = new SemaphoreSlim(24);
        var probes = networks.SelectMany(a => Enumerable.Range(1, 254)
            .Where(last => last != a[3] && !ownAddresses.Contains($"{a[0]}.{a[1]}.{a[2]}.{last}"))
            .Select(async last =>
            {
                await limit.WaitAsync(token);
                try
                {
                    var ip = $"{a[0]}.{a[1]}.{a[2]}.{last}";
                    return await RespondsAsync(ip, token) ? ip : null;
                }
                finally { limit.Release(); }
            }));
        return (await Task.WhenAll(probes)).OfType<string>().ToList();
    }

    private static async Task<bool> RespondsAsync(string ip, CancellationToken token)
    {
        using var ping = new Ping();
        try { if ((await ping.SendPingAsync(ip, 250)).Status == IPStatus.Success) return true; }
        catch (Exception) when (!token.IsCancellationRequested) { }
        foreach (var port in new[] { 8009, 80, 445, 554 })
        {
            using var client = new TcpClient();
            using var timeout = CancellationTokenSource.CreateLinkedTokenSource(token);
            timeout.CancelAfter(180);
            try { await client.ConnectAsync(ip, port, timeout.Token); return true; }
            catch (Exception) when (!token.IsCancellationRequested) { }
        }
        return false;
    }
}
