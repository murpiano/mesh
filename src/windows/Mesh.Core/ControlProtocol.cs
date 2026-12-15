using System.Buffers.Binary;
using System.Text;

namespace Mesh.Core;

/// <summary>What a control request asks the other device to do. Numbers are the wire format and
/// mirror ControlProtocol.kt; one this build does not know is answered with an error instead of
/// ending the session.</summary>
public enum ControlOp : byte
{
    /// <summary>What the device is and how it can be reached. The only request that needs no
    /// permission: it is how the other side learns whether to offer control at all.</summary>
    Info = 1,
    ListApps = 2,
    LaunchApp = 3,
    ListWindows = 4,
    FocusWindow = 5,
    CloseWindow = 6,
    /// <summary>Resizes a window to a given shape, so it is readable on a phone screen.</summary>
    FitWindow = 7,
    OpenPath = 8,
    OpenUrl = 9,
    /// <summary>Answered with a token and a port for the picture channel.</summary>
    StartDesktop = 10,
    ListTerminals = 11,
    /// <summary>Starts a terminal or attaches to a running one; answered with a token and a port.</summary>
    StartTerminal = 12,
    CloseTerminal = 13,
    /// <summary>Asks a phone to start sharing its screen; a person there has to agree.</summary>
    RequestScreen = 14,
    GetClipboard = 15,
    SetClipboard = 16,
    /// <summary>Back, Home and the rest of a phone's own navigation.</summary>
    PhoneAction = 17,
    DesktopFrame = 18,
    PointerClick = 19,
    TypeText = 20,
    PointerScroll = 21
}

/// <summary>One row of a list a control request returns: an app, a window, a terminal, an
/// address. <see cref="Kind"/> means whatever the request that returned it says it means.</summary>
public sealed record ControlItem(string Id, string Title, string Detail = "", int Kind = 0);

public sealed record ControlPacket(string Id = "", ControlOp Op = ControlOp.Info, bool Reply = false,
    string Text = "", string Arg = "", long Number = 0, IReadOnlyList<ControlItem>? Items = null, string Error = "")
{
    public IReadOnlyList<ControlItem> List => Items ?? Array.Empty<ControlItem>();
}

public sealed class ControlMessage(ControlPacket packet) : MeshMessage
{
    public ControlPacket Packet { get; } = packet;

    /// <summary>A click or a command repeated minutes later, after a reconnect, would land on
    /// whatever is there by then.</summary>
    public override bool Replayable => false;
}

/// <summary>
/// The control RPC, inside the authenticated session: big endian, a length in front of the whole
/// packet. Only sent to a peer that negotiated <see cref="MeshProtocol.Session"/> — an older build
/// would treat the tag as garbage and drop the session. Mirrors ControlProtocol.kt byte for byte.
/// </summary>
public static class ControlProtocol
{
    public const int MaxPacketBytes = 1024 * 1024;
    public const int MaxStringBytes = 256 * 1024;
    public const int MaxItems = 2000;

    public static byte[] Encode(ControlPacket packet)
    {
        using var body = new MemoryStream();
        body.WriteByte((byte)packet.Op);
        body.WriteByte(packet.Reply ? (byte)1 : (byte)0);
        WriteString(body, packet.Id);
        WriteString(body, packet.Text);
        WriteString(body, packet.Arg);
        Span<byte> number = stackalloc byte[8];
        BinaryPrimitives.WriteInt64BigEndian(number, packet.Number);
        body.Write(number);
        WriteString(body, packet.Error);
        var items = packet.List;
        if (items.Count > MaxItems) throw new InvalidDataException("Control list too long.");
        WriteInt(body, items.Count);
        foreach (var item in items)
        {
            WriteString(body, item.Id);
            WriteString(body, item.Title);
            WriteString(body, item.Detail);
            WriteInt(body, item.Kind);
        }
        if (body.Length > MaxPacketBytes) throw new InvalidDataException("Control packet too large.");
        return body.ToArray();
    }

    public static ControlPacket Decode(byte[] bytes)
    {
        if (bytes.Length > MaxPacketBytes) throw new InvalidDataException("Control packet too large.");
        using var body = new MemoryStream(bytes);
        var op = (ControlOp)ReadByte(body);
        var replyByte = ReadByte(body);
        if (replyByte > 1) throw new InvalidDataException("Invalid control reply flag.");
        var reply = replyByte == 1;
        var id = ReadString(body);
        var text = ReadString(body);
        var arg = ReadString(body);
        Span<byte> number = stackalloc byte[8];
        body.ReadExactly(number);
        var error = ReadString(body);
        var count = ReadInt(body);
        if (count is < 0 or > MaxItems) throw new InvalidDataException("Invalid control list length.");
        var items = new List<ControlItem>(Math.Min(count, 256));
        for (var i = 0; i < count; i++)
            items.Add(new ControlItem(ReadString(body), ReadString(body), ReadString(body), ReadInt(body)));
        if (body.Position != body.Length) throw new InvalidDataException("Trailing control data.");
        return new ControlPacket(id, op, reply, text, arg, BinaryPrimitives.ReadInt64BigEndian(number), items, error);
    }

    public static async Task WriteAsync(Stream stream, ControlPacket packet)
    {
        var body = Encode(packet);
        var length = new byte[4];
        BinaryPrimitives.WriteInt32BigEndian(length, body.Length);
        await stream.WriteAsync(length);
        await stream.WriteAsync(body);
    }

    public static async Task<ControlPacket> ReadAsync(Stream stream)
    {
        var length = BinaryPrimitives.ReadInt32BigEndian(await PairingProtocol.ReadBytesAsync(stream, 4));
        // Validate before allocating so a hostile length prefix cannot force a huge buffer.
        if (length is < 0 or > MaxPacketBytes) throw new InvalidDataException("Invalid control packet length.");
        return Decode(await PairingProtocol.ReadBytesAsync(stream, length));
    }

    private static void WriteInt(Stream s, int n)
    {
        Span<byte> b = stackalloc byte[4];
        BinaryPrimitives.WriteInt32BigEndian(b, n);
        s.Write(b);
    }

    private static int ReadInt(Stream s)
    {
        Span<byte> b = stackalloc byte[4];
        s.ReadExactly(b);
        return BinaryPrimitives.ReadInt32BigEndian(b);
    }

    private static void WriteString(Stream s, string value)
    {
        var bytes = Encoding.UTF8.GetBytes(value);
        if (bytes.Length > MaxStringBytes || s.Length + 4 + bytes.Length > MaxPacketBytes)
            throw new InvalidDataException("Control packet or string too large.");
        WriteInt(s, bytes.Length);
        s.Write(bytes);
    }

    private static string ReadString(Stream s)
    {
        var length = ReadInt(s);
        if (length is < 0 or > MaxStringBytes || length > s.Length - s.Position)
            throw new InvalidDataException("Invalid control string length.");
        var bytes = new byte[length];
        s.ReadExactly(bytes);
        return Encoding.UTF8.GetString(bytes);
    }

    private static byte ReadByte(Stream s)
    {
        var b = s.ReadByte();
        if (b < 0) throw new EndOfStreamException();
        return (byte)b;
    }
}
