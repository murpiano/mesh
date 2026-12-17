using System;
using System.Collections.Generic;
using System.Collections.Concurrent;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Text.Json;
using System.Threading.Tasks;
using Microsoft.Win32;
using Mesh.Core;

namespace Mesh.App;

/// <summary>Persists Windows drive mappings. The WebDAV gateway runs inside the tray app;
/// Windows handles the Explorer navigation item and reports disconnected drives.</summary>
internal sealed class MeshDriveManager
{
    private readonly string _statePath = Path.Combine(MeshApp.DataDir, "network_drives.json");
    private readonly ConcurrentDictionary<string, string> _letters;

    public MeshDriveManager()
    {
        try { _letters = new(JsonSerializer.Deserialize<Dictionary<string, string>>(File.ReadAllText(_statePath)) ?? new()); }
        catch (IOException) { _letters = new(); }
        catch (JsonException) { _letters = new(); }
    }

    public string? LetterFor(string peer) => _letters.GetValueOrDefault(peer);

    public async Task ReconnectIfNeededAsync(string peer)
    {
        if (!_letters.TryGetValue(peer, out var drive)) return;
        if (await RunNetUseAsync("use", drive) != 0)
        {
            // The user removed the mapping in Explorer. Respect that choice.
            _letters.TryRemove(peer, out _);
            Save();
            if (_letters.Count == 0) SetStartup(false);
            return;
        }
        if (Directory.Exists(drive + "\\")) return;
        await RunNetUseAsync("use", drive, "/delete", "/y");
        var url = $"http://127.0.0.1:{MeshWebDavBridge.Port}/{peer}/";
        var exit = await RunNetUseAsync("use", drive, url, "/persistent:yes");
        if (exit != 0) DebugLog.Write("Network drive reconnect failed: " + drive + " exit=" + exit);
    }

    public async Task<string> ConnectAsync(string peer, string? displayName = null)
    {
        if (!Guid.TryParse(peer, out _)) throw new IOException("Invalid device ID.");
        if (_letters.TryGetValue(peer, out var existing))
        {
            if (await RunNetUseAsync("use", existing) == 0)
            {
                if (displayName != null) SetDisplayName(peer, displayName);
                return existing;
            }
            _letters.TryRemove(peer, out _);
            Save();
        }
        await EnsureWebClientAsync();
        var used = DriveInfo.GetDrives().Select(d => d.Name[0]).ToHashSet();
        foreach (var letter in _letters.Values) used.Add(letter[0]);
        var chosen = Enumerable.Range('D', 'Z' - 'D' + 1).Select(c => (char)c)
            .Reverse().FirstOrDefault(c => !used.Contains(c));
        if (chosen == default) throw new IOException("No drive letter is available.");
        var drive = chosen + ":";
        var url = $"http://127.0.0.1:{MeshWebDavBridge.Port}/{peer}/";
        var exit = await RunNetUseAsync("use", drive, url, "/persistent:yes");
        if (exit != 0) throw new IOException("Windows could not connect the network drive (net use: " + exit + ").");
        _letters[peer] = drive;
        Save();
        SetStartup(true);
        if (displayName != null) SetDisplayName(peer, displayName);
        return drive;
    }

    public void SetDisplayName(string peer, string name)
    {
        var drive = LetterFor(peer);
        if (drive == null || string.IsNullOrWhiteSpace(name)) return;
        var label = SharedFolder.FolderName(name);
        try
        {
            // Same Shell operation as renaming a mapped drive in Explorer. It changes only
            // the label, not the persistent mapping or the files behind it.
            var shellType = Type.GetTypeFromProgID("Shell.Application")
                ?? throw new IOException("Windows Shell is unavailable.");
            dynamic shell = Activator.CreateInstance(shellType)!;
            dynamic folder = shell.NameSpace(drive);
            if (folder == null) throw new IOException("The mapped drive is unavailable.");
            folder.Self.Name = label;
        }
        catch (Exception ex) { DebugLog.Write("Network drive label: " + ex); }
        try
        {
            // WebClient creates two MountPoints2 entries for one mapping. Explorer's
            // Network Locations list uses the DavWWWRoot entry, while the drive uses
            // the other entry. Shell rename updates only one of them.
            using var mounts = Registry.CurrentUser.OpenSubKey(
                @"Software\Microsoft\Windows\CurrentVersion\Explorer\MountPoints2", writable: true);
            if (mounts == null) return;
            var prefix = $"##127.0.0.1@{MeshWebDavBridge.Port}#";
            foreach (var keyName in mounts.GetSubKeyNames())
            {
                if (!keyName.StartsWith(prefix, StringComparison.OrdinalIgnoreCase) ||
                    !keyName.EndsWith("#" + peer, StringComparison.OrdinalIgnoreCase)) continue;
                using var item = mounts.OpenSubKey(keyName, writable: true);
                item?.SetValue("_LabelFromReg", label, RegistryValueKind.String);
            }
        }
        catch (Exception ex) { DebugLog.Write("Network location label: " + ex); }
    }

    public async Task DisconnectAsync(string peer)
    {
        if (!_letters.TryGetValue(peer, out var drive)) return;
        var exit = await RunNetUseAsync("use", drive, "/delete", "/y");
        if (exit != 0 && await RunNetUseAsync("use", drive) == 0)
            throw new IOException("Could not remove the network drive (net use: " + exit + ").");
        _letters.TryRemove(peer, out _);
        Save();
        if (_letters.Count == 0) SetStartup(false);
    }

    private void Save()
    {
        Directory.CreateDirectory(MeshApp.DataDir);
        var temp = _statePath + ".tmp";
        File.WriteAllText(temp, JsonSerializer.Serialize(_letters));
        File.Move(temp, _statePath, true);
    }

    private static async Task<int> RunNetUseAsync(params string[] args)
    {
        var info = new ProcessStartInfo("net.exe") { UseShellExecute = false, CreateNoWindow = true,
            RedirectStandardOutput = true, RedirectStandardError = true };
        foreach (var arg in args) info.ArgumentList.Add(arg);
        using var process = Process.Start(info) ?? throw new IOException("net.exe could not start.");
        var output = process.StandardOutput.ReadToEndAsync();
        var error = process.StandardError.ReadToEndAsync();
        await process.WaitForExitAsync();
        DebugLog.Write("net use: " + await output + " " + await error);
        return process.ExitCode;
    }

    private static async Task EnsureWebClientAsync()
    {
        if (await IsWebClientReadyAsync()) return;
        // Windows requires elevation once to start its WebDAV redirector. Its own UAC dialog
        // provides the user's approval; no elevated rights are held by Mesh afterwards.
        var command = "$ErrorActionPreference='Stop'; " +
            "foreach ($k in @('HKLM:\\SYSTEM\\CurrentControlSet\\Services\\WebClient\\Parameters', " +
            "'HKLM:\\SYSTEM\\CurrentControlSet\\Services\\MRxDAV\\Parameters')) { " +
            "New-ItemProperty $k FileInformationCacheLifeTimeInSec -PropertyType DWord -Value 0 -Force | Out-Null; " +
            "New-ItemProperty $k FileNotFoundCacheLifeTimeInSec -PropertyType DWord -Value 0 -Force | Out-Null; " +
            "New-ItemProperty $k DirectoryCacheLifeTimeInSec -PropertyType DWord -Value 0 -Force | Out-Null }; " +
            "Set-Service WebClient -StartupType Automatic; " +
            "if ((Get-Service WebClient).Status -eq 'Running') { Restart-Service WebClient -Force } else { Start-Service WebClient }";
        var info = new ProcessStartInfo("powershell.exe") { UseShellExecute = true, Verb = "runas",
            WindowStyle = ProcessWindowStyle.Hidden };
        info.ArgumentList.Add("-NoProfile");
        info.ArgumentList.Add("-Command");
        info.ArgumentList.Add(command);
        using var process = Process.Start(info) ?? throw new IOException("The WebClient service is not running.");
        await process.WaitForExitAsync();
        if (process.ExitCode != 0 || !await IsWebClientReadyAsync())
            throw new IOException("The WebClient service is not running. Approve the Windows prompt and try again.");
    }

    private static async Task<bool> IsWebClientReadyAsync()
    {
        var info = new ProcessStartInfo("powershell.exe") { UseShellExecute = false, CreateNoWindow = true,
            RedirectStandardOutput = true };
        info.ArgumentList.Add("-NoProfile");
        info.ArgumentList.Add("-Command");
        info.ArgumentList.Add("$p=Get-ItemProperty 'HKLM:\\SYSTEM\\CurrentControlSet\\Services\\WebClient\\Parameters'; " +
            "$q=Get-ItemProperty 'HKLM:\\SYSTEM\\CurrentControlSet\\Services\\MRxDAV\\Parameters'; " +
            "if ((Get-Service WebClient).Status -eq 'Running' -and " +
            "$p.FileInformationCacheLifeTimeInSec -eq 0 -and $p.FileNotFoundCacheLifeTimeInSec -eq 0 -and " +
            "$p.DirectoryCacheLifeTimeInSec -eq 0 -and $q.FileInformationCacheLifeTimeInSec -eq 0 -and " +
            "$q.FileNotFoundCacheLifeTimeInSec -eq 0 -and $q.DirectoryCacheLifeTimeInSec -eq 0) { 'READY' }");
        using var process = Process.Start(info) ?? throw new IOException("Could not check the WebClient service.");
        var output = await process.StandardOutput.ReadToEndAsync();
        await process.WaitForExitAsync();
        return process.ExitCode == 0 && output.Trim() == "READY";
    }

    private void SetStartup(bool enabled)
    {
        using var key = Registry.CurrentUser.CreateSubKey(@"Software\Microsoft\Windows\CurrentVersion\Run");
        if (enabled)
        {
            var exe = Environment.ProcessPath ?? throw new IOException("Application path is unavailable.");
            key.SetValue(MeshApp.Name, '"' + exe + '"');
        }
        else key.DeleteValue(MeshApp.Name, false);
    }
}
