using System;
using System.Collections.Generic;
using System.Linq;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;
using Mesh.Core;

namespace Mesh.App;

/// <summary>One settings surface, shared by the device page and the receiving window.</summary>
public partial class CastControls : UserControl
{
    private bool _rendering;
    private IReadOnlyList<CastMonitor>? _monitors;
    private readonly List<(RadioButton Button, CastPlacementMode Mode, string Monitor)> _choices = new();
    public event Action<Func<CastSettings, CastSettings>>? SettingsChanged;
    public event Action? StopRequested;
    public CastControls() => InitializeComponent();

    public void Render(CastSettings settings)
    {
        _rendering = true;
        try
        {
            QualityLabel.Text = $"Quality {settings.Quality} — smooth to sharp";
            QualitySlider.Value = settings.Quality;
            AudioCheck.IsChecked = settings.Audio;
            if (_monitors == null || !_monitors.SequenceEqual(settings.Monitors))
            {
                _monitors = settings.Monitors.ToArray();
                PlacementList.Children.Clear();
                _choices.Clear();
                var choices = new List<(string Label, CastPlacementMode Mode, string Monitor)>
                {
                    ("A window", CastPlacementMode.Window, "")
                };
                foreach (var monitor in settings.Monitors)
                    choices.Add(($"{monitor.Name}, full screen", CastPlacementMode.Fullscreen, monitor.Id));
                if (settings.Monitors.Count > 1)
                    choices.Add(("Across every monitor", CastPlacementMode.AllMonitors, ""));
                foreach (var (label, mode, monitor) in choices)
                {
                    var button = new RadioButton
                    {
                        Content = label, Foreground = (Brush)FindResource("TextPrimary"),
                        FontSize = 14, Margin = new Thickness(0, 5, 0, 0)
                    };
                    button.Checked += (_, _) =>
                    {
                        if (!_rendering) SettingsChanged?.Invoke(s => s with { Placement = s.Placement with
                            { Mode = mode, MonitorId = mode == CastPlacementMode.Fullscreen ? monitor : s.Placement.MonitorId } });
                    };
                    _choices.Add((button, mode, monitor));
                    PlacementList.Children.Add(button);
                }
            }
            foreach (var (button, mode, monitor) in _choices)
                button.IsChecked = mode == settings.Placement.Mode &&
                    (mode != CastPlacementMode.Fullscreen || monitor == settings.Placement.MonitorId);

        }
        finally { _rendering = false; }
    }

    private void QualityChanged(object sender, RoutedPropertyChangedEventArgs<double> e)
    {
        if (_rendering || QualityLabel == null) return;
        var quality = (int)e.NewValue;
        QualityLabel.Text = $"Quality {quality} — smooth to sharp";
        SettingsChanged?.Invoke(s => s with { Quality = quality });
    }
    private void AudioChanged(object sender, RoutedEventArgs e)
    {
        if (!_rendering) SettingsChanged?.Invoke(s => s with { Audio = AudioCheck.IsChecked == true });
    }
    private void StopClicked(object sender, RoutedEventArgs e) => StopRequested?.Invoke();
}
