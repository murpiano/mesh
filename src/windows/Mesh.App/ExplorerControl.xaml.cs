using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Text;
using System.Threading;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using Mesh.Core;
using Microsoft.Win32;

namespace Mesh.App;

public partial class ExplorerControl : UserControl
{
    public sealed record Row(ExplorerEntry Entry)
    {
        public string Kind => Entry.Directory ? "Folder" : "File";
        public string Size => Entry.Directory ? "" : FormatSize(Entry.Size);
        public string Modified => DateTimeOffset.FromUnixTimeMilliseconds(Entry.Modified).ToLocalTime().ToString("g");
    }
    private ExplorerEndpoint? _remote, _local;
    private ExplorerEndpoint? Current => LocalChoice.IsChecked == true ? _local : _remote;
    private string _remotePath = "", _localPath = "", _parent = "";
    private ExplorerEndpoint? _clipboardSource;
    private ExplorerEntry[] _clipboard = Array.Empty<ExplorerEntry>();
    private bool _cut;
    private long _lastProgress;
    private int _bindingVersion;
    private string _bindingKey = "", _hostName = "connected device";
    private bool _sharedFolder;
    private CancellationTokenSource? _operation;
    private string Folder { get => LocalChoice.IsChecked == true ? _localPath : _remotePath; set { if (LocalChoice.IsChecked == true) _localPath = value; else _remotePath = value; } }
    public ExplorerControl()
    {
        InitializeComponent();
        IsVisibleChanged += (_, _) => { if (!IsVisible) _operation?.Cancel(); };
    }
    public void Bind(ExplorerEndpoint? remote, ExplorerEndpoint local, string peerName, string? hint = null,
        bool sharedFolder = false, string bindingKey = "", string hostName = "connected device")
    {
        if (ReferenceEquals(_remote, remote) && _local != null && _bindingKey == bindingKey) return;
        var peerChanged = _bindingKey != bindingKey || !Equals(RemoteChoice.Content, peerName);
        _bindingKey = bindingKey; _hostName = hostName; _sharedFolder = sharedFolder;
        if (peerChanged) _remotePath = "";
        var version = ++_bindingVersion;
        _operation?.Cancel(); _remote = remote; _local = local;
        _clipboard = Array.Empty<ExplorerEntry>(); _clipboardSource = null;
        RemoteChoice.Content = peerName;
        if (LocalChoice.IsChecked != true) { FileList.ItemsSource = null; PathBox.Text = _remotePath; }
        if (IsVisible) _ = ReloadWhenIdle(version);
        else if (hint != null) StatusText.Text = hint;
    }
    public void Activate() { if (_local != null && _operation == null) _ = Run(async token => await Load(Folder, token)); }
    private async Task ReloadWhenIdle(int version)
    {
        while (_operation != null && version == _bindingVersion) await Task.Delay(25);
        if (IsVisible && version == _bindingVersion) await Run(token => Load(Folder, token));
    }
    private async Task Run(Func<CancellationToken, Task> action)
    {
        if (_operation != null) return;
        using var operation = new CancellationTokenSource(); _operation = operation;
        Actions.IsEnabled = false; FileList.IsEnabled = false; RemoteChoice.IsEnabled = LocalChoice.IsEnabled = false;
        CancelButton.Visibility = Visibility.Visible; StatusText.Text = "Working...";
        try { await action(operation.Token); }
        catch (OperationCanceledException) { StatusText.Text = "Stopped. Completed items are kept; refresh to check the last operation."; }
        catch (Exception ex) { PathBox.Text = Folder; StatusText.Text = ex.Message; }
        finally
        {
            if (ReferenceEquals(_operation, operation)) _operation = null;
            Actions.IsEnabled = true; FileList.IsEnabled = true; RemoteChoice.IsEnabled = LocalChoice.IsEnabled = true;
            CancelButton.Visibility = Visibility.Collapsed;
            if (StatusText.Text == "Working...") StatusText.Text = "Ready.";
        }
    }
    private ExplorerEndpoint RequireCurrent() => Current ?? throw new IOException("Connect to this device and update Mesh on both devices to open the shared folder.");
    private async Task Load(string path, CancellationToken token)
    {
        var version = _bindingVersion;
        var result = await ExplorerFiles.ListAsync(RequireCurrent(), path, token);
        if (_sharedFolder && LocalChoice.IsChecked != true && path.Length == 0)
        {
            if (result.Entries.Count != 1 || !result.Entries[0].Directory)
                throw new IOException("The shared folder is unavailable. Reconnect and refresh.");
            result = await ExplorerFiles.ListAsync(RequireCurrent(), result.Entries[0].Path, token);
        }
        token.ThrowIfCancellationRequested();
        if (version != _bindingVersion) throw new OperationCanceledException();
        Folder = result.Path; _parent = result.Parent; PathBox.Text = result.Path;
        FileList.ItemsSource = result.Entries.Select(e => new Row(e)).ToArray();
        UpButton.IsEnabled = _sharedFolder && LocalChoice.IsChecked != true ? _parent.Length > 0 : Folder.Length > 0;
        var location = _sharedFolder && LocalChoice.IsChecked != true ? $"Stored on {_hostName}. " : "";
        StatusText.Text = location + (result.Entries.Count == 0 ? "Folder is empty. Use Upload or New folder." : $"{result.Entries.Count} items · Ctrl+C / Ctrl+X, choose a folder, Ctrl+V");
    }
    private ExplorerEntry[] Selected() => FileList.SelectedItems.Cast<Row>().Select(r => r.Entry).ToArray();
    private ExplorerEntry One() => Selected().Length == 1 ? Selected()[0] : throw new IOException("Select one file or folder.");
    private void SourceChanged(object sender, RoutedEventArgs e) { if (StatusText != null && _local != null) _ = Run(token => Load(Folder, token)); }
    private void UpClicked(object sender, RoutedEventArgs e) => _ = Run(token => Load(_parent, token));
    private void RefreshClicked(object sender, RoutedEventArgs e) => _ = Run(token => Load(Folder, token));
    private void GoClicked(object sender, RoutedEventArgs e) => _ = Run(token => Load(PathBox.Text.Trim(), token));
    private void PathKeyDown(object sender, KeyEventArgs e) { if (e.Key == Key.Enter) { GoClicked(sender, e); e.Handled = true; } }
    private void OpenClicked(object sender, MouseButtonEventArgs e) => OpenSelection();
    private void OpenSelection() => _ = Run(async token => { var item = One(); if (item.Directory) await Load(item.Path, token); else await Edit(item, token); });
    private void ListKeyDown(object sender, KeyEventArgs e)
    {
        if (e.Key == Key.Enter) { OpenSelection(); e.Handled = true; }
        else if (e.Key == Key.Delete) { DeleteClicked(sender, e); e.Handled = true; }
        else if (e.Key == Key.F2) { RenameClicked(sender, e); e.Handled = true; }
        else if (Keyboard.Modifiers == ModifierKeys.Control)
        { if (e.Key == Key.C) { Clipboard(false); e.Handled = true; } else if (e.Key == Key.X) { Clipboard(true); e.Handled = true; } else if (e.Key == Key.V) { PasteClicked(sender, e); e.Handled = true; } }
    }
    private void CancelClicked(object sender, RoutedEventArgs e) => _operation?.Cancel();
    private void Clipboard(bool cut)
    {
        _clipboard = Selected(); if (_clipboard.Length == 0) { StatusText.Text = "Select files or folders first."; return; }
        _clipboardSource = Current; _cut = cut; StatusText.Text = $"{_clipboard.Length} items ready to {(cut ? "move" : "copy")}. Choose a destination folder, then Paste.";
    }
    private void CopyClicked(object sender, RoutedEventArgs e) => Clipboard(false);
    private void CutClicked(object sender, RoutedEventArgs e) => Clipboard(true);
    private void PasteClicked(object sender, RoutedEventArgs e) => _ = Run(async token =>
    {
        if (_clipboardSource == null || _clipboard.Length == 0) throw new IOException("Copy or cut files first.");
        var target = RequireCurrent();
        foreach (var item in _clipboard) await ExplorerFiles.CopyAsync(_clipboardSource, item, target, Folder, Replace, Progress, token, move: _cut);
        if (_cut) _clipboard = Array.Empty<ExplorerEntry>();
        await Load(Folder, token); StatusText.Text = "Transfer complete.";
    });
    private Task<bool> Replace(ExplorerEntry item) => Dispatcher.InvokeAsync(() => Confirm($"Replace ‘{item.Name}’?", "The existing file will be replaced after the transfer completes.")).Task;
    private void Progress(string name, long done, long size)
    {
        var now = Environment.TickCount64;
        if (now - _lastProgress < 100 && done != size) return;
        _lastProgress = now;
        Dispatcher.InvokeAsync(() => StatusText.Text = $"{name} · {FormatSize(done)} / {FormatSize(size)}");
    }
    private void NewFolderClicked(object sender, RoutedEventArgs e) => _ = Run(async token =>
    {
        if (NameAction("New folder", "New folder", name => RequireCurrent().RequestAsync(new(Op: ExplorerOp.Mkdir, Path: Folder, Target: name), token))) await Load(Folder, token);
    });
    private void NewFileClicked(object sender, RoutedEventArgs e) => _ = Run(async token =>
    {
        if (NameAction("New file", "New file.txt", async name =>
        {
            using var input = new MemoryStream();
            await ExplorerFiles.WriteAsync(RequireCurrent(), Folder, name, 0, "missing", input, token: token);
        })) await Load(Folder, token);
    });
    private void RenameClicked(object sender, RoutedEventArgs e) => _ = Run(async token =>
    {
        var item = One();
        if (NameAction("Rename", item.Name, name => RequireCurrent().RequestAsync(new(Op: ExplorerOp.Rename, Path: item.Path, Target: name, Version: item.Version), token))) await Load(Folder, token);
    });
    private void DeleteClicked(object sender, RoutedEventArgs e) => _ = Run(async token =>
    {
        var items = Selected(); if (items.Length == 0) throw new IOException("Select files or folders first.");
        if (!Confirm($"Delete {items.Length} selected items?", "Folders and their contents will be permanently deleted.")) { StatusText.Text = "Deletion cancelled."; return; }
        foreach (var item in items) await RequireCurrent().RequestAsync(new(Op: ExplorerOp.Delete, Path: item.Path, Size: item.Directory ? 1 : 0, Version: item.Version), token);
        await Load(Folder, token);
    });
    private void EditClicked(object sender, RoutedEventArgs e) => _ = Run(token => Edit(One(), token));
    private async Task Edit(ExplorerEntry item, CancellationToken token)
    {
        if (item.Directory) throw new IOException("Choose a text file.");
        var endpoint = RequireCurrent(); var text = ExplorerFiles.DecodeText(await ExplorerFiles.ReadAllAsync(endpoint, item, token));
        new ExplorerTextWindow(endpoint, item, Folder, text) { Owner = Window.GetWindow(this) }.ShowDialog();
        await Load(Folder, token);
    }
    private void UploadClicked(object sender, RoutedEventArgs e)
    {
        var picker = new OpenFileDialog { Multiselect = true, Title = "Upload files" }; if (picker.ShowDialog(Window.GetWindow(this)) != true) return;
        _ = Run(async token =>
        {
            var target = RequireCurrent(); var listing = await ExplorerFiles.ListAsync(target, Folder, token);
            foreach (var path in picker.FileNames)
            {
                var info = new FileInfo(path); var existing = listing.Entries.FirstOrDefault(f => f.Name == info.Name);
                if (existing != null && !await Replace(existing)) throw new OperationCanceledException();
                await using var file = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.Read);
                await ExplorerFiles.WriteAsync(target, Folder, info.Name, file.Length, existing?.Version ?? "missing", file, done => Progress(info.Name, done, file.Length), token);
            }
            await Load(Folder, token); StatusText.Text = "Upload complete.";
        });
    }
    private void DownloadClicked(object sender, RoutedEventArgs e)
    {
        var items = Selected(); if (items.Length == 0) { StatusText.Text = "Select files or folders first."; return; }
        var picker = new OpenFolderDialog { Title = "Download to folder" }; if (picker.ShowDialog(Window.GetWindow(this)) != true) return;
        _ = Run(async token => { foreach (var item in items) await ExplorerFiles.CopyAsync(RequireCurrent(), item, _local!, picker.FolderName, Replace, Progress, token); StatusText.Text = "Download complete."; });
    }
    private bool Confirm(string title, string message) => MessageBox.Show(Window.GetWindow(this), message, title, MessageBoxButton.YesNo, MessageBoxImage.Question) == MessageBoxResult.Yes;
    private bool NameAction(string title, string value, Func<string, Task> save)
    {
        var dialog = new Window { Owner = Window.GetWindow(this), Title = title, Width = 390, Height = 235, ResizeMode = ResizeMode.NoResize, WindowStartupLocation = WindowStartupLocation.CenterOwner, Background = (System.Windows.Media.Brush)FindResource("BgPopup") };
        var panel = new StackPanel { Margin = new Thickness(16) };
        panel.Children.Add(new TextBlock { Text = "Name", Foreground = (System.Windows.Media.Brush)FindResource("TextPrimary") });
        var input = new TextBox { Text = value, Style = (Style)FindResource("DarkTextBox"), Margin = new Thickness(0, 10, 0, 6) }; panel.Children.Add(input);
        var error = new TextBlock { Foreground = (System.Windows.Media.Brush)FindResource("TextPrimary"), TextWrapping = TextWrapping.Wrap }; panel.Children.Add(error);
        var actions = new StackPanel { Orientation = Orientation.Horizontal };
        var okay = new Button { Content = "Save", Style = (Style)FindResource("TextButton"), IsDefault = true };
        var cancel = new Button { Content = "Cancel", Style = okay.Style, IsCancel = true };
        actions.Children.Add(okay); actions.Children.Add(cancel); panel.Children.Add(actions);
        bool busy = false;
        dialog.Closing += (_, e) => { if (busy) e.Cancel = true; };
        okay.Click += async (_, _) =>
        {
            if (string.IsNullOrWhiteSpace(input.Text)) { error.Text = "Enter a name."; return; }
            busy = true; okay.IsEnabled = cancel.IsEnabled = input.IsEnabled = false; error.Text = "Saving...";
            try { await save(input.Text); busy = false; dialog.DialogResult = true; }
            catch (Exception ex) { error.Text = ex.Message; }
            finally { busy = false; okay.IsEnabled = cancel.IsEnabled = input.IsEnabled = true; }
        };
        dialog.Content = panel; dialog.Loaded += (_, _) => { input.Focus(); input.SelectAll(); };
        return dialog.ShowDialog() == true;
    }
    public static string FormatSize(long bytes) => bytes >= 1L << 30 ? $"{bytes / (double)(1L << 30):F1} GiB" : bytes >= 1 << 20 ? $"{bytes / (double)(1 << 20):F1} MiB" : bytes >= 1024 ? $"{bytes / 1024.0:F1} KiB" : $"{bytes} B";
}
