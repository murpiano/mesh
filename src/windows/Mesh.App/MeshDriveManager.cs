using System;
using System.Collections.Generic;
using System.Collections.Concurrent;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Text.Json;
using System.Threading;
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
    private readonly SemaphoreSlim _mappingGate = new(1, 1);

    public MeshDriveManager()
    {
        try { _letters = new(JsonSerializer.Deserialize<Dictionary<string, string>>(File.ReadAllText(_statePath)) ?? new()); }
        catch (IOException) { _letters = new(); }
        catch (JsonException) { _letters = new(); }
    }

    public string? LetterFor(string peer) => _letters.GetValueOrDefault(peer);
    public bool HasMappings => !_letters.IsEmpty;

    public async Task ReconnectIfNeededAsync(string peer)
    {
        await _mappingGate.WaitAsync();
        try { await ReconnectCoreAsync(peer); }
        finally { _mappingGate.Release(); }
    }

    private async Task ReconnectCoreAsync(string peer)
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
        // ShareState, ShareReply and an explicit open can arrive together.
        // One mapping operation owns drive-letter selection and state persistence.
        await _mappingGate.WaitAsync();
        try { return await ConnectCoreAsync(peer, displayName); }
        finally { _mappingGate.Release(); }
    }

    private async Task<string> ConnectCoreAsync(string peer, string? displayName)
    {
        if (!Guid.TryParse(peer, out _)) throw new IOException("Invalid device ID.");
        if (_letters.TryGetValue(peer, out var existing))
        {
            if (await RunNetUseAsync("use", existing) == 0)
            {
                // `net use X:` also succeeds for a remembered but disconnected
                // mapping. Restore it before asking Explorer to open the drive.
                if (!await Task.Run(() => Directory.Exists(existing + "\\")))
                {
                    var restored = await RunNetUseAsync("use", existing,
                        $"http://127.0.0.1:{MeshWebDavBridge.Port}/{peer}/", "/persistent:yes");
                    if (restored != 0) throw new IOException("Windows could not restore the network drive (net use: " + restored + ").");
                }
                if (displayName != null) SetDisplayName(peer, displayName);
                return existing;
            }
            _letters.TryRemove(peer, out _);
            Save();
        }
        await EnsureWebClientAsync();
        var used = DriveInfo.GetDrives().Select(d => d.Name[0]).ToHashSet();
        foreach (var letter in _letters.Values) used.Add(letter[0]);
        // DriveInfo omits disconnected persistent mappings. Never offer their
        // letters to `net use`, which would wait for a hidden replacement prompt.
        using (var network = Registry.CurrentUser.OpenSubKey("Network"))
            foreach (var key in network?.GetSubKeyNames() ?? Array.Empty<string>())
                if (key.Length == 1) used.Add(char.ToUpperInvariant(key[0]));
        char chosen = default;
        foreach (var candidate in Enumerable.Range('D', 'Z' - 'D' + 1).Select(c => (char)c).Reverse())
        {
            if (used.Contains(candidate)) continue;
            if (await RunNetUseAsync("use", candidate + ":") == 0) continue;
            chosen = candidate;
            break;
        }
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
        // Shell.NameSpace may enumerate the drive through this app's WebDAV
        // bridge. Keep the UI free to deliver the peer's explorer replies.
        _ = Task.Run(() => SetDisplayNameCore(peer, name));
    }

    private void SetDisplayNameCore(string peer, string name)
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
        await _mappingGate.WaitAsync();
        try { await DisconnectCoreAsync(peer); }
        finally { _mappingGate.Release(); }
    }

    private async Task DisconnectCoreAsync(string peer)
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
            RedirectStandardOutput = true, RedirectStandardError = true, RedirectStandardInput = true };
        foreach (var arg in args) info.ArgumentList.Add(arg);
        using var process = Process.Start(info) ?? throw new IOException("net.exe could not start.");
        process.StandardInput.Close(); // Never confirm replacement of an existing mapping.
        var output = process.StandardOutput.ReadToEndAsync();
        var error = process.StandardError.ReadToEndAsync();
        using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(30));
        try { await process.WaitForExitAsync(timeout.Token); }
        catch (OperationCanceledException)
        {
            if (!process.HasExited) process.Kill(entireProcessTree: true);
            await process.WaitForExitAsync();
            DebugLog.Write("net use timed out: " + await output + " " + await error);
            throw new IOException("Windows timed out connecting the network drive. Try opening the folder again.");
        }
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
        AppStartupSettings.Apply(enabled);
    }
}
