using System;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.Drawing.Imaging;
using System.IO;
using System.Linq;
using System.Threading;
using System.Threading.Tasks;
using Mesh.Core;
using Forms = System.Windows.Forms;

namespace Mesh.App;

/// <summary>Captures the primary display at a bounded size and sends independent JPEG frames.</summary>
internal static class DesktopCaster
{
    public static async Task RunAsync(CastChannel channel, CancellationToken token)
    {
        var codec = ImageCodecInfo.GetImageEncoders().First(c => c.MimeType == "image/jpeg");
        using var parameters = new EncoderParameters(1);
        parameters.Param[0] = new EncoderParameter(System.Drawing.Imaging.Encoder.Quality, 70L);
        while (!token.IsCancellationRequested)
        {
            var screen = Forms.Screen.PrimaryScreen ?? throw new IOException("No display is available.");
            var bounds = screen.Bounds;
            var scale = Math.Min(1, Math.Min(1280.0 / bounds.Width, 720.0 / bounds.Height));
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
            image.Save(bytes, codec, parameters);
            await channel.WriteFrameAsync(new CastFrame(CastFrameType.VideoJpeg,
                DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() * 1000, bytes.ToArray()));
            await Task.Delay(200, token);
        }
    }
}
