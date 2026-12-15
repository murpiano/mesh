using System.Text.Json;

namespace Mesh.Core;

/// <summary>How this device can be reached, as chosen on the Settings page.</summary>
public sealed record NetworkSettings
{
    public int Port { get; init; } = MeshProtocol.DefaultPort;

    /// <summary>Ask the router to pass <see cref="Port"/> on from the internet. Off until a person
    /// turns it on: it opens this PC to connection attempts from anywhere.</summary>
    public bool InternetAccess { get; init; }

    /// <summary>A name or address this PC is known by outside, e.g. a dynamic DNS name; empty when
    /// there is none. Told to paired devices so they can use it.</summary>
    public string PublicAddress { get; init; } = "";

    public static NetworkSettings Load(string path)
    {
        try
        {
            if (!File.Exists(path)) return new NetworkSettings();
            var settings = JsonSerializer.Deserialize<NetworkSettings>(File.ReadAllText(path)) ?? new NetworkSettings();
            return settings.Port is >= 1 and <= 65535 ? settings : settings with { Port = MeshProtocol.DefaultPort };
        }
        catch (Exception ex) when (ex is JsonException or IOException or UnauthorizedAccessException)
        {
            return new NetworkSettings(); // unreadable: the defaults, which open nothing
        }
    }

    /// <summary>Atomic write: serialize to a temp file next to the target, then replace.</summary>
    public void Save(string path)
    {
        Directory.CreateDirectory(Path.GetDirectoryName(Path.GetFullPath(path))!);
        var tmp = path + ".tmp";
        File.WriteAllText(tmp, JsonSerializer.Serialize(this));
        File.Move(tmp, path, overwrite: true);
    }
}
