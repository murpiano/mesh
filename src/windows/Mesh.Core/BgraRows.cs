using System.Buffers;

namespace Mesh.Core;

/// <summary>Normalizes bottom-up RGB scanlines without reversing pixels within a row.</summary>
public static class BgraRows
{
    public static void FlipVertical(Span<byte> pixels, int stride, int height)
    {
        if (stride <= 0 || height <= 0 || (long)stride * height > pixels.Length)
            throw new ArgumentOutOfRangeException(nameof(stride));
        var scratch = ArrayPool<byte>.Shared.Rent(stride);
        try
        {
            for (int top = 0, bottom = height - 1; top < bottom; top++, bottom--)
            {
                var first = pixels.Slice(top * stride, stride);
                var last = pixels.Slice(bottom * stride, stride);
                first.CopyTo(scratch);
                last.CopyTo(first);
                scratch.AsSpan(0, stride).CopyTo(last);
            }
        }
        finally { ArrayPool<byte>.Shared.Return(scratch); }
    }
}
