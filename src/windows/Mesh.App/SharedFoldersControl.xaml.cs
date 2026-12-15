using System;
using System.IO;
using System.Linq;
using System.Threading;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Controls;
using Mesh.Core;

namespace Mesh.App;

public partial class SharedFoldersControl : UserControl
{
    private ExplorerEndpoint? _remote;
    private string _peerId = "";
    private MeshDriveManager? _drives;
    private CancellationTokenSource? _loading;

    public SharedFoldersControl() => InitializeComponent();

    internal void Bind(ExplorerEndpoint? remote, string peerId, string peerName, MeshDriveManager drives)
    {
        if (ReferenceEquals(_remote, remote) && _peerId == peerId) return;
        _loading?.Cancel();
        _loading = null;
        _remote = remote;
        _peerId = peerId;
        _drives = drives;
        FolderName.Text = "Mesh";
        RefreshState();
        if (remote != null && IsVisible) _ = LoadAsync();
    }

    public void Activate()
    {
        RefreshState();
        if (_remote != null) _ = LoadAsync();
    }

    private void RefreshState()
    {
        var drive = _drives?.LetterFor(_peerId);
        FolderRow.Visibility = _remote != null || drive != null ? Visibility.Visible : Visibility.Collapsed;
        EmptyText.Visibility = FolderRow.Visibility == Visibility.Visible ? Visibility.Collapsed : Visibility.Visible;
        EmptyText.Text = "Подключитесь к телефону";
        PinButton.Content = drive == null ? "Подключить сетевой диск" : "Отключить диск " + drive;
        PinButton.IsEnabled = drive != null || _remote != null;
        StatusText.Text = drive == null ? "" : _remote == null
            ? "Телефон вне сети. Диск останется в Проводнике и откроется после подключения."
            : "Диск " + drive + " подключён к телефону.";
    }

    private async Task LoadAsync()
    {
        if (_remote == null || _loading != null) return;
        var remote = _remote;
        _loading = new CancellationTokenSource();
        var token = _loading.Token;
        try
        {
            var roots = await ExplorerFiles.ListAsync(remote, "", token);
            if (token.IsCancellationRequested || !ReferenceEquals(_remote, remote)) return;
            var root = roots.Entries.FirstOrDefault(e => e.Directory && e.Name.Equals("Mesh", StringComparison.OrdinalIgnoreCase));
            if (root == null) { FolderRow.Visibility = Visibility.Collapsed; EmptyText.Visibility = Visibility.Visible; EmptyText.Text = "Папка Mesh недоступна на телефоне"; }
            else FolderName.Text = root.Name;
        }
        catch (OperationCanceledException) { }
        catch (Exception ex) { StatusText.Text = "Папки недоступны: " + ex.Message; }
        finally
        {
            if (!token.IsCancellationRequested) { _loading.Dispose(); _loading = null; }
        }
    }

    private async void PinButton_Click(object sender, RoutedEventArgs e)
    {
        if (_drives == null || _peerId.Length == 0) return;
        PinButton.IsEnabled = false;
        try
        {
            var drive = _drives.LetterFor(_peerId);
            if (drive == null)
            {
                if (_remote == null) throw new IOException("Подключите телефон к Mesh.");
                StatusText.Text = "Windows подключает сетевой диск…";
                drive = await _drives.ConnectAsync(_peerId);
                System.Diagnostics.Process.Start(new System.Diagnostics.ProcessStartInfo("explorer.exe", drive + "\\")
                    { UseShellExecute = true });
            }
            else await _drives.DisconnectAsync(_peerId);
            RefreshState();
        }
        catch (Exception ex) { StatusText.Text = ex.Message; }
        finally { PinButton.IsEnabled = true; }
    }
}
