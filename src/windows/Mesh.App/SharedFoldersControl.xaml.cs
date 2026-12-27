using System;
using System.IO;
using System.Windows;
using System.Windows.Controls;
using Mesh.Core;

namespace Mesh.App;

public partial class SharedFoldersControl : UserControl
{
    private Action<bool>? _setSharing;
    private Action? _requestSharing;
    private string? _receivedDrive;
    private bool _sharing;
    private bool _russian;
    private bool _remoteOnline;
    private MeshDriveManager? _drives;
    private string? _peerId;
    private string? _peerName;

    public SharedFoldersControl()
    {
        InitializeComponent();
        Loaded += (_, _) => RefreshLocalFolder();
    }

    public void RefreshLocalFolder()
    {
        try
        {
            var root = SharedFolder.OpenLocalInDocuments((Window.GetWindow(this) as MainWindow)?.LocalDeviceName ?? Environment.MachineName);
            LocalFolderButton.Content = "../" + Path.GetFileName(root);
        }
        catch (Exception ex) { DebugLog.Write("Shared folder: " + ex); }
    }

    public void SetLanguage(bool russian)
    {
        _russian = russian;
        OfferHeading.Text = russian ? "Предоставить общий доступ" : "Share your folder";
        ReceiveHeading.Text = russian ? "Получить общий доступ" : "Access their folder";
        ShareButton.Content = russian ? "Расшарить" : "Share";
        RequestFolderButton.Content = russian ? "Запросить общий доступ" : "Request access";
        LocalFolderButton.ToolTip = russian ? "Открыть общую папку в проводнике" : "Open shared folder in File Explorer";
        ReceivedFolderButton.ToolTip = russian ? "Открыть полученную папку в проводнике" : "Open received folder in File Explorer";
        UpdateRemoteStatus();
    }

    private void OpenLocalFolder_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            var root = SharedFolder.OpenLocalInDocuments((Window.GetWindow(this) as MainWindow)?.LocalDeviceName ?? Environment.MachineName);
            System.Diagnostics.Process.Start(new System.Diagnostics.ProcessStartInfo(root) { UseShellExecute = true });
        }
        catch (Exception ex) { ShowError(ex.Message); }
    }

    private void ShowError(string message)
    {
        var host = (Window.GetWindow(this) as MainWindow)?.DialogLayer;
        if (host == null) { DebugLog.Write("Shared folder: " + message); return; }
        var dialog = new DarkDialog(host, _russian ? "Общая папка" : "Shared", message, _russian ? "ОК" : "OK", null);
        dialog.PositiveClicked += dialog.Close;
        dialog.Show();
    }

    internal void Bind(ExplorerEndpoint? remote, string peerId, string peerName, MeshDriveManager drives,
        bool sharing, bool granted, bool online, Action<bool> setSharing, Action requestSharing)
    {
        _sharing = sharing;
        _drives = drives;
        _peerId = peerId;
        _peerName = peerName;
        _setSharing = setSharing;
        _requestSharing = requestSharing;
        ShareButton.IsChecked = sharing;
        _receivedDrive = drives.LetterFor(peerId);
        RequestFolderButton.Visibility = granted ? Visibility.Collapsed : Visibility.Visible;
        ReceivedFolderButton.Visibility = granted ? Visibility.Visible : Visibility.Collapsed;
        ReceivedFolderButton.Content = _receivedDrive == null ? "../" + SharedFolder.FolderName(peerName) : _receivedDrive + "\\ (" + SharedFolder.FolderName(peerName) + ")";
        _remoteOnline = online;
        UpdateRemoteStatus();
    }

    private void UpdateRemoteStatus()
    {
        RemoteStatus.SetResourceReference(System.Windows.Shapes.Shape.FillProperty, _remoteOnline ? "StatusOnline" : "ActionNegative");
        RemoteStatus.ToolTip = _remoteOnline
            ? (_russian ? "Удалённая папка доступна" : "Remote folder online")
            : (_russian ? "Удалённая папка не в сети" : "Remote folder offline");
    }

    private void RequestFolder_Click(object sender, RoutedEventArgs e) => _requestSharing?.Invoke();

    private async void OpenReceivedFolder_Click(object sender, RoutedEventArgs e)
    {
        var peer = _peerId;
        var name = _peerName;
        var drives = _drives;
        ReceivedFolderButton.IsEnabled = false;
        try
        {
            if (!_remoteOnline || peer == null || drives == null)
                throw new IOException(_russian ? "Удалённая папка не в сети." : "Remote folder offline.");
            var drive = await drives.ConnectAsync(peer, name);
            if (_peerId != peer || !_remoteOnline) return;
            _receivedDrive = drive;
            ReceivedFolderButton.Content = drive + "\\ (" + SharedFolder.FolderName(name ?? peer) + ")";
            System.Diagnostics.Process.Start(new System.Diagnostics.ProcessStartInfo(drive + "\\") { UseShellExecute = true });
        }
        catch (Exception ex) { DebugLog.Write("Open shared folder: " + ex); ShowError(ex.Message); }
        finally { ReceivedFolderButton.IsEnabled = true; }
    }

    private void ShareButton_Click(object sender, RoutedEventArgs e)
    {
        try { _setSharing?.Invoke(ShareButton.IsChecked == true); }
        catch (Exception ex) { ShareButton.IsChecked = _sharing; ShowError(ex.Message); }
    }

    public void Activate() => RefreshLocalFolder();
}
