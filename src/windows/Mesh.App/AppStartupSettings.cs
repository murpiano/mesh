using System;
using System.IO;
using Microsoft.Win32;
using Mesh.Core;

namespace Mesh.App;

internal static class AppStartupSettings
{
    private const string RunKey = @"Software\Microsoft\Windows\CurrentVersion\Run";
    private static readonly string PreferencePath = Path.Combine(MeshApp.DataDir, "launch_at_startup.txt");

    public static bool Enabled => File.Exists(PreferencePath) &&
        File.ReadAllText(PreferencePath).Trim() == "1";

    public static void SetEnabled(bool enabled, bool hasMappedDrives)
    {
        Directory.CreateDirectory(MeshApp.DataDir);
        if (enabled) File.WriteAllText(PreferencePath, "1");
        else File.Delete(PreferencePath);
        Apply(hasMappedDrives);
    }

    public static void Apply(bool hasMappedDrives)
    {
        using var key = Registry.CurrentUser.CreateSubKey(RunKey)
            ?? throw new IOException("Windows startup settings are unavailable.");
        if (Enabled || hasMappedDrives)
        {
            var executable = Environment.ProcessPath
                ?? throw new IOException("Application path is unavailable.");
            key.SetValue(MeshApp.Name, '"' + executable + '"');
        }
        else key.DeleteValue(MeshApp.Name, false);
    }
}
