using System.Buffers.Binary;
using System.Text;

namespace Mesh.Core;

public sealed record ClipboardPacket(string Id, bool Reply = false, string Text = "", string Error = "");

/// <summary>Explicit text clipboard requests. Contents are never part of chat history.</summary>
public static class ClipboardProtocol
{
    public const int MaxTextBytes = 1_048_576;

    public static async Task WriteAsync(Stream stream, ClipboardPacket packet)
    {
        var text = Encoding.UTF8.GetBytes(packet.Text);
        if (text.Length > MaxTextBytes) throw new InvalidDataException("Clipboard text is larger than 1 MiB.");
        Validate(packet);
        await PairingProtocol.WriteStringAsync(stream, packet.Id);
        await PairingProtocol.WriteByteAsync(stream, packet.Reply ? (byte)1 : (byte)0);
        var length = new byte[4]; BinaryPrimitives.WriteInt32BigEndian(length, text.Length);
        await stream.WriteAsync(length); await stream.WriteAsync(text);
        await PairingProtocol.WriteStringAsync(stream, packet.Error);
    }

    public static async Task<ClipboardPacket> ReadAsync(Stream stream)
    {
        var id = await PairingProtocol.ReadStringAsync(stream);
        var reply = await PairingProtocol.ReadByteAsync(stream);
        if (reply > 1) throw new InvalidDataException("Invalid clipboard reply flag.");
        var length = new byte[4]; await stream.ReadExactlyAsync(length);
        var count = BinaryPrimitives.ReadInt32BigEndian(length);
        if (count < 0 || count > MaxTextBytes) throw new InvalidDataException("Clipboard text is larger than 1 MiB.");
        var text = new byte[count]; await stream.ReadExactlyAsync(text);
        var packet = new ClipboardPacket(id, reply == 1, Encoding.UTF8.GetString(text), await PairingProtocol.ReadStringAsync(stream));
        Validate(packet);
        return packet;
    }

    private static void Validate(ClipboardPacket packet)
    {
        if (string.IsNullOrWhiteSpace(packet.Id) || (!packet.Reply && (packet.Text.Length > 0 || packet.Error.Length > 0))
            || (packet.Text.Length > 0 && packet.Error.Length > 0))
            throw new InvalidDataException("Invalid clipboard packet.");
    }
}

public sealed class ClipboardMessage(ClipboardPacket packet) : MeshMessage
{
    public ClipboardPacket Packet { get; } = packet;
    public override bool Replayable => false;
}
