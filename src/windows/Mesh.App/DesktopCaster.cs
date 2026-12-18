using System;
using System.Buffers.Binary;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.Drawing.Imaging;
using System.IO;
using System.Linq;
using System.Threading;
using System.Threading.Channels;
using System.Threading.Tasks;
using Mesh.Core;
using NAudio.Wave;
using Forms = System.Windows.Forms;

namespace Mesh.App;

/// <summary>Captures the selected display as independent JPEG frames.</summary>
internal static class DesktopCaster
{
    public const string AllDisplaysId = "mesh:all-displays";

    public static async Task RunAsync(CastChannel channel, Func<CastSettings?> settings,
        Action<string> audioFailed, CancellationToken token)
    {
        var codec = ImageCodecInfo.GetImageEncoders().First(c => c.MimeType == "image/jpeg");
        using var parameters = new EncoderParameters(1);
        using var lifetime = CancellationTokenSource.CreateLinkedTokenSource(token);
        using var writeGate = new SemaphoreSlim(1, 1);
        var audioTask = PumpAudioAsync(channel, settings, audioFailed, writeGate, lifetime.Token);
        try
        {
            while (!token.IsCancellationRequested)
            {
                var current = settings();
                if (current == null) return;
                var quality = Math.Clamp(current.Quality, 0, 100);
                var bounds = current.Placement.MonitorId == AllDisplaysId
                    ? Forms.SystemInformation.VirtualScreen
                    : (Forms.Screen.AllScreens.FirstOrDefault(s => s.DeviceName == current.Placement.MonitorId)
                        ?? Forms.Screen.PrimaryScreen ?? throw new IOException("No display is available.")).Bounds;
                var scale = Math.Min(1, Math.Min((640.0 + quality * 16) / bounds.Width,
                    (360.0 + quality * 9) / bounds.Height));
                var width = Math.Max(1, (int)Math.Round(bounds.Width * scale));
                var height = Math.Max(1, (int)Math.Round(bounds.Height * scale));
                using var full = new Bitmap(bounds.Width, bounds.Height);
                using (var graphics = Graphics.FromImage(full))
                    graphics.CopyFromScreen(bounds.Left, bounds.Top, 0, 0, bounds.Size);
                using var image = new Bitmap(width, height);
                using (var graphics = Graphics.FromImage(image))
                {
                    graphics.InterpolationMode = InterpolationMode.HighQualityBilinear;
                    graphics.DrawImage(full, 0, 0, width, height);
                }
                using var bytes = new MemoryStream();
                parameters.Param[0]?.Dispose();
                parameters.Param[0] = new EncoderParameter(System.Drawing.Imaging.Encoder.Quality, 40L + quality / 2);
                image.Save(bytes, codec, parameters);
                await WriteAsync(channel, writeGate, new CastFrame(CastFrameType.VideoJpeg,
                    DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() * 1000, bytes.ToArray()), token);
                await Task.Delay(100 + quality * 2, token);
            }
        }
        finally
        {
            lifetime.Cancel();
            try { await audioTask; } catch (OperationCanceledException) { }
        }
    }

    private static async Task WriteAsync(CastChannel channel, SemaphoreSlim gate, CastFrame frame, CancellationToken token)
    {
        await gate.WaitAsync(token);
        try { await channel.WriteFrameAsync(frame); }
        finally { gate.Release(); }
    }

    private static async Task PumpAudioAsync(CastChannel channel, Func<CastSettings?> settings,
        Action<string> failed, SemaphoreSlim gate, CancellationToken token)
    {
        while (!token.IsCancellationRequested)
        {
            if (settings()?.Audio != true) { await Task.Delay(100, token); continue; }
            try
            {
                using var capture = new WasapiLoopbackCapture();
                var format = capture.WaveFormat;
                var queue = Channel.CreateBounded<byte[]>(new BoundedChannelOptions(12)
                { SingleReader = true, SingleWriter = true, FullMode = BoundedChannelFullMode.DropOldest });
                Exception? captureFailure = null;
                capture.DataAvailable += (_, e) =>
                {
                    try
                    {
                        if (e.BytesRecorded > 0)
                            queue.Writer.TryWrite(ToPcm16Stereo(e.Buffer, e.BytesRecorded, format));
                    }
                    catch (Exception ex) { Volatile.Write(ref captureFailure, ex); }
                };
                var config = new byte[5];
                BinaryPrimitives.WriteInt32BigEndian(config.AsSpan(0, 4), format.SampleRate);
                config[4] = 2;
                await WriteAsync(channel, gate, new CastFrame(CastFrameType.AudioPcmConfig,
                    DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() * 1000, config), token);
                capture.StartRecording();
                try
                {
                    while (settings()?.Audio == true && !token.IsCancellationRequested)
                    {
                        if (Volatile.Read(ref captureFailure) is { } problem) throw problem;
                        while (queue.Reader.TryRead(out var pcm))
                            await WriteAsync(channel, gate, new CastFrame(CastFrameType.AudioPcmData,
                                DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() * 1000, pcm), token);
                        await Task.Delay(20, token);
                    }
                }
                finally { capture.StopRecording(); }
            }
            catch (OperationCanceledException) when (token.IsCancellationRequested) { throw; }
            catch (Exception e)
            {
                failed(e.Message);
                await Task.Delay(300, token);
            }
        }
    }

    private static byte[] ToPcm16Stereo(byte[] input, int length, WaveFormat format)
    {
        var channels = format.Channels;
        var bytesPerSample = format.BitsPerSample / 8;
        if (channels < 1 || channels > 8 || bytesPerSample is < 2 or > 4 ||
            format.SampleRate is < 8000 or > 96000)
            throw new IOException("Unsupported system audio format.");
        var floating = format.Encoding == WaveFormatEncoding.IeeeFloat ||
            format is WaveFormatExtensible ext && ext.SubFormat ==
                new Guid("00000003-0000-0010-8000-00aa00389b71");
        var pcm = format.Encoding == WaveFormatEncoding.Pcm ||
            format is WaveFormatExtensible extPcm && extPcm.SubFormat ==
                new Guid("00000001-0000-0010-8000-00aa00389b71");
        if ((!floating && !pcm) || (floating && bytesPerSample != 4))
            throw new IOException("Unsupported system audio encoding.");
        var frames = length / (channels * bytesPerSample);
        var output = new byte[frames * 4];
        for (var i = 0; i < frames; i++)
            for (var ch = 0; ch < 2; ch++)
            {
                var source = (i * channels + Math.Min(ch, channels - 1)) * bytesPerSample;
                var value = floating
                    ? (short)Math.Round(Math.Clamp(BitConverter.ToSingle(input, source), -1f, 1f) * 32767)
                    : bytesPerSample switch
                    {
                        2 => BinaryPrimitives.ReadInt16LittleEndian(input.AsSpan(source, 2)),
                        3 => (short)(((input[source] | input[source + 1] << 8 |
                            (sbyte)input[source + 2] << 16) >> 8)),
                        _ => (short)(BinaryPrimitives.ReadInt32LittleEndian(input.AsSpan(source, 4)) >> 16)
                    };
                BinaryPrimitives.WriteInt16LittleEndian(output.AsSpan(i * 4 + ch * 2, 2), value);
            }
        return output;
    }
}
