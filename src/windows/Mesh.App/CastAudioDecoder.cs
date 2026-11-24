using System;
using System.Linq;
using System.Runtime.InteropServices;
using Mesh.Core;
using Vortice.MediaFoundation;

namespace Mesh.App;

/// <summary>Decodes Android's raw AAC frames to interleaved PCM16 with Windows' AAC MFT.</summary>
public sealed class CastAudioDecoder : IDisposable
{
    private IMFTransform? _decoder;
    private bool _started;
    private int _sampleRate;
    private int _channels;
    public event Action<byte[], int, int>? SamplesDecoded;

    public void Push(CastFrame frame)
    {
        if (frame.Type == CastFrameType.AudioConfig) { Configure(frame.Payload.Span); return; }
        if (frame.Type != CastFrameType.AudioData || _decoder == null) return;
        using var buffer = MediaFactory.MFCreateMemoryBuffer(frame.Payload.Length);
        buffer.Lock(out var pointer, out _, out _);
        try { Marshal.Copy(frame.Payload.ToArray(), 0, pointer, frame.Payload.Length); }
        finally { buffer.Unlock(); }
        buffer.CurrentLength = frame.Payload.Length;
        using var sample = MediaFactory.MFCreateSample();
        sample.AddBuffer(buffer);
        sample.SampleTime = frame.TimestampUs * 10;
        sample.SampleDuration = 1024L * 10_000_000 / _sampleRate;
        _decoder.ProcessInput(0, sample, 0);
        ReadSamples();
    }

    private void Configure(ReadOnlySpan<byte> configuration)
    {
        _decoder?.Dispose();
        _decoder = null;
        var format = AacConfiguration.Parse(configuration);
        _sampleRate = format.SampleRate;
        _channels = format.Channels;
        if (!_started) { MediaFactory.MFStartup(false).CheckError(); _started = true; }
        using var activates = MediaFactory.MFTEnumEx(TransformCategoryGuids.AudioDecoder, 0x41,
            new RegisterTypeInfo { GuidMajorType = MediaTypeGuids.Audio, GuidSubtype = AudioFormatGuids.Aac }, null);
        var activate = activates.FirstOrDefault() ?? throw new NotSupportedException("Windows has no AAC decoder.");
        var decoder = activate.ActivateObject<IMFTransform>();
        try
        {
            using var input = MediaFactory.MFCreateMediaType();
            input.Set(MediaTypeAttributeKeys.MajorType, MediaTypeGuids.Audio);
            input.Set(MediaTypeAttributeKeys.Subtype, AudioFormatGuids.Aac);
            input.Set(MediaTypeAttributeKeys.AudioSamplesPerSecond, _sampleRate);
            input.Set(MediaTypeAttributeKeys.AudioNumChannels, _channels);
            input.Set(MediaTypeAttributeKeys.AudioBitsPerSample, 16);
            input.Set(MediaTypeAttributeKeys.AacPayloadType, 0);
            // HEAACWAVEINFO after WAVEFORMATEX: raw payload, unspecified profile, then ASC.
            var userData = new byte[12 + configuration.Length];
            userData[2] = 0xfe;
            configuration.CopyTo(userData.AsSpan(12));
            input.SetBlob(MediaTypeAttributeKeys.UserData, userData);
            decoder.SetInputType(0, input, 0);
            SelectOutputType(decoder);
            decoder.ProcessMessage(TMessageType.MessageNotifyBeginStreaming, UIntPtr.Zero);
            decoder.ProcessMessage(TMessageType.MessageNotifyStartOfStream, UIntPtr.Zero);
            _decoder = decoder;
            DebugLog.Write($"CastAudio: PCM16 {_sampleRate}Hz, {_channels} channels");
        }
        catch { decoder.Dispose(); throw; }
    }

    private void SelectOutputType(IMFTransform decoder)
    {
        for (int i = 0; ; i++)
        {
            using var type = decoder.GetOutputAvailableType(0, i);
            if (type.GetGUID(MediaTypeAttributeKeys.Subtype) != AudioFormatGuids.Pcm) continue;
            decoder.SetOutputType(0, type, 0);
            _sampleRate = checked((int)type.GetUInt32(MediaTypeAttributeKeys.AudioSamplesPerSecond));
            _channels = checked((int)type.GetUInt32(MediaTypeAttributeKeys.AudioNumChannels));
            return;
        }
    }

    private void ReadSamples()
    {
        var decoder = _decoder!;
        while (true)
        {
            var info = decoder.GetOutputStreamInfo(0);
            using var buffer = MediaFactory.MFCreateMemoryBuffer(Math.Max(info.Size, 8192));
            using var sample = MediaFactory.MFCreateSample();
            sample.AddBuffer(buffer);
            var output = new OutputDataBuffer { Sample = sample };
            try
            {
                var result = decoder.ProcessOutput(ProcessOutputFlags.None, 1, ref output, out _);
                if (result.Code == unchecked((int)0xC00D6D72)) return;
                if (result.Code == unchecked((int)0xC00D6D61)) { SelectOutputType(decoder); continue; }
                result.CheckError();
                using var pcm = output.Sample!.ConvertToContiguousBuffer();
                pcm.Lock(out var pointer, out _, out var length);
                var bytes = new byte[length];
                try { Marshal.Copy(pointer, bytes, 0, length); }
                finally { pcm.Unlock(); }
                if (length > 0) SamplesDecoded?.Invoke(bytes, _sampleRate, _channels);
            }
            finally
            {
                output.Events?.Dispose();
                if (output.Sample != null && output.Sample.NativePointer != sample.NativePointer) output.Sample.Dispose();
            }
        }
    }

    public void Dispose()
    {
        _decoder?.Dispose();
        _decoder = null;
        if (_started) { MediaFactory.MFShutdown(); _started = false; }
    }
}
