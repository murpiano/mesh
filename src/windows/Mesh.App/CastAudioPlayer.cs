using System;
using System.Runtime.InteropServices;
using System.Threading;

namespace Mesh.App;

/// <summary>Bounded PCM playback through the Windows default audio output device.</summary>
public sealed class CastAudioPlayer : IDisposable
{
    private const int BufferSize = 16384;
    private readonly Slot[] _slots = new Slot[6];
    private readonly WaveCallback _callback;
    private IntPtr _device;
    private long _playedBuffers;
    public long PlayedBuffers => Interlocked.Read(ref _playedBuffers);
    public int SampleRate { get; }
    public int Channels { get; }

    private sealed class Slot
    {
        public IntPtr Header;
        public IntPtr Data;
        public int InUse;
        public bool Prepared;
    }

    public CastAudioPlayer(int sampleRate, int channels)
    {
        SampleRate = sampleRate;
        Channels = channels;
        _callback = OnWaveMessage;
        var format = new WaveFormat { Tag = 1, Channels = (ushort)channels, Rate = (uint)sampleRate,
            BytesPerSecond = (uint)(sampleRate * channels * 2), Alignment = (ushort)(channels * 2), Bits = 16 };
        Check(waveOutOpen(out _device, uint.MaxValue, ref format, _callback, IntPtr.Zero, 0x30000));
        try
        {
            for (int i = 0; i < _slots.Length; i++)
            {
                var slot = _slots[i] = new Slot();
                slot.Data = Marshal.AllocHGlobal(BufferSize);
                slot.Header = Marshal.AllocHGlobal(Marshal.SizeOf<WaveHeader>());
                Marshal.StructureToPtr(new WaveHeader { Data = slot.Data, Length = BufferSize }, slot.Header, false);
                Check(waveOutPrepareHeader(_device, slot.Header, Marshal.SizeOf<WaveHeader>()));
                slot.Prepared = true;
            }
        }
        catch { Dispose(); throw; }
    }

    public void Play(byte[] pcm)
    {
        if (_device == IntPtr.Zero) return;
        if (pcm.Length > BufferSize) throw new ArgumentException("The PCM block is too large.", nameof(pcm));
        foreach (var slot in _slots)
        {
            if (Interlocked.CompareExchange(ref slot.InUse, 1, 0) != 0) continue;
            Marshal.Copy(pcm, 0, slot.Data, pcm.Length);
            var header = Marshal.PtrToStructure<WaveHeader>(slot.Header);
            header.Length = (uint)pcm.Length;
            header.Flags &= ~1u; // clear WHDR_DONE, retain WHDR_PREPARED
            Marshal.StructureToPtr(header, slot.Header, false);
            var result = waveOutWrite(_device, slot.Header, Marshal.SizeOf<WaveHeader>());
            if (result != 0) { Interlocked.Exchange(ref slot.InUse, 0); Check(result); }
            return;
        }
        // Drop excess audio rather than allowing an unbounded playback delay.
    }

    private void OnWaveMessage(IntPtr device, uint message, IntPtr instance, IntPtr header, IntPtr parameter)
    {
        if (message != 0x3bd) return; // WOM_DONE
        foreach (var slot in _slots)
            if (slot != null && slot.Header == header)
            {
                Interlocked.Increment(ref _playedBuffers);
                Interlocked.Exchange(ref slot.InUse, 0);
                return;
            }
    }

    public void Dispose()
    {
        if (_device == IntPtr.Zero) return;
        waveOutReset(_device);
        foreach (var slot in _slots)
        {
            if (slot == null) continue;
            if (slot.Prepared) waveOutUnprepareHeader(_device, slot.Header, Marshal.SizeOf<WaveHeader>());
            if (slot.Header != IntPtr.Zero) Marshal.FreeHGlobal(slot.Header);
            if (slot.Data != IntPtr.Zero) Marshal.FreeHGlobal(slot.Data);
        }
        waveOutClose(_device);
        _device = IntPtr.Zero;
        GC.KeepAlive(_callback);
    }

    private static void Check(uint result)
    {
        if (result != 0) throw new InvalidOperationException($"Windows audio output failed (MMRESULT {result}).");
    }

    [StructLayout(LayoutKind.Sequential, Pack = 2)]
    private struct WaveFormat
    {
        public ushort Tag, Channels;
        public uint Rate, BytesPerSecond;
        public ushort Alignment, Bits, ExtraSize;
    }
    [StructLayout(LayoutKind.Sequential)]
    private struct WaveHeader
    {
        public IntPtr Data;
        public uint Length, Recorded;
        public UIntPtr User;
        public uint Flags, Loops;
        public IntPtr Next;
        public UIntPtr Reserved;
    }
    private delegate void WaveCallback(IntPtr device, uint message, IntPtr instance, IntPtr header, IntPtr parameter);
    [DllImport("winmm.dll")] private static extern uint waveOutOpen(out IntPtr device, uint id, ref WaveFormat format, WaveCallback callback, IntPtr instance, uint flags);
    [DllImport("winmm.dll")] private static extern uint waveOutPrepareHeader(IntPtr device, IntPtr header, int size);
    [DllImport("winmm.dll")] private static extern uint waveOutUnprepareHeader(IntPtr device, IntPtr header, int size);
    [DllImport("winmm.dll")] private static extern uint waveOutWrite(IntPtr device, IntPtr header, int size);
    [DllImport("winmm.dll")] private static extern uint waveOutReset(IntPtr device);
    [DllImport("winmm.dll")] private static extern uint waveOutClose(IntPtr device);
}
