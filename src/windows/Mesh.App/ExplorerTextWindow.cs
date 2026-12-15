using System;
using System.IO;
using System.Text;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;
using Mesh.Core;

namespace Mesh.App;

public sealed class ExplorerTextWindow : Window
{
    public ExplorerTextWindow(ExplorerEndpoint endpoint, ExplorerEntry entry, string folder, string original)
    {
        Title = entry.Name; Width = 760; Height = 560; MinWidth = 360; MinHeight = 280;
        WindowStartupLocation = WindowStartupLocation.CenterOwner;
        Background = (Brush)Application.Current.FindResource("BgScreen");
        var layout = new DockPanel { Margin = new Thickness(12) };
        var actions = new StackPanel { Orientation = Orientation.Horizontal };
        DockPanel.SetDock(actions, Dock.Bottom); layout.Children.Add(actions);
        var save = new Button { Content = "Save", Style = (Style)Application.Current.FindResource("TextButton") };
        var cancel = new Button { Content = "Cancel", Style = save.Style };
        var status = new TextBlock { Foreground = (Brush)Application.Current.FindResource("TextSecondary"), TextWrapping = TextWrapping.Wrap, Margin = new Thickness(8), VerticalAlignment = VerticalAlignment.Center };
        actions.Children.Add(save); actions.Children.Add(cancel); actions.Children.Add(status);
        var text = new TextBox { Text = original, AcceptsReturn = true, AcceptsTab = true, Style = (Style)Application.Current.FindResource("DarkTextBox"),
            VerticalScrollBarVisibility = ScrollBarVisibility.Auto, HorizontalScrollBarVisibility = ScrollBarVisibility.Auto, UndoLimit = 100 };
        layout.Children.Add(text); Content = layout;
        bool saved = false, busy = false;
        cancel.Click += (_, _) => Close();
        Closing += (_, e) =>
        {
            if (busy) { e.Cancel = true; return; }
            if (!saved && text.Text != original && MessageBox.Show(this, "Discard unsaved changes?", "Close editor", MessageBoxButton.YesNo) != MessageBoxResult.Yes) e.Cancel = true;
        };
        save.Click += async (_, _) =>
        {
            busy = true; save.IsEnabled = cancel.IsEnabled = text.IsEnabled = false; status.Text = "Saving...";
            try
            {
                var bytes = Encoding.UTF8.GetBytes(text.Text);
                if (bytes.Length > ExplorerFiles.TextLimit) throw new IOException("Text editor supports files up to 1 MiB.");
                using var input = new MemoryStream(bytes);
                await ExplorerFiles.WriteAsync(endpoint, folder, entry.Name, bytes.Length, entry.Version, input);
                saved = true; busy = false; DialogResult = true;
            }
            catch (Exception ex) { status.Text = ex.Message; }
            finally { busy = false; save.IsEnabled = cancel.IsEnabled = text.IsEnabled = true; }
        };
    }
}
