using System.Text;

namespace Mesh.Core;

/// <summary>
/// Follows a terminal's output just closely enough to know what a screen that joins late would be
/// missing: which private modes are on (alternate screen, bracketed paste, mouse, ...) and the
/// title the program set. Everything else in the stream repaints itself.
/// </summary>
public sealed class TerminalModes
{
    private enum State { Text, Escape, Csi, Osc, OscEscape }

    private readonly SortedDictionary<int, bool> _modes = new();
    private readonly StringBuilder _parameters = new();
    private readonly List<byte> _osc = new();
    private State _state;

    public string Title { get; private set; } = "";

    public void Feed(ReadOnlySpan<byte> bytes)
    {
        foreach (var b in bytes) Feed(b);
    }

    private void Feed(byte b)
    {
        switch (_state)
        {
            case State.Text:
                if (b == 0x1B) _state = State.Escape;
                break;
            case State.Escape:
                _parameters.Clear();
                _osc.Clear();
                if (b == 'c') _modes.Clear(); // full reset
                _state = b switch { (byte)'[' => State.Csi, (byte)']' => State.Osc, 0x1B => State.Escape, _ => State.Text };
                break;
            case State.Csi:
                if (b is >= 0x40 and <= 0x7E)
                {
                    if (b is (byte)'h' or (byte)'l') Set(_parameters.ToString(), b == 'h');
                    _state = State.Text;
                }
                else if (b == 0x1B) _state = State.Escape;
                else if (_parameters.Length < 64) _parameters.Append((char)b);
                break;
            case State.Osc:
                if (b == 0x07) EndOsc();
                else if (b == 0x1B) _state = State.OscEscape;
                else if (_osc.Count < 1024) _osc.Add(b);
                break;
            case State.OscEscape:
                EndOsc();
                if (b != '\\') { _state = State.Escape; Feed(b); }
                break;
        }
    }

    private void Set(string parameters, bool on)
    {
        if (!parameters.StartsWith('?')) return;
        foreach (var part in parameters[1..].Split(';'))
            if (int.TryParse(part, out var mode) && mode is > 0 and < 10000 && _modes.Count < 64) _modes[mode] = on;
    }

    private void EndOsc()
    {
        _state = State.Text;
        var text = Encoding.UTF8.GetString(_osc.ToArray());
        if (text.StartsWith("0;", StringComparison.Ordinal) || text.StartsWith("2;", StringComparison.Ordinal))
        {
            var title = new string(text[2..].Where(c => !char.IsControl(c)).ToArray()).Trim();
            Title = title.Length > 120 ? title[..120] : title;
        }
    }

    /// <summary>The sequences that bring a freshly reset terminal into the same modes.</summary>
    public byte[] Replay()
    {
        var text = new StringBuilder();
        foreach (var (mode, on) in _modes) text.Append("\u001b[?").Append(mode).Append(on ? 'h' : 'l');
        return Encoding.ASCII.GetBytes(text.ToString());
    }
}
