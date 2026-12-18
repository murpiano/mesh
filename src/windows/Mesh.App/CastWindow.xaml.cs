using Mesh.Core;
using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Threading;
using System.Windows;
using System.Windows.Interop;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using System.Windows.Controls;

namespace Mesh.App;

/// <summary>
/// The window one cast is shown in — its own window, not a page of the main one, so it can be
/// thrown onto another monitor, made full screen or stretched across everything while Mesh
/// itself stays where it is. Closing the viewing window minimizes it.
/// </summary>
public partial class CastWindow : Window
{
    private readonly CastDecoder _decoder = new();
    private WriteableBitmap? _bitmap;
    private CastPicture? _pendingPicture;
    private bool _closed;
    private long _decodedFrames;
    private long _decodeTicks;
    private int _displayedFrames;
    private readonly Stopwatch _statistics = Stopwatch.StartNew();
    private CastPlacementMode _mode = CastPlacementMode.Window;
    private bool _capturePaused;
    public bool IsViewing => IsVisible && WindowState != WindowState.Minimized;
    public event Action? ViewingChanged;

    /// <summary>Raised when the decoder gives up; the session turns this into a stop.</summary>
    public event Action<string>? DecodeFailed;
    public event Action<Func<CastSettings, CastSettings>>? SettingsChanged;
    private bool _allowClose;

    public CastWindow(string peerName)
    {
        InitializeComponent();
        SettingsPanel.SetLanguage(DeviceRow.UseRussian);
        SettingsPanel.SettingsChanged += change => SettingsChanged?.Invoke(change);
        Closing += (_, e) =>
        {
            if (_allowClose) return;
            e.Cancel = true;
            MinimizeViewing();
        };
        PreviewKeyDown += (_, e) =>
        {
            if (e.Key == Key.R) { RotatePicture(); e.Handled = true; }
            else if (e.Key == Key.Escape)
            {
                if (SettingsPopup.IsOpen) SettingsPopup.IsOpen = false;
                else if (_mode != CastPlacementMode.Window)
                    SettingsChanged?.Invoke(s => s with { Placement = s.Placement with { Mode = CastPlacementMode.Window } });
                e.Handled = true;
            }
        };
        Title = $"{peerName} — Mesh";
        ShowState($"Waiting for {peerName}'s screen...");
        _decoder.Failed += reason => Dispatcher.InvokeAsync(() =>
        {
            if (_closed) return;
            ShowState(reason);
            DecodeFailed?.Invoke(reason);
        });
        CompositionTarget.Rendering += RenderLatest;
        StateChanged += (_, _) => ViewingChanged?.Invoke();
        VideoViewport.SizeChanged += (_, _) => UpdateOutputBounds();
        DpiChanged += (_, _) => UpdateOutputBounds();
        Closed += (_, _) =>
        {
            SettingsPopup.IsOpen = false;
            CompositionTarget.Rendering -= RenderLatest;
            lock (_decoder)
            {
                _closed = true;
                _decoder.Dispose();
                Interlocked.Exchange(ref _pendingPicture, null)?.Dispose();
            }
        };
    }

    /// <summary>Hands one frame from the media plane to the decoder and draws whatever comes
    /// out. Safe to call from any thread.</summary>
    public void Push(CastFrame frame, bool render = true)
    {
        if (frame.Type == CastFrameType.VideoJpeg)
        {
            if (render) Dispatcher.InvokeAsync(() =>
            {
                if (_closed) return;
                using var stream = new System.IO.MemoryStream(frame.Payload.ToArray());
                var source = new BitmapImage();
                source.BeginInit(); source.CacheOption = BitmapCacheOption.OnLoad; source.StreamSource = stream;
                source.EndInit();
                _bitmap = new WriteableBitmap(source);
                Picture.Source = _bitmap;
                CenterPicture();
                ShowState("");
            });
            return;
        }
        lock (_decoder)
        {
            if (_closed) return;
            var started = Stopwatch.GetTimestamp();
            var picture = _decoder.Decode(frame, render);
            if (frame.Type is CastFrameType.VideoKey or CastFrameType.VideoDelta)
            {
                Interlocked.Increment(ref _decodedFrames);
                Interlocked.Add(ref _decodeTicks, Stopwatch.GetTimestamp() - started);
            }
            if (picture != null) Interlocked.Exchange(ref _pendingPicture, picture)?.Dispose();
        }
    }

    private void RenderLatest(object? sender, EventArgs e)
    {
        using var picture = Interlocked.Exchange(ref _pendingPicture, null);
        if (picture != null) { Draw(picture); _displayedFrames++; }
        if (_statistics.Elapsed.TotalSeconds >= 5)
        {
            var seconds = _statistics.Elapsed.TotalSeconds;
            var frames = Interlocked.Exchange(ref _decodedFrames, 0);
            var ticks = Interlocked.Exchange(ref _decodeTicks, 0);
            if (frames > 0) DebugLog.Write($"CastWindow: decoded={frames / seconds:F1}fps, " +
                $"displayed={_displayedFrames / seconds:F1}fps, " +
                $"decode={ticks * 1000.0 / Stopwatch.Frequency / frames:F1}ms");
            _displayedFrames = 0;
            _statistics.Restart();
        }
    }

    private void UpdateOutputBounds()
    {
        CenterPicture();
        if (VideoFit.Stretch == Stretch.UniformToFill)
        {
            _decoder.SetOutputBounds(int.MaxValue, int.MaxValue);
            return;
        }
        var dpi = VisualTreeHelper.GetDpi(VideoViewport);
        int width = (int)Math.Ceiling(VideoViewport.ActualWidth * dpi.DpiScaleX);
        int height = (int)Math.Ceiling(VideoViewport.ActualHeight * dpi.DpiScaleY);
        if ((int)VideoRotation.Angle % 180 != 0) (width, height) = (height, width);
        _decoder.SetOutputBounds(width, height);
    }

    private void CenterPicture()
    {
        if (_bitmap == null) return;
        var width = (double)_bitmap.PixelWidth;
        var height = (double)_bitmap.PixelHeight;
        if ((int)VideoRotation.Angle % 180 != 0) (width, height) = (height, width);
        var layout = CastViewport.Arrange(VideoViewport.ActualWidth, VideoViewport.ActualHeight,
            width, height, VideoFit.Stretch == Stretch.UniformToFill);
        VideoFit.Width = layout.Width;
        VideoFit.Height = layout.Height;
        Canvas.SetLeft(VideoFit, layout.X);
        Canvas.SetTop(VideoFit, layout.Y);
    }

    public void SetCapturePaused(bool paused) => Dispatcher.Invoke(() =>
    {
        lock (_decoder)
        {
            _capturePaused = paused;
            Interlocked.Exchange(ref _pendingPicture, null)?.Dispose();
        }
        ShowState(paused ? "Paused — return to the shared app on your phone" : "Resuming...");
    });

    public void RenderSettings(CastSettings settings)
    {
        SettingsPanel.Render(settings);
        if (settings.Audio) AudioErrorText.Visibility = Visibility.Collapsed;
    }

    public void ShowAudioError(string reason) => Dispatcher.InvokeAsync(() =>
    {
        if (_closed) return;
        AudioErrorText.Text = reason;
        AudioErrorText.Visibility = Visibility.Visible;
    });

    private void RotatePicture()
    {
        VideoRotation.Angle = (VideoRotation.Angle + 90) % 360;
        UpdateOutputBounds();
    }
    private void RotateClicked(object sender, RoutedEventArgs e) => RotatePicture();
    private void FitClicked(object sender, RoutedEventArgs e)
    {
        VideoFit.Stretch = VideoFit.Stretch == Stretch.Uniform ? Stretch.UniformToFill : Stretch.Uniform;
        FitButton.Content = VideoFit.Stretch == Stretch.Uniform ? "Fill screen" : "Fit whole picture";
        UpdateOutputBounds();
    }
    private void SettingsClicked(object sender, RoutedEventArgs e) => SettingsPopup.IsOpen = !SettingsPopup.IsOpen;
    private void MinimizeViewing()
    {
        SettingsPopup.IsOpen = false;
        Topmost = false;
        WindowState = WindowState.Minimized;
    }
    private void MinimizeClicked(object sender, RoutedEventArgs e) => MinimizeViewing();

    public void CloseSession()
    {
        _allowClose = true;
        Close();
    }

    public void ResumeViewing(CastSettings settings)
    {
        WindowState = WindowState.Normal;
        ApplyPlacement(settings.Placement, settings.Monitors);
        Show();
        Topmost = true;
        Activate();
        ViewingChanged?.Invoke();
    }

    /// <summary>Shows a line instead of a picture: waiting, reconnecting, or why a cast
    /// ended.</summary>
    public void ShowState(string text) => Dispatcher.Invoke(() =>
    {
        StateText.Text = text;
        StateText.Visibility = string.IsNullOrEmpty(text) ? Visibility.Collapsed : Visibility.Visible;
    });

    /// <summary>
    /// Puts the window where the settings record says. Returns the placement actually applied,
    /// which differs from the one asked for when it named a monitor that is no longer there —
    /// the caller sends that correction back to the other device.
    /// </summary>
    public CastPlacement ApplyPlacement(CastPlacement placement, IReadOnlyList<CastMonitor> monitors)
    {
        SettingsPopup.IsOpen = false;
        var applied = CastSettings.CorrectPlacement(placement, monitors);
        _mode = applied.Mode;
        // Settings can change while viewing is minimized. Keep the stream minimized until
        // the receiver explicitly resumes; ResumeViewing applies the latest placement.
        if (WindowState == WindowState.Minimized) return applied;

        switch (applied.Mode)
        {
            case CastPlacementMode.Fullscreen:
                // WPF ignores a Left/Top move while already Maximized, and Maximized->Maximized
                // is a no-op transition: switching monitors while fullscreen would otherwise
                // leave the window on the old one. Drop to Normal first so the move takes, then
                // maximize onto the new bounds.
                WindowState = WindowState.Normal;
                MoveToPhysical(CastMonitors.BoundsOf(applied.MonitorId));
                WindowStyle = WindowStyle.None;
                WindowState = WindowState.Maximized;
                break;
            case CastPlacementMode.AllMonitors:
                WindowState = WindowState.Normal;
                WindowStyle = WindowStyle.None;
                MoveToPhysical(CastMonitors.VirtualDesktop());
                break;
            default:
                WindowStyle = WindowStyle.SingleBorderWindow;
                if (applied.Width > 0 && applied.Height > 0)
                {
                    WindowState = WindowState.Normal;
                    MoveToPhysical((applied.X, applied.Y, applied.Width, applied.Height));
                }
                else
                    WindowState = WindowState.Maximized;
                break;
        }

        return applied;
    }

    /// <summary>Where the window is now, in the shape the settings record carries, so moving it
    /// by hand is what the other device sees next.</summary>
    public CastPlacement CurrentPlacement(string monitorId) =>
        new(_mode, monitorId, (int)Left, (int)Top, (int)Width, (int)Height);

    private void Draw(CastPicture picture)
    {
        if (_capturePaused) return;
        if (_bitmap == null || _bitmap.PixelWidth != picture.Width || _bitmap.PixelHeight != picture.Height)
        {
            _bitmap = new WriteableBitmap(picture.Width, picture.Height, 96, 96, PixelFormats.Bgra32, null);
            Picture.Source = _bitmap;
            CenterPicture();
        }

        _bitmap.WritePixels(new Int32Rect(0, 0, picture.Width, picture.Height), picture.Bgra,
            picture.Width * 4, 0);
        ShowState(string.Empty);
    }

    /// <summary>WPF positions windows in device-independent units; the monitor rectangles are
    /// physical pixels, so they go through the window's own scaling.</summary>
    private void MoveToPhysical((int X, int Y, int Width, int Height) bounds)
    {
        var source = PresentationSource.FromVisual(this);
        var scaleX = source?.CompositionTarget?.TransformToDevice.M11 ?? 1.0;
        var scaleY = source?.CompositionTarget?.TransformToDevice.M22 ?? 1.0;
        Left = bounds.X / scaleX;
        Top = bounds.Y / scaleY;
        Width = bounds.Width / scaleX;
        Height = bounds.Height / scaleY;
    }
}
