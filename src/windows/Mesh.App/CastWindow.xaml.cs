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
using System.Windows.Threading;

namespace Mesh.App;

/// <summary>
/// The window one cast is shown in — its own window, not a page of the main one, so it can be
/// thrown onto another monitor, made full screen or stretched across everything while Mesh
/// itself stays where it is. Closing the viewing window hides it without ending the cast.
/// </summary>
public partial class CastWindow : Window
{
    private readonly CastDecoder _decoder = new();
    // A render is queued when a new picture arrives, rather than polling a hidden window.
    private int _renderQueued;
    private WriteableBitmap? _bitmap;
    private CastPicture? _pendingPicture;
    private bool _closed;
    private long _decodedFrames;
    private long _decodeTicks;
    private int _displayedFrames;
    private readonly Stopwatch _statistics = Stopwatch.StartNew();
    private bool _capturePaused;
    private bool _started;
    public bool IsViewing => IsVisible && WindowState != WindowState.Minimized;
    public event Action? ViewingChanged;
    public event Action<ImageSource>? PictureChanged;

    /// <summary>Raised when the decoder gives up; the session turns this into a stop.</summary>
    public event Action<string>? DecodeFailed;
    public event Action<Func<CastSettings, CastSettings>>? SettingsChanged;
    private bool _allowClose;
    private readonly DispatcherTimer _overlayTimer = new() { Interval = TimeSpan.FromSeconds(1) };
    private readonly ScaleTransform _pictureScale = new(1, 1);
    private readonly TranslateTransform _picturePan = new();
    private Point? _panStart;
    private Point? _lastOverlayPointer;
    private bool _didPan;
    private (int X, int Y, int Width, int Height)? _controlsMonitor;

    public CastWindow(string peerName)
    {
        InitializeComponent();
        var transform = new TransformGroup();
        transform.Children.Add(_pictureScale);
        transform.Children.Add(_picturePan);
        VideoFit.RenderTransform = transform;
        _overlayTimer.Tick += (_, _) =>
        {
            _overlayTimer.Stop();
            if (PlaybackControls.IsMenuOpen) _overlayTimer.Start();
            else PlaybackOverlay.Visibility = Visibility.Collapsed;
        };
        PlaybackControls.MenuClosed += RestartOverlayTimer;
        PlaybackControls.SettingsChanged += change => SettingsChanged?.Invoke(change);
        PlaybackControls.RotateRequested += RotatePicture;
        Closing += (_, e) =>
        {
            if (_allowClose) return;
            e.Cancel = true;
            HideViewing();
        };
        PreviewKeyDown += (_, e) =>
        {
            if (e.Key == Key.R) { RotatePicture(); e.Handled = true; }
            else if (e.Key == Key.Escape)
            {
                SettingsChanged?.Invoke(s => s with
                {
                    Placement = CastWindowSize.Window(s.Placement, CastWindowSize.InApp)
                });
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
        StateChanged += (_, _) => ViewingChanged?.Invoke();
        VideoViewport.SizeChanged += (_, _) => { UpdateOutputBounds(); PositionPlaybackControls(); };
        DpiChanged += (_, _) => UpdateOutputBounds();
        Closed += (_, _) =>
        {
            _overlayTimer.Stop();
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
                PictureChanged?.Invoke(_bitmap);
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
            if (picture != null)
            {
                Interlocked.Exchange(ref _pendingPicture, picture)?.Dispose();
                QueueRender();
            }
        }
    }

    private void QueueRender()
    {
        if (Interlocked.CompareExchange(ref _renderQueued, 1, 0) != 0) return;
        Dispatcher.InvokeAsync(() =>
        {
            RenderLatest(this, EventArgs.Empty);
            Interlocked.Exchange(ref _renderQueued, 0);
            // A newer picture may have arrived while drawing. Schedule just one more update,
            // never a backlog of stale UI operations.
            if (!_closed && Volatile.Read(ref _pendingPicture) != null) QueueRender();
        }, DispatcherPriority.Render);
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
        PlaybackControls.Render(settings);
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
    private void VideoMouseWheel(object sender, MouseWheelEventArgs e)
    {
        if (VideoFit.ActualWidth <= 0 || VideoFit.ActualHeight <= 0) return;
        var next = Math.Clamp(_pictureScale.ScaleX * (e.Delta > 0 ? 1.15 : 1 / 1.15), 1, 5);
        var point = e.GetPosition(VideoFit);
        VideoFit.RenderTransformOrigin = new Point(
            Math.Clamp(point.X / VideoFit.ActualWidth, 0, 1),
            Math.Clamp(point.Y / VideoFit.ActualHeight, 0, 1));
        _pictureScale.ScaleX = _pictureScale.ScaleY = next;
        if (next == 1) _picturePan.X = _picturePan.Y = 0;
        VideoViewport.Cursor = next > 1 ? Cursors.Hand : Cursors.Arrow;
        e.Handled = true;
    }
    private void VideoMouseDown(object sender, MouseButtonEventArgs e)
    {
        if (_pictureScale.ScaleX <= 1 || PlaybackControls.IsMouseOver) return;
        _panStart = e.GetPosition(VideoViewport);
        _didPan = false;
        VideoViewport.CaptureMouse();
    }
    private void VideoMouseMove(object sender, MouseEventArgs e)
    {
        var current = e.GetPosition(VideoViewport);
        if (_panStart is Point previous && e.LeftButton == MouseButtonState.Pressed)
        {
            var delta = current - previous;
            if (Math.Abs(delta.X) + Math.Abs(delta.Y) > 1)
            {
                _picturePan.X += delta.X;
                _picturePan.Y += delta.Y;
                _didPan = true;
            }
            _panStart = current;
        }
        if (_lastOverlayPointer is Point last && (current - last).Length < 3) return;
        _lastOverlayPointer = current;
        PlaybackOverlay.Visibility = Visibility.Visible;
        RestartOverlayTimer();
    }
    private void VideoClicked(object sender, MouseButtonEventArgs e)
    {
        if (_panStart != null)
        {
            _panStart = null;
            VideoViewport.ReleaseMouseCapture();
            if (_didPan) { _didPan = false; e.Handled = true; return; }
        }
        PlaybackOverlay.Visibility = PlaybackOverlay.Visibility == Visibility.Visible
            ? Visibility.Collapsed : Visibility.Visible;
        _lastOverlayPointer = e.GetPosition(VideoViewport);
        RestartOverlayTimer();
        e.Handled = true;
    }
    private void RestartOverlayTimer()
    {
        _overlayTimer.Stop();
        if (PlaybackOverlay.Visibility == Visibility.Visible) _overlayTimer.Start();
    }
    private void PlaybackOverlayClicked(object sender, MouseButtonEventArgs e)
    {
        if (PlaybackControls.IsMouseOver)
        {
            e.Handled = true;
            return;
        }
        PlaybackOverlay.Visibility = Visibility.Collapsed;
        _overlayTimer.Stop();
        _lastOverlayPointer = e.GetPosition(VideoViewport);
        e.Handled = true;
    }
    private void HideViewing()
    {
        _overlayTimer.Stop();
        PlaybackOverlay.Visibility = Visibility.Collapsed;
        Hide();
        ViewingChanged?.Invoke();
    }

    public void CloseSession()
    {
        _allowClose = true;
        Close();
    }

    public void ResumeViewing(CastSettings settings)
    {
        if (settings.Placement.Mode == CastPlacementMode.Window &&
            settings.Placement.Width == CastWindowSize.InApp) return;
        Show();
        WindowState = WindowState.Normal;
        ApplyPlacement(settings.Placement, settings.Monitors);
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
        var applied = CastSettings.CorrectPlacement(placement, monitors);
        if (!_started) return applied;
        if (applied.Mode == CastPlacementMode.Window && applied.Width == CastWindowSize.InApp)
        {
            SetInlineBounds(1280, 720);
            if (IsVisible) HideViewing();
            return applied;
        }
        if (!IsVisible) Show();
        // Settings can change while viewing is minimized. Keep the stream minimized until
        // the receiver explicitly resumes; ResumeViewing applies the latest placement.
        if (!IsVisible || WindowState == WindowState.Minimized) return applied;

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
                WindowState = WindowState.Normal;
                var monitor = CastMonitors.WorkingBoundsOf(applied.MonitorId);
                var size = CastWindowSize.Resolve(applied, monitor.Width, monitor.Height, monitor.Width, monitor.Height);
                var width = Math.Min(monitor.Width, Math.Max(MinWidth, size.Width));
                var height = Math.Min(monitor.Height, Math.Max(MinHeight, size.Height));
                var (x, y) = CastWindowSize.Position(applied, monitor.X, monitor.Y,
                    monitor.Width, monitor.Height, (int)width, (int)height);
                MoveToPhysical((x, y, (int)width, (int)height));
                break;
        }

        _controlsMonitor = applied.Mode == CastPlacementMode.AllMonitors
            ? CastMonitors.WorkingBoundsOf(applied.MonitorId) : null;
        Dispatcher.BeginInvoke(PositionPlaybackControls, DispatcherPriority.Loaded);
        _lastOverlayPointer = Mouse.GetPosition(VideoViewport);
        PlaybackOverlay.Visibility = Visibility.Collapsed;
        _overlayTimer.Stop();
        // Raise once after a requested display change; this is not a permanent Topmost window.
        Activate();

        return applied;
    }

    private void PositionPlaybackControls()
    {
        if (_controlsMonitor is not { } monitor)
        {
            PlaybackControls.HorizontalAlignment = HorizontalAlignment.Right;
            PlaybackControls.VerticalAlignment = VerticalAlignment.Bottom;
            PlaybackControls.Margin = new Thickness(8);
            return;
        }
        PlaybackControls.Measure(new Size(double.PositiveInfinity, double.PositiveInfinity));
        var corner = PointFromScreen(new Point(monitor.X + monitor.Width - 8,
            monitor.Y + monitor.Height - 8));
        PlaybackControls.HorizontalAlignment = HorizontalAlignment.Left;
        PlaybackControls.VerticalAlignment = VerticalAlignment.Top;
        PlaybackControls.Margin = new Thickness(
            Math.Clamp(corner.X - PlaybackControls.DesiredSize.Width, 0,
                Math.Max(0, VideoViewport.ActualWidth - PlaybackControls.DesiredSize.Width - 8)),
            Math.Clamp(corner.Y - PlaybackControls.DesiredSize.Height, 0,
                Math.Max(0, VideoViewport.ActualHeight - PlaybackControls.DesiredSize.Height - 8)), 0, 0);
    }

    private void Draw(CastPicture picture)
    {
        if (_capturePaused) return;
        if (_bitmap == null || _bitmap.PixelWidth != picture.Width || _bitmap.PixelHeight != picture.Height)
        {
            _bitmap = new WriteableBitmap(picture.Width, picture.Height, 96, 96, PixelFormats.Bgra32, null);
            Picture.Source = _bitmap;
            PictureChanged?.Invoke(_bitmap);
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

    public void StartViewing(CastPlacement placement, IReadOnlyList<CastMonitor> monitors)
    {
        _started = true;
        ApplyPlacement(placement, monitors);
        if (IsVisible) Activate();
    }

    public void SetInlineBounds(int width, int height) => _decoder.SetOutputBounds(width, height);
}
