using System.ComponentModel;
using System.Runtime.InteropServices;
using System.Text;
using Microsoft.Win32.SafeHandles;

namespace Mesh.Core;

/// <summary>A program running in a terminal: bytes in, bytes out, a size and an end.</summary>
public interface ITerminalProcess : IDisposable
{
    Stream Input { get; }
    Stream Output { get; }
    void Resize(TerminalSize size);
    /// <summary>Completes with the exit code once the program is gone.</summary>
    Task<int> Exited { get; }
}

/// <summary>A console program on a Windows pseudo console (ConPTY), the same thing Windows
/// Terminal runs programs on. Needs Windows 10 1809 or later.</summary>
public sealed class ConsoleProcess : ITerminalProcess
{
    private readonly object _gate = new();
    private readonly TaskCompletionSource<int> _exited = new(TaskCreationOptions.RunContinuationsAsynchronously);
    private IntPtr _console;
    private IntPtr _process;
    private IntPtr _job;
    private bool _disposed;

    public Stream Input { get; }
    public Stream Output { get; }
    public Task<int> Exited => _exited.Task;

    private ConsoleProcess(IntPtr console, IntPtr process, IntPtr job, SafeFileHandle input, SafeFileHandle output)
    {
        _console = console;
        _process = process;
        _job = job;
        Input = new FileStream(input, FileAccess.Write, 1, isAsync: false);
        Output = new FileStream(output, FileAccess.Read, 1, isAsync: false);
        new Thread(WaitForExit) { IsBackground = true, Name = "Terminal wait" }.Start();
    }

    /// <summary>Starts <paramref name="commandLine"/> in <paramref name="directory"/>.</summary>
    public static ConsoleProcess Start(string commandLine, string directory, TerminalSize size)
    {
        if (!OperatingSystem.IsWindowsVersionAtLeast(10, 0, 17763))
            throw new PlatformNotSupportedException("Terminals need Windows 10 version 1809 or later.");

        SafeFileHandle? inputRead = null, inputWrite = null, outputRead = null, outputWrite = null;
        var console = IntPtr.Zero;
        var attributes = IntPtr.Zero;
        try
        {
            Check(CreatePipe(out inputRead, out inputWrite, IntPtr.Zero, 0));
            Check(CreatePipe(out outputRead, out outputWrite, IntPtr.Zero, 0));
            var result = CreatePseudoConsole(new Coord(size), inputRead, outputWrite, 0, out console);
            if (result != 0) throw new Win32Exception(result);

            var length = IntPtr.Zero;
            InitializeProcThreadAttributeList(IntPtr.Zero, 1, 0, ref length);
            attributes = Marshal.AllocHGlobal(length);
            Check(InitializeProcThreadAttributeList(attributes, 1, 0, ref length));
            Check(UpdateProcThreadAttribute(attributes, 0, PseudoConsoleAttribute, console, (IntPtr)IntPtr.Size,
                IntPtr.Zero, IntPtr.Zero));

            var startup = new StartupInfoEx { AttributeList = attributes };
            startup.Info.Size = Marshal.SizeOf<StartupInfoEx>();
            // No standard handles at all, or the program would inherit this process's own when
            // those are redirected and write past the pseudo console.
            startup.Info.Flags = StartfUseStdHandles;
            Check(CreateProcess(null, new StringBuilder(commandLine), IntPtr.Zero, IntPtr.Zero, false,
                ExtendedStartupInfoPresent | CreateSuspended, IntPtr.Zero, directory, ref startup, out var info));

            // Everything the program starts goes with it: a closed terminal must not leave a
            // background server holding its port.
            var job = CreateJobObject(IntPtr.Zero, null);
            if (job != IntPtr.Zero)
            {
                var limits = new JobLimits { LimitFlags = JobKillOnClose };
                SetInformationJobObject(job, JobExtendedLimits, ref limits, Marshal.SizeOf<JobLimits>());
                AssignProcessToJobObject(job, info.Process);
            }
            ResumeThread(info.Thread);
            CloseHandle(info.Thread);

            var process = new ConsoleProcess(console, info.Process, job, inputWrite, outputRead);
            console = IntPtr.Zero;
            inputWrite = outputRead = null;
            return process;
        }
        finally
        {
            // The pseudo console holds its own copies of these two.
            inputRead?.Dispose();
            outputWrite?.Dispose();
            inputWrite?.Dispose();
            outputRead?.Dispose();
            if (attributes != IntPtr.Zero)
            {
                DeleteProcThreadAttributeList(attributes);
                Marshal.FreeHGlobal(attributes);
            }
            if (console != IntPtr.Zero) ClosePseudoConsole(console);
        }
    }

    public void Resize(TerminalSize size)
    {
        lock (_gate)
            if (_console != IntPtr.Zero) ResizePseudoConsole(_console, new Coord(size));
    }

    private void WaitForExit()
    {
        WaitForSingleObject(_process, Infinite);
        GetExitCodeProcess(_process, out var code);
        // Closing the console flushes what is left of the output and ends the reader.
        CloseConsole();
        _exited.TrySetResult(code);
        lock (_gate)
        {
            CloseHandle(_process);
            _process = IntPtr.Zero;
        }
    }

    private void CloseConsole()
    {
        IntPtr console;
        lock (_gate)
        {
            console = _console;
            _console = IntPtr.Zero;
        }
        if (console != IntPtr.Zero) ClosePseudoConsole(console);
    }

    public void Dispose()
    {
        lock (_gate)
        {
            if (_disposed) return;
            _disposed = true;
            if (_process != IntPtr.Zero) TerminateProcess(_process, 1);
            if (_job != IntPtr.Zero) CloseHandle(_job);
            _job = IntPtr.Zero;
        }
        // Not on this thread: before Windows 11 24H2 closing waits for the output to be read.
        _ = Task.Run(() =>
        {
            CloseConsole();
            try { Input.Dispose(); } catch (IOException) { /* already broken */ }
        });
    }

    private static void Check(bool ok)
    {
        if (!ok) throw new Win32Exception();
    }

    private const uint ExtendedStartupInfoPresent = 0x00080000;
    private const uint CreateSuspended = 0x00000004;
    private const int StartfUseStdHandles = 0x00000100;
    private const uint Infinite = 0xFFFFFFFF;
    private const uint JobKillOnClose = 0x2000;
    private const int JobExtendedLimits = 9;
    private static readonly IntPtr PseudoConsoleAttribute = 0x00020016;

    [StructLayout(LayoutKind.Sequential)]
    private struct Coord(TerminalSize size)
    {
        public short X = (short)size.Columns;
        public short Y = (short)size.Rows;
    }

    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    private struct StartupInfo
    {
        public int Size;
        public string? Reserved, Desktop, Title;
        public int X, Y, XSize, YSize, XCountChars, YCountChars, FillAttribute, Flags;
        public short ShowWindow, Reserved2Size;
        public IntPtr Reserved2, StdInput, StdOutput, StdError;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct StartupInfoEx
    {
        public StartupInfo Info;
        public IntPtr AttributeList;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct ProcessInformation
    {
        public IntPtr Process, Thread;
        public int ProcessId, ThreadId;
    }

    /// <summary>JOBOBJECT_EXTENDED_LIMIT_INFORMATION.</summary>
    [StructLayout(LayoutKind.Sequential)]
    private struct JobLimits
    {
        public long PerProcessUserTimeLimit, PerJobUserTimeLimit;
        public uint LimitFlags;
        public UIntPtr MinimumWorkingSetSize, MaximumWorkingSetSize;
        public uint ActiveProcessLimit;
        public UIntPtr Affinity;
        public uint PriorityClass, SchedulingClass;
        public ulong ReadOperations, WriteOperations, OtherOperations, ReadBytes, WriteBytes, OtherBytes;
        public UIntPtr ProcessMemoryLimit, JobMemoryLimit, PeakProcessMemoryUsed, PeakJobMemoryUsed;
    }

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool CreatePipe(out SafeFileHandle read, out SafeFileHandle write, IntPtr attributes, int size);
    [DllImport("kernel32.dll")]
    private static extern int CreatePseudoConsole(Coord size, SafeFileHandle input, SafeFileHandle output, uint flags, out IntPtr console);
    [DllImport("kernel32.dll")]
    private static extern int ResizePseudoConsole(IntPtr console, Coord size);
    [DllImport("kernel32.dll")]
    private static extern void ClosePseudoConsole(IntPtr console);
    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool InitializeProcThreadAttributeList(IntPtr list, int count, int flags, ref IntPtr size);
    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool UpdateProcThreadAttribute(IntPtr list, uint flags, IntPtr attribute, IntPtr value, IntPtr size, IntPtr previous, IntPtr returned);
    [DllImport("kernel32.dll")]
    private static extern void DeleteProcThreadAttributeList(IntPtr list);
    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true, EntryPoint = "CreateProcessW")]
    private static extern bool CreateProcess(string? application, StringBuilder commandLine, IntPtr processAttributes,
        IntPtr threadAttributes, bool inheritHandles, uint flags, IntPtr environment, string? directory,
        ref StartupInfoEx startup, out ProcessInformation information);
    [DllImport("kernel32.dll")]
    private static extern uint ResumeThread(IntPtr thread);
    [DllImport("kernel32.dll", CharSet = CharSet.Unicode)]
    private static extern IntPtr CreateJobObject(IntPtr attributes, string? name);
    [DllImport("kernel32.dll")]
    private static extern bool SetInformationJobObject(IntPtr job, int kind, ref JobLimits limits, int size);
    [DllImport("kernel32.dll")]
    private static extern bool AssignProcessToJobObject(IntPtr job, IntPtr process);
    [DllImport("kernel32.dll")]
    private static extern uint WaitForSingleObject(IntPtr handle, uint milliseconds);
    [DllImport("kernel32.dll")]
    private static extern bool GetExitCodeProcess(IntPtr process, out int code);
    [DllImport("kernel32.dll")]
    private static extern bool TerminateProcess(IntPtr process, uint code);
    [DllImport("kernel32.dll")]
    private static extern bool CloseHandle(IntPtr handle);
}
