using System;
using System.IO;
using System.Linq;
using System.Collections.Generic;
using System.Collections.ObjectModel;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Media;
using Mesh.Core;

namespace Mesh.App;

public partial class SharedFoldersControl : UserControl
{
    private Action<bool>? _setSharing;
    private bool _sharing;
    private readonly ObservableCollection<FileSystemInfo> _localFiles = new();
    private FileSystemWatcher? _localWatcher;

    public SharedFoldersControl()
    {
        InitializeComponent();
        LocalFileList.ItemsSource = _localFiles;
        Loaded += (_, _) => StartLocalWatcher();
        Unloaded += (_, _) => { _localWatcher?.Dispose(); _localWatcher = null; };
    }

    public void RefreshLocalFolder()
    {
        _localWatcher?.Dispose();
        _localWatcher = null;
        StartLocalWatcher();
    }

    public void SetLanguage(bool russian)
    {
        NameHeading.Text = russian ? "Имя" : "Name";
        ModifiedHeading.Text = russian ? "Дата изменения" : "Modified";
        ShareButton.Content = russian ? "Расшарить" : "Share";
        LocalEmpty.Text = russian ? "Папка пуста." : "Folder is empty.";
    }

    private void StartLocalWatcher()
    {
        try
        {
            var root = SharedFolder.OpenLocalInDocuments((Window.GetWindow(this) as MainWindow)?.LocalDeviceName ?? Environment.MachineName);
            LocalFolderButton.Content = "../" + Path.GetFileName(root);
            RefreshLocalFiles(root);
            if (_localWatcher != null) return;
            _localWatcher = new FileSystemWatcher(root)
            {
                NotifyFilter = NotifyFilters.FileName | NotifyFilters.DirectoryName | NotifyFilters.LastWrite,
                EnableRaisingEvents = true
            };
            _localWatcher.Created += (_, _) => Dispatcher.BeginInvoke(() => RefreshLocalFiles(root));
            _localWatcher.Deleted += (_, _) => Dispatcher.BeginInvoke(() => RefreshLocalFiles(root));
            _localWatcher.Renamed += (_, _) => Dispatcher.BeginInvoke(() => RefreshLocalFiles(root));
            _localWatcher.Changed += (_, _) => Dispatcher.BeginInvoke(() => RefreshLocalFiles(root));
        }
        catch (Exception ex) { DebugLog.Write("Shared folder watcher: " + ex); }
    }

    private void RefreshLocalFiles(string root)
    {
        try
        {
            var files = new DirectoryInfo(root).EnumerateFileSystemInfos()
                .OrderByDescending(f => (f.Attributes & FileAttributes.Directory) != 0)
                .ThenBy(f => f.Name, StringComparer.OrdinalIgnoreCase).ToList();
            _localFiles.Clear();
            foreach (var file in files) _localFiles.Add(file);
            LocalEmpty.Visibility = files.Count == 0 ? Visibility.Visible : Visibility.Collapsed;
        }
        catch (Exception ex) { DebugLog.Write("Shared folder list: " + ex); }
    }

    private static FileSystemInfo? FileAt(DependencyObject? source)
    {
        while (source != null && source is not ListBoxItem) source = VisualTreeHelper.GetParent(source);
        return (source as ListBoxItem)?.DataContext as FileSystemInfo;
    }

    private void LocalFile_DoubleClick(object sender, MouseButtonEventArgs e)
    {
        var file = FileAt(e.OriginalSource as DependencyObject);
        if (file == null) return;
        try { System.Diagnostics.Process.Start(new System.Diagnostics.ProcessStartInfo(file.FullName) { UseShellExecute = true }); }
        catch (Exception ex) { ShowError(ex.Message); }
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

    private static async Task<List<ExplorerEntry>> LocalEntriesAsync(ExplorerStore store, string root)
    {
        var entries = new List<ExplorerEntry>();
        while (true)
        {
            var reply = await store.ExecuteAsync(new ExplorerPacket(Op: ExplorerOp.List, Path: root, Offset: entries.Count));
            if (reply.Error.Length != 0) throw new IOException(reply.Error);
            if (reply.Entries == null || reply.Entries.Count == 0) break;
            entries.AddRange(reply.Entries);
            if (entries.Count >= reply.Size) break;
        }
        return entries;
    }

    private async Task ConfirmDeleteAllAsync()
    {
        var host = DialogHost;
        if (host == null) return;
        string root;
        List<ExplorerEntry> entries;
        try
        {
            root = SharedFolder.OpenLocalInDocuments((Window.GetWindow(this) as MainWindow)?.LocalDeviceName ?? Environment.MachineName);
            using var store = new ExplorerStore(new[] { root });
            entries = await LocalEntriesAsync(store, root);
            if (entries.Count == 0) { ShowError("Shared folder is already empty."); return; }
        }
        catch (Exception ex) { ShowError(ex.Message); return; }
        var dialog = new DarkDialog(host, "Delete all?",
            $"Delete {entries.Count} {(entries.Count == 1 ? "item" : "items")} in ../{Path.GetFileName(root)} and its contents? This cannot be undone.",
            "Delete all", "Cancel");
        dialog.NegativeClicked += dialog.Close;
        dialog.PositiveClicked += async () =>
        {
            dialog.SetPositive("Deleting…", false);
            var deleted = 0;
            try
            {
                using var store = new ExplorerStore(new[] { root });
                foreach (var entry in entries)
                {
                    var reply = await store.ExecuteAsync(new ExplorerPacket(Op: ExplorerOp.Delete,
                        Path: entry.Path, Size: entry.Directory ? 1 : 0, Version: entry.Version));
                    if (reply.Error.Length != 0) throw new IOException(reply.Error);
                    deleted++;
                }
                dialog.Close();
            }
            catch (Exception ex)
            {
                dialog.Close();
                ShowError($"Deleted {deleted} of {entries.Count} items. {ex.Message}");
            }
            RefreshLocalFiles(root);
        };
        dialog.Show();
    }

    private void LocalFile_RightClick(object sender, MouseButtonEventArgs e)
    {
        var file = FileAt(e.OriginalSource as DependencyObject);
        if (file == null) return;
        var menu = new ContextMenu();
        menu.SetResourceReference(Control.BackgroundProperty, "BgCard");
        menu.SetResourceReference(Control.ForegroundProperty, "TextPrimary");
        menu.SetResourceReference(Control.BorderBrushProperty, "Divider");
        var style = (Style)FindResource("SharedMenuItem");
        var rename = new MenuItem { Header = "Rename", Style = style };
        var delete = new MenuItem { Header = "Delete", Style = style };
        var deleteAll = new MenuItem { Header = "Delete all", Style = style };
        rename.Click += (_, _) => Rename(file);
        delete.Click += (_, _) => Delete(file);
        deleteAll.Click += async (_, _) => await ConfirmDeleteAllAsync();
        menu.Items.Add(rename);
        menu.Items.Add(delete);
        menu.Items.Add(deleteAll);
        menu.PlacementTarget = LocalFileList;
        menu.IsOpen = true;
        e.Handled = true;
    }

    private Panel? DialogHost => (Window.GetWindow(this) as MainWindow)?.DialogLayer;

    private void ShowError(string message)
    {
        var host = DialogHost;
        if (host == null) { DebugLog.Write("Shared folder: " + message); return; }
        var dialog = new DarkDialog(host, "Shared", message, "OK", null);
        dialog.PositiveClicked += dialog.Close;
        dialog.Show();
    }

    private void Rename(FileSystemInfo file)
    {
        var host = DialogHost;
        if (host == null) return;
        var dialog = new DarkDialog(host, "Rename", "", "Save", "Cancel", file.Name);
        dialog.NegativeClicked += dialog.Close;
        dialog.PositiveClicked += () =>
        {
            var name = dialog.Input?.Text.Trim() ?? "";
            if (name.Length == 0 || name is "." or ".." ||
                name.IndexOfAny(Path.GetInvalidFileNameChars()) >= 0)
            { ShowError("Enter a valid file name."); return; }
            var target = Path.Combine(Path.GetDirectoryName(file.FullName) ?? "", name);
            try
            {
                if (File.Exists(target) || Directory.Exists(target))
                    throw new IOException("A file with this name already exists.");
                if (file is DirectoryInfo) Directory.Move(file.FullName, target);
                else File.Move(file.FullName, target);
                dialog.Close();
            }
            catch (Exception ex) { ShowError(ex.Message); }
        };
        dialog.Show();
    }

    private void Delete(FileSystemInfo file)
    {
        var host = DialogHost;
        if (host == null) return;
        var dialog = new DarkDialog(host, "Delete " + file.Name + "?", "This cannot be undone.", "Delete", "Cancel");
        dialog.NegativeClicked += dialog.Close;
        dialog.PositiveClicked += () =>
        {
            try
            {
                if (file is DirectoryInfo) Directory.Delete(file.FullName, true);
                else File.Delete(file.FullName);
                dialog.Close();
            }
            catch (Exception ex) { ShowError(ex.Message); }
        };
        dialog.Show();
    }

    internal void Bind(ExplorerEndpoint? remote, string peerId, string peerName, MeshDriveManager drives,
        bool sharing, Action<bool> setSharing)
    {
        _sharing = sharing;
        _setSharing = setSharing;
        ShareButton.IsChecked = sharing;
    }

    private void ShareButton_Click(object sender, RoutedEventArgs e)
    {
        try { _setSharing?.Invoke(ShareButton.IsChecked == true); }
        catch (Exception ex) { ShareButton.IsChecked = _sharing; ShowError(ex.Message); }
    }

    public void Activate() => StartLocalWatcher();
}
