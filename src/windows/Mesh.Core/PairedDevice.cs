namespace Mesh.Core;

public class PairedDevice
{
    public required string Uuid { get; set; }
    public required string Name { get; set; }
    public required string Fingerprint { get; set; }
    public required string LastIp { get; set; }
    public required DateTimeOffset PairedAt { get; set; }

    /// <summary>The port <see cref="LastIp"/> was last reached on, 0 when only the peer ever
    /// dialed us.</summary>
    public int LastPort { get; set; }

    /// <summary>The address a person entered for this device, as host:port; empty when it is
    /// only ever found on the local network.</summary>
    public string Address { get; set; } = "";

    /// <summary>Whether this device may control this one. Granted once, on this device, and gone
    /// with the pairing.</summary>
    public bool ControlAllowed { get; set; }
}
