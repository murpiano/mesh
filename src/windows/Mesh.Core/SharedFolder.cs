using System.Security.Cryptography;
using System.Text;

namespace Mesh.Core;

/// <summary>One persistent folder per authenticated peer, owned by the lower device ID.</summary>
public static class SharedFolder
{
    public static bool IsHost(string localId, string peerId) => string.CompareOrdinal(localId, peerId) < 0;

    public static string Open(string dataDirectory, string peerId)
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(peerId);
        var key = Convert.ToHexString(SHA256.HashData(Encoding.UTF8.GetBytes(peerId))).ToLowerInvariant();
        var path = Path.Combine(dataDirectory, "Shared", key);
        Directory.CreateDirectory(path);
        // The store rejects links inside the folder; also reject a substituted root/parent.
        for (var dir = new DirectoryInfo(path); dir != null; dir = dir.Parent)
            if ((dir.Attributes & FileAttributes.ReparsePoint) != 0)
                throw new IOException("The shared folder cannot be a symbolic link.");
        return path;
    }
}
