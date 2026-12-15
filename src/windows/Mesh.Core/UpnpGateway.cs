using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Security;
using System.Text;
using System.Xml;
using System.Xml.Linq;

namespace Mesh.Core;

/// <summary>Raised when the router refused or could not be asked, with words a person can use.</summary>
public sealed class UpnpException(string message, int code = 0) : Exception(message)
{
    /// <summary>The UPnP error number, 0 when the router never answered.</summary>
    public int Code { get; } = code;
}

/// <summary>
/// The router's port forwarding service (UPnP IGD): finds it on the local network, opens a port
/// and tells the external address. Everything the router sends is untrusted — only answers from
/// the local network are used, with a size limit, and no external entity is ever resolved.
/// </summary>
public sealed class UpnpGateway : IDisposable
{
    private const int MaxResponseBytes = 512 * 1024;
    private static readonly string[] Services =
    {
        "urn:schemas-upnp-org:service:WANIPConnection:2",
        "urn:schemas-upnp-org:service:WANIPConnection:1",
        "urn:schemas-upnp-org:service:WANPPPConnection:1"
    };

    /// <summary>How long an opened port stays open without being renewed, so that a PC that goes
    /// away does not leave it open behind it.</summary>
    public static readonly TimeSpan Lease = TimeSpan.FromHours(2);

    private readonly HttpClient _http;
    private readonly Uri _control;
    private readonly string _service;

    /// <summary>This PC's address on the network the router is on: where it has to forward to.</summary>
    public IPAddress LocalAddress { get; }

    private UpnpGateway(HttpClient http, Uri control, string service, IPAddress localAddress)
    {
        _http = http;
        _control = control;
        _service = service;
        LocalAddress = localAddress;
    }

    /// <summary>Looks for a router for a few seconds. Throws <see cref="UpnpException"/> when none
    /// answers.</summary>
    public static async Task<UpnpGateway> DiscoverAsync(CancellationToken ct = default)
    {
        var searches = LocalAddresses().Select(address => SearchAsync(address, ct)).ToList();
        while (searches.Count > 0)
        {
            var done = await Task.WhenAny(searches);
            searches.Remove(done);
            foreach (var (location, local) in await done)
            {
                try { return await FromDescriptionAsync(location, local, ct); }
                catch (Exception ex) when (ex is not OperationCanceledException || !ct.IsCancellationRequested)
                {
                    DebugLog.Write($"UpnpGateway: {location} is not a usable router ({ex.Message})");
                }
            }
        }
        throw new UpnpException("The router did not answer. Turn on UPnP in its settings, or forward the port by hand.");
    }

    /// <summary>Reads a router's description and picks the service that forwards ports.</summary>
    public static async Task<UpnpGateway> FromDescriptionAsync(Uri location, IPAddress localAddress,
        CancellationToken ct = default)
    {
        if (!IsUsable(location)) throw new UpnpException("The router gave an address outside the local network.");
        var http = new HttpClient(new SocketsHttpHandler { AllowAutoRedirect = false, UseProxy = false })
        {
            Timeout = TimeSpan.FromSeconds(6),
            MaxResponseContentBufferSize = MaxResponseBytes
        };
        try
        {
            var document = Parse(await http.GetStringAsync(location, ct));
            foreach (var wanted in Services)
            {
                var service = document.Descendants().FirstOrDefault(e => e.Name.LocalName == "service" &&
                    Child(e, "serviceType") == wanted && Child(e, "controlURL").Length > 0);
                if (service == null) continue;
                var baseText = document.Descendants().FirstOrDefault(e => e.Name.LocalName == "URLBase")?.Value.Trim();
                var root = Uri.TryCreate(baseText, UriKind.Absolute, out var given) && IsUsable(given) ? given : location;
                var control = new Uri(root, Child(service, "controlURL"));
                if (!IsUsable(control)) continue;
                return new UpnpGateway(http, control, wanted, localAddress);
            }
            throw new UpnpException("The router cannot forward ports on request.");
        }
        catch
        {
            http.Dispose();
            throw;
        }
    }

    /// <summary>The router's own idea of its address on the internet.</summary>
    public async Task<string> GetExternalAddressAsync(CancellationToken ct = default)
    {
        var reply = await CallAsync("GetExternalIPAddress", Array.Empty<(string, string)>(), ct);
        return reply.Descendants().FirstOrDefault(e => e.Name.LocalName == "NewExternalIPAddress")?.Value.Trim() ?? "";
    }

    /// <summary>Opens <paramref name="externalPort"/> towards this PC's <paramref name="localPort"/>.
    /// Calling it again renews it.</summary>
    public async Task OpenAsync(int externalPort, int localPort, CancellationToken ct = default)
    {
        try
        {
            await AddAsync(externalPort, localPort, (int)Lease.TotalSeconds, ct);
        }
        catch (UpnpException ex) when (ex.Code is 725 or 402 or 501)
        {
            // Routers that only know permanent entries.
            await AddAsync(externalPort, localPort, 0, ct);
        }
    }

    private Task AddAsync(int externalPort, int localPort, int lease, CancellationToken ct) =>
        CallAsync("AddPortMapping", new[]
        {
            ("NewRemoteHost", ""), ("NewExternalPort", $"{externalPort}"), ("NewProtocol", "TCP"),
            ("NewInternalPort", $"{localPort}"), ("NewInternalClient", LocalAddress.ToString()),
            ("NewEnabled", "1"), ("NewPortMappingDescription", MeshApp.Name), ("NewLeaseDuration", $"{lease}")
        }, ct);

    public Task CloseAsync(int externalPort, CancellationToken ct = default) =>
        CallAsync("DeletePortMapping", new[]
        {
            ("NewRemoteHost", ""), ("NewExternalPort", $"{externalPort}"), ("NewProtocol", "TCP")
        }, ct);

    private async Task<XDocument> CallAsync(string action, (string Name, string Value)[] arguments, CancellationToken ct)
    {
        var body = new StringBuilder("<?xml version=\"1.0\"?>\r\n<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" ")
            .Append("s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body>")
            .Append($"<u:{action} xmlns:u=\"{_service}\">");
        foreach (var (name, value) in arguments)
            body.Append($"<{name}>{SecurityElement.Escape(value)}</{name}>");
        body.Append($"</u:{action}></s:Body></s:Envelope>");

        using var request = new HttpRequestMessage(HttpMethod.Post, _control);
        request.Content = new StringContent(body.ToString(), Encoding.UTF8, "text/xml");
        request.Headers.TryAddWithoutValidation("SOAPAction", $"\"{_service}#{action}\"");
        using var response = await _http.SendAsync(request, ct);
        var text = await response.Content.ReadAsStringAsync(ct);
        if (response.IsSuccessStatusCode) return Parse(text);

        var (code, words) = (0, "");
        try
        {
            var error = Parse(text);
            var number = error.Descendants().FirstOrDefault(e => e.Name.LocalName == "errorCode")?.Value;
            int.TryParse(number, out code);
            words = error.Descendants().FirstOrDefault(e => e.Name.LocalName == "errorDescription")?.Value ?? "";
        }
        catch (XmlException) { /* an error page, not an error */ }
        throw new UpnpException(code switch
        {
            718 => "Another device already uses this port on the router.",
            606 => "The router does not allow programs to open ports.",
            _ => $"The router refused to open the port ({(words.Length > 0 ? words : $"{(int)response.StatusCode}")})."
        }, code);
    }

    private static async Task<List<(Uri Location, IPAddress Local)>> SearchAsync(IPAddress local, CancellationToken ct)
    {
        var found = new List<(Uri, IPAddress)>();
        try
        {
            using var udp = new UdpClient(new IPEndPoint(local, 0));
            var group = new IPEndPoint(IPAddress.Parse("239.255.255.250"), 1900);
            foreach (var target in new[] { "urn:schemas-upnp-org:device:InternetGatewayDevice:1",
                         "urn:schemas-upnp-org:device:InternetGatewayDevice:2", Services[1], Services[2] })
            {
                var query = Encoding.ASCII.GetBytes("M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\n" +
                    $"MAN: \"ssdp:discover\"\r\nMX: 2\r\nST: {target}\r\n\r\n");
                await udp.SendAsync(query, group, ct);
            }
            using var window = CancellationTokenSource.CreateLinkedTokenSource(ct);
            window.CancelAfter(TimeSpan.FromSeconds(3));
            while (true)
            {
                var answer = await udp.ReceiveAsync(window.Token);
                if (ParseLocation(answer.Buffer) is { } location && location.Host == answer.RemoteEndPoint.Address.ToString()
                    && found.All(f => f.Item1 != location))
                    found.Add((location, local));
            }
        }
        catch (OperationCanceledException) when (!ct.IsCancellationRequested) { /* the search window closed */ }
        catch (SocketException ex) { DebugLog.Write($"UpnpGateway: no search from {local} ({ex.SocketErrorCode})"); }
        return found;
    }

    /// <summary>The LOCATION header of a search answer.</summary>
    public static Uri? ParseLocation(byte[] answer)
    {
        foreach (var line in Encoding.ASCII.GetString(answer).Split('\n'))
        {
            if (!line.StartsWith("LOCATION:", StringComparison.OrdinalIgnoreCase)) continue;
            return Uri.TryCreate(line[9..].Trim(), UriKind.Absolute, out var uri) && IsUsable(uri) ? uri : null;
        }
        return null;
    }

    /// <summary>Whether what the router reports as its internet address can be reached from the
    /// internet at all. A provider that shares one address between customers hands out one that
    /// cannot, and then no forwarded port helps.</summary>
    public static bool IsReachable(string externalAddress) =>
        IPAddress.TryParse(externalAddress, out var address) && !MeshProtocol.IsLocalAddress(address)
        && !address.Equals(IPAddress.Any);

    private static bool IsUsable(Uri uri) => uri.Scheme == Uri.UriSchemeHttp &&
        IPAddress.TryParse(uri.Host, out var address) && MeshProtocol.IsLocalAddress(address);

    private static string Child(XElement element, string name) =>
        element.Elements().FirstOrDefault(e => e.Name.LocalName == name)?.Value.Trim() ?? "";

    private static XDocument Parse(string xml)
    {
        using var reader = XmlReader.Create(new StringReader(xml),
            new XmlReaderSettings { DtdProcessing = DtdProcessing.Prohibit, XmlResolver = null });
        return XDocument.Load(reader);
    }

    /// <summary>This machine's addresses on real networks that have a gateway, then the rest.</summary>
    public static IReadOnlyList<IPAddress> LocalAddresses(AddressFamily family = AddressFamily.InterNetwork)
    {
        var found = new List<(IPAddress Address, bool HasGateway)>();
        foreach (var network in NetworkInterface.GetAllNetworkInterfaces())
        {
            if (network.OperationalStatus != OperationalStatus.Up ||
                network.NetworkInterfaceType is NetworkInterfaceType.Loopback) continue;
            try
            {
                var properties = network.GetIPProperties();
                var hasGateway = properties.GatewayAddresses.Any(g => !g.Address.Equals(IPAddress.Any));
                foreach (var unicast in properties.UnicastAddresses)
                {
                    var address = unicast.Address;
                    if (address.AddressFamily != family || IPAddress.IsLoopback(address) || address.IsIPv6LinkLocal) continue;
                    found.Add((address, hasGateway));
                }
            }
            catch (NetworkInformationException) { /* an adapter that went away */ }
        }
        return found.OrderByDescending(f => f.HasGateway).Select(f => f.Address).ToList();
    }

    public void Dispose() => _http.Dispose();
}
