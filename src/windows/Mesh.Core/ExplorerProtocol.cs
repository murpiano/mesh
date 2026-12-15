using System.Buffers.Binary;
using System.Text;

namespace Mesh.Core;

public enum ExplorerOp : byte { List = 1, Stat, Read, BeginWrite, Write, Commit, Abort, Mkdir, Rename, Delete }
public sealed record ExplorerEntry(string Name, string Path, bool Directory, long Size, long Modified, string Version);
public sealed record ExplorerPacket(string Id = "", ExplorerOp Op = ExplorerOp.List, bool Reply = false,
    string Path = "", string Target = "", long Offset = 0, long Size = 0, string Version = "",
    byte[]? Data = null, IReadOnlyList<ExplorerEntry>? Entries = null, string Error = "");
public sealed class ExplorerMessage(ExplorerPacket packet) : MeshMessage
{
    public ExplorerPacket Packet { get; } = packet;
    public override bool Replayable => false;
}

/// <summary>Version 1 explorer RPC, inside the authenticated session. Big endian, bounded frames.</summary>
public static class ExplorerProtocol
{
    public const int ChunkSize = 65_536;
    public const int PageSize = 256;
    public const int MaxPacketBytes = 512 * 1024;
    public static IReadOnlyList<ExplorerEntry> Page(IEnumerable<ExplorerEntry> items)
    {
        var page = new List<ExplorerEntry>(); int budget = 256 * 1024;
        foreach (var entry in items)
        {
            var bytes = 40 + Encoding.UTF8.GetByteCount(entry.Name) + Encoding.UTF8.GetByteCount(entry.Path) + Encoding.UTF8.GetByteCount(entry.Version);
            if (page.Count == PageSize || bytes > budget) break;
            page.Add(entry); budget -= bytes;
        }
        return page;
    }
    public static async Task WriteAsync(Stream stream, ExplorerPacket packet)
    {
        using var body = new MemoryStream();
        body.WriteByte((byte)packet.Op); body.WriteByte(packet.Reply ? (byte)1 : (byte)0);
        WriteString(body, packet.Id); WriteString(body, packet.Path); WriteString(body, packet.Target);
        WriteLong(body, packet.Offset); WriteLong(body, packet.Size);
        WriteString(body, packet.Version); WriteString(body, packet.Error);
        var data = packet.Data ?? Array.Empty<byte>();
        if (data.Length > ChunkSize) throw new InvalidDataException("Explorer chunk too large.");
        WriteInt(body, data.Length); body.Write(data);
        var entries = packet.Entries ?? Array.Empty<ExplorerEntry>();
        if (entries.Count > PageSize) throw new InvalidDataException("Explorer page too large.");
        WriteInt(body, entries.Count);
        foreach (var item in entries)
        {
            WriteString(body, item.Name); WriteString(body, item.Path); body.WriteByte(item.Directory ? (byte)1 : (byte)0);
            WriteLong(body, item.Size); WriteLong(body, item.Modified); WriteString(body, item.Version);
        }
        if (body.Length > MaxPacketBytes) throw new InvalidDataException("Explorer packet too large.");
        var length = new byte[4]; BinaryPrimitives.WriteInt32BigEndian(length, (int)body.Length);
        await stream.WriteAsync(length); await stream.WriteAsync(body.ToArray());
    }
    public static async Task<ExplorerPacket> ReadAsync(Stream stream)
    {
        var length = BinaryPrimitives.ReadInt32BigEndian(await PairingProtocol.ReadBytesAsync(stream, 4));
        if (length < 0 || length > MaxPacketBytes) throw new InvalidDataException("Invalid explorer packet length.");
        using var body = new MemoryStream(await PairingProtocol.ReadBytesAsync(stream, length));
        var op = (ExplorerOp)ReadByte(body);
        if (!Enum.IsDefined(op)) throw new InvalidDataException("Unknown explorer operation.");
        var reply = ReadBool(body); var id = ReadString(body); var path = ReadString(body); var target = ReadString(body);
        var offset = ReadLong(body); var size = ReadLong(body); var version = ReadString(body); var error = ReadString(body);
        var dataLength = ReadInt(body);
        if (dataLength < 0 || dataLength > ChunkSize) throw new InvalidDataException("Invalid explorer chunk length.");
        var data = new byte[dataLength]; body.ReadExactly(data);
        var count = ReadInt(body);
        if (count < 0 || count > PageSize) throw new InvalidDataException("Invalid explorer page length.");
        var entries = new List<ExplorerEntry>(count);
        for (var i = 0; i < count; i++) entries.Add(new(ReadString(body), ReadString(body), ReadBool(body), ReadLong(body), ReadLong(body), ReadString(body)));
        if (body.Position != body.Length) throw new InvalidDataException("Trailing explorer packet data.");
        return new(id, op, reply, path, target, offset, size, version, data, entries, error);
    }
    private static void WriteInt(Stream s, int n) { Span<byte> b = stackalloc byte[4]; BinaryPrimitives.WriteInt32BigEndian(b, n); s.Write(b); }
    private static int ReadInt(Stream s) { Span<byte> b = stackalloc byte[4]; s.ReadExactly(b); return BinaryPrimitives.ReadInt32BigEndian(b); }
    private static void WriteLong(Stream s, long n) { Span<byte> b = stackalloc byte[8]; BinaryPrimitives.WriteInt64BigEndian(b, n); s.Write(b); }
    private static long ReadLong(Stream s) { Span<byte> b = stackalloc byte[8]; s.ReadExactly(b); return BinaryPrimitives.ReadInt64BigEndian(b); }
    private static void WriteString(Stream s, string value) { var b = Encoding.UTF8.GetBytes(value); if (b.Length > 32768) throw new InvalidDataException("Explorer string too long."); WriteInt(s, b.Length); s.Write(b); }
    private static string ReadString(Stream s) { var n = ReadInt(s); if (n < 0 || n > 32768) throw new InvalidDataException("Invalid explorer string length."); var b = new byte[n]; s.ReadExactly(b); return new UTF8Encoding(false, true).GetString(b); }
    private static byte ReadByte(Stream s) { var b = s.ReadByte(); if (b < 0) throw new EndOfStreamException(); return (byte)b; }
    private static bool ReadBool(Stream s) => ReadByte(s) switch { 0 => false, 1 => true, _ => throw new InvalidDataException("Invalid explorer boolean.") };
}
