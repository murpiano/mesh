using System;
using System.Collections.Generic;
using System.IO;
using System.Text.Json;
namespace Mesh.Core;

/// <summary>Per-peer local permission and the last offer received from that peer.</summary>
public sealed class ShareAccessStore
{
    private readonly string _path;
    private readonly Dictionary<string, ShareRecord> _records;

    public ShareAccessStore(string dataDirectory)
    {
        _path = Path.Combine(dataDirectory, "sharing.json");
        try { _records = JsonSerializer.Deserialize<Dictionary<string, ShareRecord>>(File.ReadAllText(_path)) ?? new(); }
        catch (IOException) { _records = new(); }
        catch (JsonException) { _records = new(); }
    }

    public bool Own(string peer) => _records.GetValueOrDefault(peer)?.Own ?? false;
    public bool Remote(string peer) => _records.GetValueOrDefault(peer)?.Remote ?? false;
    public bool Granted(string peer) => _records.GetValueOrDefault(peer)?.Granted ?? false;
    public void SetOwn(string peer, bool enabled) => Set(peer, old => old with { Own = enabled });
    public void SetRemote(string peer, bool enabled, string name) => Set(peer, old => old with
        { Remote = enabled, Granted = old.Granted || enabled, Name = name });
    public void SetGranted(string peer, string name) => Set(peer, old => old with { Granted = true, Name = name });
    public void Forget(string peer)
    {
        if (_records.Remove(peer)) Save();
    }

    private void Set(string peer, Func<ShareRecord, ShareRecord> update)
    {
        if (!Guid.TryParse(peer, out _)) throw new ArgumentException("Invalid device ID.", nameof(peer));
        _records[peer] = update(_records.GetValueOrDefault(peer) ?? new ShareRecord());
        Save();
    }

    private void Save()
    {
        Directory.CreateDirectory(Path.GetDirectoryName(_path)!);
        var temp = _path + ".tmp";
        File.WriteAllText(temp, JsonSerializer.Serialize(_records));
        File.Move(temp, _path, true);
    }

    public sealed record ShareRecord(bool Own = false, bool Remote = false, string Name = "", bool Granted = false);
}
