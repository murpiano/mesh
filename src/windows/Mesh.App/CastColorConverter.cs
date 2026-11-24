using System;
using System.Buffers;
using System.Runtime.InteropServices;
using Mesh.Core;
using Vortice.MediaFoundation;

namespace Mesh.App;

/// <summary>Windows' native NV12-to-BGRA conversion, with reusable output storage.</summary>
internal sealed class CastColorConverter : IDisposable
{
    private IMFTransform? _transform;
    private IMFSample? _outputSample;
    public int Width { get; }
    public int Height { get; }

    public CastColorConverter(IMFMediaType source, int width, int height)
    {
        Width = width;
        Height = height;
        try
        {
            var classId = new Guid("88753b26-5b24-49bd-b2e7-0c445c78c982");
            var interfaceId = typeof(IMFTransform).GUID;
            Marshal.ThrowExceptionForHR(CoCreateInstance(ref classId, IntPtr.Zero, 1, ref interfaceId, out var pointer));
            _transform = new IMFTransform(pointer);
            using (var attributes = _transform.Attributes)
            {
                attributes.Set(MediaAttributeKeys.XvpDisableFrcGuid, 1);
                attributes.Set(SinkWriterAttributeKeys.LowLatency, 1);
            }

            using var input = MediaFactory.MFCreateMediaType();
            source.CopyAllItems(input);
            input.Set(MediaTypeAttributeKeys.InterlaceMode, (int)VideoInterlaceMode.Progressive);
            input.Set(MediaTypeAttributeKeys.FrameRate, ((ulong)60 << 32) | 1);
            input.Set(MediaTypeAttributeKeys.PixelAspectRatio, ((ulong)1 << 32) | 1);
            _transform.SetInputType(0, input, 0);

            using var output = MediaFactory.MFCreateMediaType();
            output.Set(MediaTypeAttributeKeys.MajorType, MediaTypeGuids.Video);
            output.Set(MediaTypeAttributeKeys.Subtype, VideoFormatGuids.Argb32);
            output.Set(MediaTypeAttributeKeys.FrameSize, ((ulong)width << 32) | (uint)height);
            output.Set(MediaTypeAttributeKeys.InterlaceMode, (int)VideoInterlaceMode.Progressive);
            output.Set(MediaTypeAttributeKeys.FrameRate, ((ulong)60 << 32) | 1);
            output.Set(MediaTypeAttributeKeys.PixelAspectRatio, ((ulong)1 << 32) | 1);
            output.Set(MediaTypeAttributeKeys.DefaultStride, width * 4);
            _transform.SetOutputType(0, output, 0);

            var info = _transform.GetOutputStreamInfo(0);
            if ((info.Flags & (int)OutputStreamInfoFlags.OutputStreamProvidesSamples) == 0)
            {
                var size = Math.Max(info.Size, checked(width * height * 4));
                using var buffer = info.Alignment > 0
                    ? MediaFactory.MFCreateAlignedMemoryBuffer(size, info.Alignment - 1)
                    : MediaFactory.MFCreateMemoryBuffer(size);
                _outputSample = MediaFactory.MFCreateSample();
                _outputSample.AddBuffer(buffer);
            }
            _transform.ProcessMessage(TMessageType.MessageNotifyBeginStreaming, UIntPtr.Zero);
            _transform.ProcessMessage(TMessageType.MessageNotifyStartOfStream, UIntPtr.Zero);
        }
        catch { Dispose(); throw; }
    }

    public CastPicture? Convert(IMFSample input)
    {
        var transform = _transform ?? throw new ObjectDisposedException(nameof(CastColorConverter));
        CastPicture? picture = null;
        try
        {
            transform.ProcessInput(0, input, 0);
            // Drain fully before submitting another input. Reading only one output can leave
            // this MFT in MF_E_NOTACCEPTING, even when no frame-rate conversion was requested.
            while (true)
            {
                var output = new OutputDataBuffer { Sample = _outputSample };
                try
                {
                    var result = transform.ProcessOutput(ProcessOutputFlags.None, 1, ref output, out _);
                    if (result.Code == unchecked((int)0xC00D6D72)) return picture; // NEED_MORE_INPUT
                    result.CheckError();
                    var sample = output.Sample ?? throw new InvalidOperationException("The video processor returned no picture.");
                    using var buffer = sample.ConvertToContiguousBuffer();
                    buffer.Lock(out var pixels, out _, out var length);
                    try
                    {
                        var size = checked(Width * Height * 4);
                        if (length < size) throw new InvalidOperationException("The video processor returned an incomplete picture.");
                        var bytes = ArrayPool<byte>.Shared.Rent(size);
                        try { Marshal.Copy(pixels, bytes, 0, size); }
                        catch { ArrayPool<byte>.Shared.Return(bytes); throw; }
                        // MF's RGB system-memory output is bottom-up; WriteableBitmap is top-down.
                        BgraRows.FlipVertical(bytes.AsSpan(0, size), Width * 4, Height);
                        picture?.Dispose();
                        picture = new CastPicture(bytes, Width, Height, pooled: true);
                    }
                    finally { buffer.Unlock(); }
                }
                finally
                {
                    output.Events?.Dispose();
                    if (output.Sample != null && output.Sample.NativePointer != _outputSample?.NativePointer)
                        output.Sample.Dispose();
                }
            }
        }
        catch { picture?.Dispose(); throw; }
    }

    public void Dispose()
    {
        _outputSample?.Dispose();
        _outputSample = null;
        _transform?.Dispose();
        _transform = null;
    }

    [DllImport("ole32.dll", ExactSpelling = true)]
    private static extern int CoCreateInstance(ref Guid classId, IntPtr outer, uint context,
        ref Guid interfaceId, out IntPtr instance);
}
