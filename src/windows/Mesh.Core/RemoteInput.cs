using System.Buffers.Binary;
using System.Text;

namespace Mesh.Core;

/// <summary>What one <see cref="RemoteInput"/> does. Numbers are the wire format.</summary>
public enum RemoteInputKind : byte
{
    /// <summary>Pointer to X, Y.</summary>
    Move = 1,
    /// <summary>Button A (0 left, 1 right, 2 middle), B = 1 pressed or 0 released, at X, Y;
    /// where the pointer already is when X is negative.</summary>
    Button = 2,
    /// <summary>A horizontal, B vertical, 120 per notch, at X, Y (or in place, as above).</summary>
    Wheel = 3,
    /// <summary>Pointer moved by X, Y pixels of the controlled screen.</summary>
    MoveBy = 4,
    /// <summary>Windows virtual key A, B = 1 pressed or 0 released.</summary>
    Key = 5,
    /// <summary>Types Text.</summary>
    Text = 6,
    /// <summary>What to show: Text is a window id, a monitor id or empty for the main screen,
    /// A the longest side to send, B the bitrate in kbit/s.</summary>
    View = 7,
    /// <summary>One finger along Points over A milliseconds.</summary>
    Gesture = 8,
    /// <summary>A <see cref="PhoneAction"/> in A.</summary>
    Action = 9
}

/// <summary>A phone's own navigation, as asked for by the PC. Numbers are the wire format.</summary>
public enum PhoneAction
{
    Back = 1,
    Home = 2,
    Recents = 3,
    Notifications = 4,
    QuickSettings = 5,
    LockScreen = 6,
    PowerDialog = 7,
    Screenshot = 8,
    VolumeUp = 9,
    VolumeDown = 10
}

/// <summary>
/// One input event for the device whose screen is being shown. X and Y are positions in the shown
/// picture, 0 to <see cref="Scale"/> across and down, so neither side needs to know the other's
/// resolution. Mirrors RemoteInput.kt byte for byte: 1 byte kind, four big-endian i32 (X, Y, A, B),
/// u32 text length + UTF-8, u16 point count + pairs of u16.
/// </summary>
public sealed record RemoteInput(RemoteInputKind Kind, int X = 0, int Y = 0, int A = 0, int B = 0, string Text = "",
    IReadOnlyList<(int X, int Y)>? Points = null)
{
    public const int Scale = 65535;
    public const int MaxTextBytes = 256 * 1024;
    public const int MaxPoints = 512;

    public byte[] Encode()
    {
        var text = Encoding.UTF8.GetBytes(Text);
        if (text.Length > MaxTextBytes) throw new ArgumentException("Input text too long.");
        var points = Points ?? Array.Empty<(int X, int Y)>();
        if (points.Count > MaxPoints) throw new ArgumentException("Input path too long.");
        var bytes = new byte[1 + 16 + 4 + text.Length + 2 + points.Count * 4];
        var span = bytes.AsSpan();
        span[0] = (byte)Kind;
        BinaryPrimitives.WriteInt32BigEndian(span[1..], X);
        BinaryPrimitives.WriteInt32BigEndian(span[5..], Y);
        BinaryPrimitives.WriteInt32BigEndian(span[9..], A);
        BinaryPrimitives.WriteInt32BigEndian(span[13..], B);
        BinaryPrimitives.WriteInt32BigEndian(span[17..], text.Length);
        text.CopyTo(span[21..]);
        var at = 21 + text.Length;
        BinaryPrimitives.WriteUInt16BigEndian(span[at..], (ushort)points.Count);
        at += 2;
        foreach (var (x, y) in points)
        {
            BinaryPrimitives.WriteUInt16BigEndian(span[at..], (ushort)Math.Clamp(x, 0, Scale));
            BinaryPrimitives.WriteUInt16BigEndian(span[(at + 2)..], (ushort)Math.Clamp(y, 0, Scale));
            at += 4;
        }
        return bytes;
    }

    public static RemoteInput Decode(ReadOnlySpan<byte> span)
    {
        if (span.Length < 23) throw new InvalidDataException("Input event too short.");
        var length = BinaryPrimitives.ReadInt32BigEndian(span[17..]);
        if (length is < 0 or > MaxTextBytes || span.Length < 23 + length)
            throw new InvalidDataException("Invalid input text length.");
        var text = Encoding.UTF8.GetString(span.Slice(21, length));
        var at = 21 + length;
        int count = BinaryPrimitives.ReadUInt16BigEndian(span[at..]);
        at += 2;
        if (count > MaxPoints || span.Length != at + count * 4) throw new InvalidDataException("Invalid input path.");
        var points = new (int X, int Y)[count];
        for (var i = 0; i < count; i++, at += 4)
            points[i] = (BinaryPrimitives.ReadUInt16BigEndian(span[at..]),
                BinaryPrimitives.ReadUInt16BigEndian(span[(at + 2)..]));
        return new RemoteInput((RemoteInputKind)span[0],
            BinaryPrimitives.ReadInt32BigEndian(span[1..]), BinaryPrimitives.ReadInt32BigEndian(span[5..]),
            BinaryPrimitives.ReadInt32BigEndian(span[9..]), BinaryPrimitives.ReadInt32BigEndian(span[13..]),
            text, points);
    }
}

/// <summary>
/// What the picture of a PC shows right now: the size of the shown area in its own pixels, where
/// the pointer is in it (0 to <see cref="RemoteInput.Scale"/>, negative when outside), the window
/// it belongs to (empty for a whole screen) and that window's program, e.g. <c>Code.exe</c>.
/// <see cref="Problem"/> is why there is no picture at the moment, empty while there is one.
/// Mirrors DesktopStatus.kt.
/// </summary>
public sealed record DesktopStatus(int Width, int Height, int PointerX, int PointerY, string Title = "",
    string Program = "", string Problem = "")
{
    public byte[] Encode()
    {
        using var body = new MemoryStream();
        Span<byte> number = stackalloc byte[4];
        foreach (var value in new[] { Width, Height, PointerX, PointerY })
        {
            BinaryPrimitives.WriteInt32BigEndian(number, value);
            body.Write(number);
        }
        foreach (var text in new[] { Title, Program, Problem })
        {
            var bytes = Encoding.UTF8.GetBytes(text.Length > 512 ? text[..512] : text);
            BinaryPrimitives.WriteInt32BigEndian(number, bytes.Length);
            body.Write(number);
            body.Write(bytes);
        }
        return body.ToArray();
    }

    public static DesktopStatus Decode(byte[] payload)
    {
        using var body = new MemoryStream(payload);
        var numbers = new byte[4];
        int Int()
        {
            body.ReadExactly(numbers);
            return BinaryPrimitives.ReadInt32BigEndian(numbers);
        }
        string Text()
        {
            var length = Int();
            if (length < 0 || length > body.Length - body.Position)
                throw new InvalidDataException("Invalid status text length.");
            var bytes = new byte[length];
            body.ReadExactly(bytes);
            return Encoding.UTF8.GetString(bytes);
        }
        return new DesktopStatus(Int(), Int(), Int(), Int(), Text(), Text(), Text());
    }
}

/// <summary>Columns and rows of a terminal, as <see cref="CastFrameType.TerminalResize"/> carries
/// them.</summary>
public sealed record TerminalSize(int Columns, int Rows)
{
    public byte[] Encode()
    {
        var bytes = new byte[4];
        BinaryPrimitives.WriteUInt16BigEndian(bytes, (ushort)Columns);
        BinaryPrimitives.WriteUInt16BigEndian(bytes.AsSpan(2), (ushort)Rows);
        return bytes;
    }

    public static TerminalSize Decode(ReadOnlySpan<byte> payload)
    {
        if (payload.Length != 4) throw new InvalidDataException("Invalid terminal size.");
        return Clamp(BinaryPrimitives.ReadUInt16BigEndian(payload), BinaryPrimitives.ReadUInt16BigEndian(payload[2..]));
    }

    public static TerminalSize Clamp(int columns, int rows) =>
        new(Math.Clamp(columns, 10, 500), Math.Clamp(rows, 4, 300));
}
