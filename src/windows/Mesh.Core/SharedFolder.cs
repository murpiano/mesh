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

    /// <summary>The device's own user-visible folder, independent of the connected peer.</summary>
    public static string FolderName(string deviceName) => "mesh-" +
        new string(deviceName.Trim().Select(c => Path.GetInvalidFileNameChars().Contains(c) ? '_' : c).ToArray()).TrimEnd('.', ' ');

    public static string OpenLocal(string userDirectory, string? deviceName = null, string? previousName = null)
    {
        var path = Path.Combine(userDirectory, deviceName == null ? "my-mesh" : FolderName(deviceName));
        var previous = Path.Combine(userDirectory, previousName == null ? "my-mesh" : FolderName(previousName));
        if (Directory.Exists(previous) && (new DirectoryInfo(previous).Attributes & FileAttributes.ReparsePoint) != 0)
            throw new IOException("The shared folder cannot be a symbolic link.");
        if (previous != path && Directory.Exists(previous))
        {
            if (!Directory.Exists(path)) Directory.Move(previous, path);
            else
            {
                foreach (var entry in new DirectoryInfo(previous).EnumerateFileSystemInfos())
                {
                    if ((entry.Attributes & FileAttributes.ReparsePoint) != 0)
                        throw new IOException("The shared folder cannot contain a symbolic link.");
                    var target = Path.Combine(path, entry.Name);
                    var suffix = 1;
                    while (File.Exists(target) || Directory.Exists(target))
                        target = Path.Combine(path, $"{entry.Name} (from previous {suffix++})");
                    if (entry is DirectoryInfo) Directory.Move(entry.FullName, target);
                    else File.Move(entry.FullName, target);
                }
                Directory.Delete(previous);
            }
        }
        Directory.CreateDirectory(path);
        for (var dir = new DirectoryInfo(path); dir != null; dir = dir.Parent)
            if ((dir.Attributes & FileAttributes.ReparsePoint) != 0)
                throw new IOException("The shared folder cannot be a symbolic link.");
        return path;
    }

    /// <summary>Keep the user's Mesh folder in Documents, moving older profile-root folders once.</summary>
    public static string OpenLocalInDocuments(string deviceName, string? previousName = null)
    {
        var documents = Environment.GetFolderPath(Environment.SpecialFolder.MyDocuments);
        var profile = Environment.GetFolderPath(Environment.SpecialFolder.UserProfile);
        if (string.IsNullOrWhiteSpace(documents)) documents = Path.Combine(profile, "Documents");
        var path = OpenLocal(documents, deviceName, previousName);
        foreach (var oldName in new[] { "my-mesh", FolderName(previousName ?? deviceName), FolderName(deviceName) }.Distinct())
        {
            var oldPath = Path.Combine(profile, oldName);
            if (!Directory.Exists(oldPath) || Path.GetFullPath(oldPath).Equals(Path.GetFullPath(path), StringComparison.OrdinalIgnoreCase)) continue;
            var old = new DirectoryInfo(oldPath);
            if ((old.Attributes & FileAttributes.ReparsePoint) != 0)
                throw new IOException("The shared folder cannot be a symbolic link.");
            foreach (var entry in old.EnumerateFileSystemInfos())
            {
                if ((entry.Attributes & FileAttributes.ReparsePoint) != 0)
                    throw new IOException("The shared folder cannot contain a symbolic link.");
                var target = Path.Combine(path, entry.Name);
                var suffix = 1;
                while (File.Exists(target) || Directory.Exists(target))
                    target = Path.Combine(path, $"{entry.Name} (from previous {suffix++})");
                if (entry is DirectoryInfo) Directory.Move(entry.FullName, target);
                else File.Move(entry.FullName, target);
            }
            old.Delete();
        }
        return path;
    }
}
