using System;
using System.Collections.Generic;
using System.IO;
using System.Runtime.InteropServices;
using System.Windows;
using System.Windows.Interop;
using System.Windows.Media;
using System.Windows.Media.Imaging;

namespace Mesh.App;

/// <summary>One desktop snapshot or input action after the user approved this session.</summary>
internal static class RemoteDesktopHost
{
    private const int Srccopy = 0x00CC0020;
    private const int CaptureBlt = 0x40000000;
    private const uint LeftDown = 0x0002, LeftUp = 0x0004;
    private const uint RightDown = 0x0008, RightUp = 0x0010, Wheel = 0x0800;
    private const uint KeyUp = 0x0002, Unicode = 0x0004;

    [DllImport("user32.dll")] private static extern IntPtr GetDC(IntPtr window);
    [DllImport("user32.dll")] private static extern int ReleaseDC(IntPtr window, IntPtr dc);
    [DllImport("gdi32.dll")] private static extern IntPtr CreateCompatibleDC(IntPtr dc);
    [DllImport("gdi32.dll")] private static extern bool DeleteDC(IntPtr dc);
    [DllImport("gdi32.dll")] private static extern IntPtr CreateCompatibleBitmap(IntPtr dc, int width, int height);
    [DllImport("gdi32.dll")] private static extern IntPtr SelectObject(IntPtr dc, IntPtr obj);
    [DllImport("gdi32.dll")] private static extern bool DeleteObject(IntPtr obj);
    [DllImport("gdi32.dll")] private static extern bool BitBlt(IntPtr dest, int x, int y, int width, int height,
        IntPtr src, int srcX, int srcY, int rop);
    [DllImport("user32.dll")] private static extern int GetSystemMetrics(int index);
    [DllImport("user32.dll")] private static extern bool SetCursorPos(int x, int y);
    [DllImport("user32.dll")] private static extern void mouse_event(uint flags, uint dx, uint dy, uint data, UIntPtr extra);
    [DllImport("user32.dll")] private static extern uint SendInput(uint count, [In] Input[] inputs, int size);

    [StructLayout(LayoutKind.Sequential)]
    private struct Input { public uint Type; public InputData Data; }
    [StructLayout(LayoutKind.Explicit)]
    private struct InputData { [FieldOffset(0)] public KeyboardInput Keyboard; }
    [StructLayout(LayoutKind.Sequential)]
    private struct KeyboardInput
    {
        public ushort VirtualKey, Scan;
        public uint Flags, Time;
        public IntPtr ExtraInfo;
    }

    internal static string CaptureJpeg()
    {
        var width = GetSystemMetrics(0);
        var height = GetSystemMetrics(1);
        if (width <= 0 || height <= 0) throw new IOException("No active desktop display.");
        var screen = GetDC(IntPtr.Zero);
        if (screen == IntPtr.Zero) throw new IOException("Cannot capture the desktop.");
        var memory = CreateCompatibleDC(screen);
        var bitmap = CreateCompatibleBitmap(screen, width, height);
        var old = IntPtr.Zero;
        try
        {
            if (memory == IntPtr.Zero || bitmap == IntPtr.Zero) throw new IOException("Cannot capture the desktop.");
            old = SelectObject(memory, bitmap);
            if (!BitBlt(memory, 0, 0, width, height, screen, 0, 0, Srccopy | CaptureBlt))
                throw new IOException("Cannot capture the desktop.");
            var source = Imaging.CreateBitmapSourceFromHBitmap(bitmap, IntPtr.Zero, Int32Rect.Empty,
                BitmapSizeOptions.FromEmptyOptions());
            var scale = Math.Min(1.0, 960.0 / Math.Max(width, height));
            var output = new TransformedBitmap(source, new ScaleTransform(scale, scale));
            var encoder = new JpegBitmapEncoder { QualityLevel = 45 };
            encoder.Frames.Add(BitmapFrame.Create(output));
            using var stream = new MemoryStream();
            encoder.Save(stream);
            if (stream.Length > 180_000) throw new IOException("Desktop frame is too large.");
            return Convert.ToBase64String(stream.ToArray());
        }
        finally
        {
            if (old != IntPtr.Zero) SelectObject(memory, old);
            if (bitmap != IntPtr.Zero) DeleteObject(bitmap);
            if (memory != IntPtr.Zero) DeleteDC(memory);
            ReleaseDC(IntPtr.Zero, screen);
        }
    }

    internal static void Click(int normalizedX, int normalizedY, bool right)
    {
        var width = GetSystemMetrics(0);
        var height = GetSystemMetrics(1);
        if (normalizedX is < 0 or > 65535 || normalizedY is < 0 or > 65535 || width <= 0 || height <= 0)
            throw new IOException("Invalid pointer position.");
        SetCursorPos(normalizedX * (width - 1) / 65535, normalizedY * (height - 1) / 65535);
        mouse_event(right ? RightDown : LeftDown, 0, 0, 0, UIntPtr.Zero);
        mouse_event(right ? RightUp : LeftUp, 0, 0, 0, UIntPtr.Zero);
    }

    internal static void Scroll(int amount) => mouse_event(Wheel, 0, 0, unchecked((uint)amount), UIntPtr.Zero);

    internal static void Type(string text)
    {
        if (text.Length > 500) throw new IOException("Text is too long.");
        var events = new List<Input>(text.Length * 2);
        foreach (var character in text)
        {
            events.Add(new Input { Type = 1, Data = new InputData { Keyboard = new KeyboardInput { Scan = character, Flags = Unicode } } });
            events.Add(new Input { Type = 1, Data = new InputData { Keyboard = new KeyboardInput { Scan = character, Flags = Unicode | KeyUp } } });
        }
        if (events.Count > 0 && SendInput((uint)events.Count, events.ToArray(), Marshal.SizeOf<Input>()) != events.Count)
            throw new IOException("Windows rejected keyboard input.");
    }
}
