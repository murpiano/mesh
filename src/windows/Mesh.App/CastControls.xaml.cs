using System;
using System.Collections.Generic;
using System.Linq;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;
using System.Windows.Shapes;
using Mesh.Core;

namespace Mesh.App;

/// <summary>One settings surface, shared by the device page and the receiving window.</summary>
public partial class CastControls : UserControl
{
    private bool _rendering;
    public event Action<Func<CastSettings, CastSettings>>? SettingsChanged;
    public CastControls() => InitializeComponent();

    public void SetLanguage(bool russian) => AudioCheck.Content = russian ? "Звук" : "Sound";

    public void Render(CastSettings settings)
    {
        _rendering = true;
        try
        {
            QualitySelect.SelectedIndex = CastQualityTier.Index(settings.Quality);
            AudioCheck.IsChecked = settings.Audio;
            MonitorRow.Visibility = Visibility.Collapsed;
            MonitorSelect.Items.Clear();
            foreach (var monitor in settings.Monitors)
            {
                var item = new ComboBoxItem { Content = monitor.Name, Tag = monitor.Id };
                MonitorSelect.Items.Add(item);
                if (monitor.Id == settings.Placement.MonitorId) MonitorSelect.SelectedItem = item;
            }
            PlacementList.Children.Clear();
            var choices = new List<(string Icon, string Label, CastPlacementMode Mode, int Size, string MonitorId)>
            {
                ("", "In app", CastPlacementMode.Window, CastWindowSize.InApp, ""),
                ("", "Window (resizable)", CastPlacementMode.Window, 0, ""),
                ("", "Medium window (½ screen)", CastPlacementMode.Window, CastWindowSize.Half, ""),
                ("", "Small window (¼ screen)", CastPlacementMode.Window, CastWindowSize.Quarter, "")
            };
            foreach (var monitor in settings.Monitors.Select((value, index) => (value, index)))
            {
                var number = monitor.value.Id.Split("DISPLAY", StringSplitOptions.None).LastOrDefault();
                if (!int.TryParse(number, out _)) number = (monitor.index + 1).ToString();
                var multiple = settings.Monitors.Count > 1;
                choices.Add((multiple ? number : "", multiple ? $"Display {number}, full screen" : "Full screen",
                    CastPlacementMode.Fullscreen, 0, monitor.value.Id));
            }
            if (settings.Monitors.Count > 1)
                choices.Add(("", "All displays on one screen", CastPlacementMode.AllMonitors, 0, ""));
            foreach (var (icon, label, mode, size, monitorId) in choices)
            {
                object content = DisplayIcon(icon, mode, size);
                var button = new RadioButton
                {
                    Content = content, ToolTip = label, GroupName = "CastReceiverPlacement",
                    Style = (Style)FindResource("CastModeIcon")
                };
                System.Windows.Automation.AutomationProperties.SetName(button, label);
                button.Checked += (_, _) =>
                {
                    if (!_rendering) SettingsChanged?.Invoke(s =>
                    {
                        var placement = s.Placement with { Mode = mode,
                            MonitorId = mode == CastPlacementMode.Fullscreen ? monitorId : s.Placement.MonitorId };
                        if (mode == CastPlacementMode.Window)
                            placement = CastWindowSize.Window(placement, size);
                        return s with { Placement = placement };
                    });
                };
                button.IsChecked = mode == settings.Placement.Mode &&
                    (mode != CastPlacementMode.Window || size ==
                        (settings.Placement.Width < 0 ? settings.Placement.Width : 0)) &&
                    (mode != CastPlacementMode.Fullscreen || monitorId == settings.Placement.MonitorId);
                PlacementList.Children.Add(button);
            }

        }
        finally { _rendering = false; }
    }

    private void QualityChanged(object sender, SelectionChangedEventArgs e)
    {
        if (_rendering || QualitySelect == null || QualitySelect.SelectedIndex < 0) return;
        SettingsChanged?.Invoke(s => s with { Quality = CastQualityTier.Values[QualitySelect.SelectedIndex] });
    }
    private void AudioChanged(object sender, RoutedEventArgs e)
    {
        if (!_rendering) SettingsChanged?.Invoke(s => s with { Audio = AudioCheck.IsChecked == true });
    }

    private void MonitorChanged(object sender, SelectionChangedEventArgs e)
    {
        if (!_rendering && MonitorSelect.SelectedItem is ComboBoxItem { Tag: string id })
            SettingsChanged?.Invoke(s => s with { Placement = s.Placement with { MonitorId = id } });
    }

    private FrameworkElement DisplayIcon(string number, CastPlacementMode mode, int size)
    {
        var brush = (Brush)FindResource("TextPrimary");
        var grid = new Grid { Width = 26, Height = 26 };
        if (mode == CastPlacementMode.AllMonitors)
        {
            grid.Children.Add(new Rectangle { Stroke = brush, StrokeThickness = 1.5,
                Width = 16, Height = 16, HorizontalAlignment = HorizontalAlignment.Left,
                VerticalAlignment = VerticalAlignment.Bottom });
            grid.Children.Add(new Rectangle { Stroke = brush, StrokeThickness = 1.5,
                Width = 16, Height = 16, HorizontalAlignment = HorizontalAlignment.Right,
                VerticalAlignment = VerticalAlignment.Top });
            return grid;
        }
        grid.Children.Add(new Rectangle
        {
            Stroke = brush, StrokeThickness = 1.5,
            StrokeDashArray = mode == CastPlacementMode.Fullscreen ? new DoubleCollection { 2, 2 } : null
        });
        if (mode == CastPlacementMode.Fullscreen)
            grid.Children.Add(new TextBlock { Text = number, FontSize = 16,
                HorizontalAlignment = HorizontalAlignment.Center,
                VerticalAlignment = VerticalAlignment.Center });
        else if (size == CastWindowSize.InApp)
        {
            grid.Children.Add(new Rectangle { Stroke = brush, StrokeThickness = 1,
                Margin = new Thickness(4, 4, 4, 7) });
            grid.Children.Add(new Rectangle { Fill = brush, Height = 2,
                VerticalAlignment = VerticalAlignment.Bottom, Margin = new Thickness(5, 0, 5, 3) });
        }
        else if (size != 0)
            grid.Children.Add(new Rectangle { Fill = brush, Width = size == CastWindowSize.Half ? 11 : 12,
                Height = size == CastWindowSize.Half ? 22 : 12,
                HorizontalAlignment = HorizontalAlignment.Left, VerticalAlignment = VerticalAlignment.Top,
                Margin = new Thickness(2) });
        return grid;
    }
}
