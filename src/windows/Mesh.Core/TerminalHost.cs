using System.Runtime.Versioning;
using System.Text;
using Microsoft.Win32;

namespace Mesh.Core;

/// <summary>A shell this PC can start: what to call it and what to run.</summary>
public sealed record TerminalProfile(string Id, string Name, string CommandLine);

/// <summary>
/// One running terminal. It belongs to this PC, not to the link: the program keeps running and its
/// recent output is kept while nobody is watching, and a phone that comes back is shown the screen
/// as it is by then.
/// </summary>
public sealed class TerminalSession : IDisposable
{
    /// <summary>How much output is kept for a screen that joins late.</summary>
    internal const int MaxScrollbackBytes = 512 * 1024;

    /// <summary>How far a slow link may fall behind before it skips to the present.</summary>
    internal const int MaxPendingBytes = 1024 * 1024;

    private static readonly byte[] Reset = Encoding.ASCII.GetBytes("\u001bc");

    private readonly ITerminalProcess _process;
    private readonly object _gate = new();
    private readonly LinkedList<byte[]> _scrollback = new();
    // The modes that were on where the kept output begins, and the ones that are on now.
    private readonly TerminalModes _modesAtStart = new();
    private readonly TerminalModes _modesNow = new();
    private int _scrollbackBytes;
    private bool _trimmed;
    private TerminalSize _size;
    private Viewer? _viewer;
    private bool _ended;
    private int _exitCode;

    public string Id { get; } = Guid.NewGuid().ToString("N")[..12];
    public TerminalProfile Profile { get; }
    public DateTimeOffset StartedAt { get; } = DateTimeOffset.UtcNow;

    /// <summary>The title the program set, or the shell's name.</summary>
    public string Title
    {
        get { lock (_gate) return _modesNow.Title.Length > 0 ? _modesNow.Title : Profile.Name; }
    }

    /// <summary>Raised once, when the program ends.</summary>
    public event Action<TerminalSession>? Ended;

    private sealed class Viewer
    {
        public readonly Queue<byte[]> Pending = new();
        public int Bytes;
        public readonly SemaphoreSlim Ready = new(0);
        public bool Replaced;
    }

    public TerminalSession(TerminalProfile profile, ITerminalProcess process, TerminalSize size)
    {
        Profile = profile;
        _process = process;
        _size = size;
        new Thread(ReadOutput) { IsBackground = true, Name = "Terminal output" }.Start();
    }

    private void ReadOutput()
    {
        var buffer = new byte[16 * 1024];
        try
        {
            int read;
            while ((read = _process.Output.Read(buffer, 0, buffer.Length)) > 0) OnOutput(buffer.AsSpan(0, read).ToArray());
        }
        catch (Exception ex) when (ex is IOException or ObjectDisposedException)
        {
            // The program is gone and the pipe with it.
        }
        _ = EndAsync();
    }

    private async Task EndAsync()
    {
        int code;
        try { code = await _process.Exited.WaitAsync(TimeSpan.FromSeconds(5)); }
        catch (TimeoutException) { code = -1; }
        lock (_gate)
        {
            if (_ended) return;
            _ended = true;
            _exitCode = code;
            _viewer?.Ready.Release();
        }
        Ended?.Invoke(this);
    }

    internal void OnOutput(byte[] chunk)
    {
        lock (_gate)
        {
            _modesNow.Feed(chunk);
            _scrollback.AddLast(chunk);
            _scrollbackBytes += chunk.Length;
            while (_scrollbackBytes > MaxScrollbackBytes && _scrollback.Count > 1) TrimFirst();

            if (_viewer is not { } viewer) return;
            viewer.Pending.Enqueue(chunk);
            viewer.Bytes += chunk.Length;
            if (viewer.Bytes > MaxPendingBytes)
            {
                viewer.Pending.Clear();
                viewer.Bytes = 0;
                foreach (var part in Snapshot()) { viewer.Pending.Enqueue(part); viewer.Bytes += part.Length; }
            }
            viewer.Ready.Release();
        }
    }

    private void TrimFirst()
    {
        var first = _scrollback.First!.Value;
        _scrollback.RemoveFirst();
        _scrollbackBytes -= first.Length;
        _modesAtStart.Feed(first);
        _trimmed = true;
        // Begin on a line, so the kept part never starts inside a character or a sequence.
        var next = _scrollback.First.Value;
        var line = Array.IndexOf(next, (byte)'\n');
        if (line < 0 || line == next.Length - 1) return;
        _modesAtStart.Feed(next.AsSpan(0, line + 1));
        _scrollback.First.Value = next[(line + 1)..];
        _scrollbackBytes -= line + 1;
    }

    private IEnumerable<byte[]> Snapshot()
    {
        yield return Reset;
        if (_trimmed) yield return _modesAtStart.Replay();
        foreach (var chunk in _scrollback) yield return chunk;
    }

    public void Write(byte[] input)
    {
        try
        {
            _process.Input.Write(input, 0, input.Length);
            _process.Input.Flush();
        }
        catch (Exception ex) when (ex is IOException or ObjectDisposedException)
        {
            // Typing into a program that just ended.
        }
    }

    public void Resize(TerminalSize size)
    {
        lock (_gate)
        {
            if (_ended || size == _size) return;
            _size = size;
        }
        _process.Resize(size);
    }

    /// <summary>
    /// Shows this terminal on <paramref name="channel"/> until the link drops, the program ends or
    /// another screen takes over, and takes the channel's input. Owns the channel.
    /// </summary>
    public async Task ServeAsync(CastChannel channel, CancellationToken ct = default)
    {
        var viewer = new Viewer();
        lock (_gate)
        {
            if (_viewer is { } previous)
            {
                previous.Replaced = true;
                previous.Ready.Release();
            }
            foreach (var part in Snapshot()) { viewer.Pending.Enqueue(part); viewer.Bytes += part.Length; }
            _viewer = viewer;
            viewer.Ready.Release();
        }
        using var lifetime = CancellationTokenSource.CreateLinkedTokenSource(ct);
        using (channel)
        {
            var reading = ReadInputAsync(channel, lifetime);
            try
            {
                while (!lifetime.IsCancellationRequested)
                {
                    await viewer.Ready.WaitAsync(lifetime.Token);
                    while (true)
                    {
                        byte[]? chunk;
                        lock (_gate)
                        {
                            chunk = viewer.Pending.Count > 0 ? viewer.Pending.Dequeue() : null;
                            viewer.Bytes -= chunk?.Length ?? 0;
                            if (viewer.Replaced) return;
                        }
                        if (chunk == null) break;
                        if (chunk.Length > 0) await channel.WriteFrameAsync(new CastFrame(CastFrameType.TerminalData, 0, chunk));
                    }
                    bool ended;
                    int code;
                    lock (_gate) (ended, code) = (_ended, _exitCode);
                    if (!ended) continue;
                    var payload = new byte[4];
                    System.Buffers.Binary.BinaryPrimitives.WriteInt32BigEndian(payload, code);
                    await channel.WriteFrameAsync(new CastFrame(CastFrameType.TerminalExit, 0, payload));
                    return;
                }
            }
            catch (Exception ex) when (ex is IOException or OperationCanceledException or ObjectDisposedException)
            {
                // The link is gone; the terminal is not.
            }
            finally
            {
                lifetime.Cancel();
                lock (_gate) if (ReferenceEquals(_viewer, viewer)) _viewer = null;
            }
            _ = reading.ContinueWith(t => _ = t.Exception, TaskScheduler.Default);
        }
    }

    private async Task ReadInputAsync(CastChannel channel, CancellationTokenSource lifetime)
    {
        var first = true;
        try
        {
            while (!lifetime.IsCancellationRequested)
            {
                var frame = await channel.ReadFrameAsync();
                if (frame.Type == CastFrameType.TerminalData) Write(frame.Payload.ToArray());
                else if (frame.Type == CastFrameType.TerminalResize)
                {
                    var size = TerminalSize.Decode(frame.Payload.Span);
                    // A screen that just joined gets a fresh paint even when its size is the one
                    // the program already has: full-screen programs only redraw on a change.
                    if (first && size == CurrentSize) Resize(size with { Rows = size.Rows - 1 });
                    first = false;
                    Resize(size);
                }
            }
        }
        catch (Exception)
        {
            lifetime.Cancel();
        }
    }

    private TerminalSize CurrentSize { get { lock (_gate) return _size; } }

    public void Dispose() => _process.Dispose();
}

/// <summary>Every terminal running on this PC and every shell it could start.</summary>
public sealed class TerminalHost : IDisposable
{
    public const int MaxSessions = 24;

    private readonly Func<TerminalProfile, string, TerminalSize, ITerminalProcess> _start;
    private readonly List<TerminalSession> _sessions = new();
    private readonly object _gate = new();

    public IReadOnlyList<TerminalProfile> Profiles { get; }

    /// <summary>Raised when a terminal starts or ends, on any thread.</summary>
    public event Action? Changed;

    public TerminalHost() : this(OperatingSystem.IsWindows() ? FindProfiles() : Array.Empty<TerminalProfile>(),
        (profile, directory, size) => ConsoleProcess.Start(profile.CommandLine, directory, size)) { }

    public TerminalHost(IReadOnlyList<TerminalProfile> profiles,
        Func<TerminalProfile, string, TerminalSize, ITerminalProcess> start)
    {
        Profiles = profiles;
        _start = start;
    }

    public IReadOnlyList<TerminalSession> Sessions { get { lock (_gate) return _sessions.ToList(); } }

    public TerminalSession? Find(string id) => Sessions.FirstOrDefault(s => s.Id == id);

    public TerminalSession Start(string profileId, TerminalSize size, string directory = "")
    {
        var profile = Profiles.FirstOrDefault(p => p.Id == profileId) ?? Profiles.FirstOrDefault()
            ?? throw new InvalidOperationException("This PC has no shell to start.");
        if (Sessions.Count >= MaxSessions) throw new InvalidOperationException("Too many terminals are running.");
        var start = Directory.Exists(directory) ? directory
            : Environment.GetFolderPath(Environment.SpecialFolder.UserProfile);
        // The window the phone shows WSL in starts at home, the way opening it from the Start
        // menu does, unless a folder was asked for.
        var command = profile.Id.StartsWith("wsl:", StringComparison.Ordinal) && !Directory.Exists(directory)
            ? profile with { CommandLine = profile.CommandLine + " --cd ~" } : profile;
        var session = new TerminalSession(profile, _start(command, start, size), size);
        session.Ended += OnEnded;
        lock (_gate) _sessions.Add(session);
        Changed?.Invoke();
        return session;
    }

    public void Close(string id)
    {
        if (Find(id) is not { } session) return;
        session.Dispose();
        OnEnded(session);
    }

    private void OnEnded(TerminalSession session)
    {
        bool removed;
        lock (_gate) removed = _sessions.Remove(session);
        if (!removed) return;
        session.Dispose();
        Changed?.Invoke();
    }

    /// <summary>The shells installed on this PC, the likeliest first.</summary>
    [SupportedOSPlatform("windows")]
    public static IReadOnlyList<TerminalProfile> FindProfiles()
    {
        var profiles = new List<TerminalProfile>();
        var system = Environment.GetFolderPath(Environment.SpecialFolder.System);
        if (FindOnPath("pwsh.exe") is { } pwsh)
            profiles.Add(new TerminalProfile("pwsh", "PowerShell 7", $"\"{pwsh}\" -NoLogo"));
        var powershell = Path.Combine(system, "WindowsPowerShell", "v1.0", "powershell.exe");
        if (File.Exists(powershell))
            profiles.Add(new TerminalProfile("powershell", "PowerShell", $"\"{powershell}\" -NoLogo"));
        profiles.Add(new TerminalProfile("cmd", "Command Prompt", $"\"{Path.Combine(system, "cmd.exe")}\""));

        var wsl = Path.Combine(system, "wsl.exe");
        if (File.Exists(wsl))
        {
            try
            {
                using var distributions = Registry.CurrentUser.OpenSubKey(@"Software\Microsoft\Windows\CurrentVersion\Lxss");
                foreach (var key in distributions?.GetSubKeyNames() ?? Array.Empty<string>())
                {
                    using var distribution = distributions!.OpenSubKey(key);
                    var name = distribution?.GetValue("DistributionName") as string;
                    if (string.IsNullOrEmpty(name) || name.Contains('"') ||
                        name.StartsWith("docker-desktop", StringComparison.OrdinalIgnoreCase)) continue;
                    profiles.Add(new TerminalProfile($"wsl:{name}", name, $"\"{wsl}\" -d \"{name}\""));
                }
            }
            catch (Exception ex) when (ex is System.Security.SecurityException or UnauthorizedAccessException or IOException)
            {
                DebugLog.Write($"TerminalHost: WSL distributions not readable ({ex.Message})");
            }
        }

        var gitBash = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ProgramFiles), "Git", "bin", "bash.exe");
        if (File.Exists(gitBash)) profiles.Add(new TerminalProfile("gitbash", "Git Bash", $"\"{gitBash}\" --login -i"));
        return profiles;
    }

    private static string? FindOnPath(string file)
    {
        foreach (var directory in (Environment.GetEnvironmentVariable("PATH") ?? "").Split(Path.PathSeparator))
        {
            try
            {
                var path = Path.Combine(directory.Trim('"'), file);
                if (directory.Length > 0 && File.Exists(path)) return path;
            }
            catch (ArgumentException) { /* an unusable PATH entry */ }
        }
        return null;
    }

    public void Dispose()
    {
        foreach (var session in Sessions) session.Dispose();
    }
}
