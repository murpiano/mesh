using Mesh.Core;
using System;
using System.Collections.Generic;
using System.Linq;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;
using System.Windows.Shapes;
using System.Windows.Controls.Primitives;
using System.Windows.Input;

namespace Mesh.App;

/// <summary>Compact receiver controls shared by inline and external video.</summary>
public partial class CastPlaybackControls : UserControl
{
    private bool _rendering;
    private bool _sound;
    private bool _placementButtonWasOpen;
    public bool IsMenuOpen => QualitySelect.IsDropDownOpen || PlacementPopup.IsOpen;
    public event Action? MenuClosed;
    public event Action<Func<CastSettings, CastSettings>>? SettingsChanged;
    public event Action? RotateRequested;

    public CastPlaybackControls() => InitializeComponent();

    public void Render(CastSettings settings)
    {
        _rendering = true;
        try
        {
            QualitySelect.SelectedIndex = CastQualityTier.Index(settings.Quality);
            _sound = settings.Audio;
            SoundSlash.Visibility = _sound ? Visibility.Collapsed : Visibility.Visible;
            SoundButton.Opacity = _sound ? 1 : 0.62;
            System.Windows.Automation.AutomationProperties.SetName(SoundButton,
                _sound ? "Turn sound off" : "Turn sound on");
            PlacementOptions.Children.Clear();
            PlacementButton.Content = null;
            var choices = new List<(string Label, CastPlacementMode Mode, int Size, string MonitorId)>
            {
                ("In app", CastPlacementMode.Window, CastWindowSize.InApp, ""),
                ("Window (resizable)", CastPlacementMode.Window, 0, ""),
                ("Medium window (½ screen)", CastPlacementMode.Window, CastWindowSize.Half, ""),
                ("Small window (¼ screen)", CastPlacementMode.Window, CastWindowSize.Quarter, "")
            };
            foreach (var (monitor, index) in settings.Monitors.Select((value, index) => (value, index)))
            {
                var number = monitor.Id.Split("DISPLAY", StringSplitOptions.None).LastOrDefault();
                if (!int.TryParse(number, out _)) number = (index + 1).ToString();
                choices.Add((settings.Monitors.Count > 1 ? $"Full screen (display {number})" : "Full screen",
                    CastPlacementMode.Fullscreen, 0, monitor.Id));
            }
            if (settings.Monitors.Count > 1)
                choices.Add(("All displays on one screen", CastPlacementMode.AllMonitors, 0, ""));
            foreach (var choice in choices)
            {
                var button = new Button { Content = Icon(choice.Mode, choice.Size, choice.Label),
                    Tag = choice, ToolTip = choice.Label, Width = 38, Height = 38,
                    Style = (Style)FindResource("CastOverlayOptionButton") };
                button.Click += PlacementOption_Click;
                System.Windows.Automation.AutomationProperties.SetName(button, choice.Label);
                PlacementOptions.Children.Add(button);
                var selected = choice.Mode == settings.Placement.Mode &&
                    (choice.Mode != CastPlacementMode.Window || choice.Size ==
                        (settings.Placement.Width < 0 ? settings.Placement.Width : 0)) &&
                    (choice.Mode != CastPlacementMode.Fullscreen || choice.MonitorId == settings.Placement.MonitorId);
                if (selected)
                {
                    button.BorderBrush = (Brush)FindResource("TextPrimary");
                    PlacementButton.Content = Icon(choice.Mode, choice.Size, choice.Label);
                    System.Windows.Automation.AutomationProperties.SetName(PlacementButton, choice.Label);
                }
            }
            if (PlacementButton.Content == null && PlacementOptions.Children.Count > 0)
                PlacementButton.Content = Icon(CastPlacementMode.Window, CastWindowSize.InApp, "In app");
        }
        finally { _rendering = false; }
    }

    private void QualityChanged(object sender, SelectionChangedEventArgs e)
    {
        if (!_rendering && QualitySelect.SelectedIndex >= 0)
            SettingsChanged?.Invoke(s => s with { Quality = CastQualityTier.Values[QualitySelect.SelectedIndex] });
    }

    private void Sound_Click(object sender, RoutedEventArgs e)
    {
        SettingsChanged?.Invoke(s => s with { Audio = !_sound });
    }

    private void Rotate_Click(object sender, RoutedEventArgs e) => RotateRequested?.Invoke();

    private void PlacementButton_PreviewMouseLeftButtonDown(object sender, MouseButtonEventArgs e) =>
        _placementButtonWasOpen = PlacementPopup.IsOpen;

    private void PlacementButton_Click(object sender, RoutedEventArgs e)
    {
        if (_placementButtonWasOpen)
        {
            _placementButtonWasOpen = false;
            PlacementPopup.IsOpen = false;
            return;
        }
        var popupWidth = PlacementOptions.Children.Count * 38 + 18;
        var window = Window.GetWindow(this);
        if (window != null)
        {
            var buttonLeft = PlacementButton.TransformToAncestor(window).Transform(new Point(0, 0)).X;
            var preferredLeft = buttonLeft + PlacementButton.ActualWidth - popupWidth;
            var popupLeft = Math.Clamp(preferredLeft, 12, Math.Max(12, window.ActualWidth - popupWidth - 12));
            PlacementPopup.HorizontalOffset = popupLeft - buttonLeft;
        }
        PlacementPopup.IsOpen = !PlacementPopup.IsOpen;
    }

    private void PlacementPopup_Opened(object sender, EventArgs e)
    {
        if (PlacementOptions.Children.Count > 0)
            Keyboard.Focus((Button)PlacementOptions.Children[0]);
    }

    private void PlacementPopup_KeyDown(object sender, KeyEventArgs e)
    {
        if (e.Key != Key.Escape) return;
        PlacementPopup.IsOpen = false;
        Keyboard.Focus(PlacementButton);
        e.Handled = true;
    }

    private void PlacementPopup_Closed(object sender, EventArgs e) => MenuClosed?.Invoke();

    private void PlacementOption_Click(object sender, RoutedEventArgs e)
    {
        if (_rendering || sender is not Button { Tag: ValueTuple<string, CastPlacementMode, int, string> choice }) return;
        PlacementPopup.IsOpen = false;
        Keyboard.Focus(PlacementButton);
        SettingsChanged?.Invoke(s =>
        {
            var placement = s.Placement with { Mode = choice.Item2,
                MonitorId = choice.Item2 == CastPlacementMode.Fullscreen ? choice.Item4 : s.Placement.MonitorId };
            if (choice.Item2 == CastPlacementMode.Window)
                placement = CastWindowSize.Window(placement, choice.Item3);
            return s with { Placement = placement };
        });
    }

    private FrameworkElement Icon(CastPlacementMode mode, int size, string label)
    {
        var brush = (Brush)FindResource("TextPrimary");
        var grid = new Grid { Width = 24, Height = 24, ToolTip = label };
        if (mode == CastPlacementMode.AllMonitors)
        {
            grid.Children.Add(new Rectangle { Stroke = brush, StrokeThickness = 1.5, Width = 15, Height = 15,
                HorizontalAlignment = HorizontalAlignment.Left, VerticalAlignment = VerticalAlignment.Bottom });
            grid.Children.Add(new Rectangle { Stroke = brush, StrokeThickness = 1.5, Width = 15, Height = 15,
                HorizontalAlignment = HorizontalAlignment.Right, VerticalAlignment = VerticalAlignment.Top });
            return grid;
        }
        grid.Children.Add(new Rectangle { Stroke = brush, StrokeThickness = 1.5,
            StrokeDashArray = mode == CastPlacementMode.Fullscreen ? new DoubleCollection { 2, 2 } : null });
        if (mode == CastPlacementMode.Fullscreen)
        {
            var number = label.Split("display ").LastOrDefault()?.TrimEnd(')');
            if (label.Contains("display ")) grid.Children.Add(new TextBlock { Text = number, FontSize = 14,
                HorizontalAlignment = HorizontalAlignment.Center, VerticalAlignment = VerticalAlignment.Center });
        }
        else if (size == CastWindowSize.InApp)
        {
            grid.Children.Add(new Rectangle { Stroke = brush, StrokeThickness = 1, Margin = new Thickness(4, 4, 4, 7) });
            grid.Children.Add(new Rectangle { Fill = brush, Height = 2, VerticalAlignment = VerticalAlignment.Bottom,
                Margin = new Thickness(5, 0, 5, 3) });
        }
        else if (size != 0)
            grid.Children.Add(new Rectangle { Fill = brush, Width = size == CastWindowSize.Half ? 10 : 11,
                Height = size == CastWindowSize.Half ? 20 : 11, HorizontalAlignment = HorizontalAlignment.Left,
                VerticalAlignment = VerticalAlignment.Top, Margin = new Thickness(2) });
        return grid;
    }
}
