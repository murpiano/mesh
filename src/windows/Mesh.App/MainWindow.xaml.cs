using System;
using System.Collections.Generic;
using System.Collections.ObjectModel;
using System.ComponentModel;
using System.IO;
using System.Linq;
using System.Net.NetworkInformation;
using System.Runtime.InteropServices;
using System.Security.Cryptography.X509Certificates;
using System.Threading;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Interop;
using System.Windows.Media;
using System.Windows.Threading;
using Mesh.Core;
using Microsoft.Web.WebView2.Core;
using RikRealization.ClassicCast.Media;
using Forms = System.Windows.Forms;

namespace Mesh.App;

/// <summary>
/// The desktop app, laid out 1:1 like the Android app: a Devices page (status dot, name, state;
/// click a paired device to open it, right-click for Connect/Disconnect/Unpair) and one device
/// page at a time (header with back arrow and connection status, chat and explorer sections).
/// Only one connection is ever live; it is chosen on the Devices page.
/// </summary>
public partial class MainWindow : Window, IPairingPrompt
{
    private static readonly string MeshDir = MeshApp.DataDir;
    private readonly string _pairedDevicesPath = Path.Combine(MeshDir, "paired_devices.json");
    private readonly string _blockedDevicesPath = Path.Combine(MeshDir, "blocked_devices.json");
    private readonly string _chatDbPath = Path.Combine(MeshDir, "chat_history.db");

    /// <summary>Chat message texts longer than this are neither stored nor sent. Shared with the
    /// phone app through Mesh.Core, so both ends draw the line in the same place.</summary>
    private const int MaxChatTextLength = MeshMessage.MaxTextChars;

    /// <summary>Delays between UI-level trusted-reconnect attempts after a session drops.</summary>
    private static readonly TimeSpan[] MeshReconnectBackoff =
    {
        TimeSpan.FromSeconds(1), TimeSpan.FromSeconds(2), TimeSpan.FromSeconds(4),
        TimeSpan.FromSeconds(8), TimeSpan.FromSeconds(16), TimeSpan.FromSeconds(30)
    };

    /// <summary>
    /// Symmetry break for background reconnects: only the side whose device UUID sorts lower
    /// (ordinal) dials out; the other side waits for that incoming connection on its accept loop.
    /// The waiting side still dials as a liveness fallback, but only after this grace period and
    /// then at <see cref="PassiveReconnectInterval"/>, so it never runs in lockstep with the dialer.
    /// </summary>
    private static readonly TimeSpan PassiveReconnectGrace = TimeSpan.FromSeconds(120);
    /// <summary>Deliberately not a multiple of the dialer's 30 s cap, so the two schedules drift apart.</summary>
    private static readonly TimeSpan PassiveReconnectInterval = TimeSpan.FromSeconds(45);

    /// <summary>
    /// A session that dies before living this long is "the same flapping episode" as whatever
    /// came before it, not a fresh problem: the reconnect loop must keep escalating backoff
    /// instead of resetting to the 1 s rung every time, or a peer that connects and immediately
    /// drops (bad Wi-Fi, a NAT/Doze hiccup) causes an endless storm of 1 s reconnect attempts
    /// that never slows down. Below the heartbeat interval, so a session that received even one
    /// heartbeat counts as having actually worked for a while.
    /// </summary>
    private static readonly TimeSpan FlapResetThreshold = TimeSpan.FromSeconds(15);

    private enum ReconnectAttemptResult { Reconnected, Failed, TrustLost }

    /// <summary>The connection status shown on a device page: stripe color plus its label.
    /// Same four states and colors as the Android app.</summary>
    private enum ConnectionStatus { Connected, Disconnected, Unpaired, Offline, Available }

    private enum Section { Chat, Cast, Explorer }

    private MeshDiscovery _discovery = new();
    private readonly DispatcherTimer _networkRefreshTimer = new() { Interval = TimeSpan.FromSeconds(1) };
    private readonly DispatcherTimer _castStateTimer = new() { Interval = TimeSpan.FromSeconds(5) };
    private readonly DispatcherTimer _trustProbeTimer = new() { Interval = TimeSpan.FromSeconds(30) };
    private readonly Dictionary<string, DateTimeOffset> _trustProbeAfter = new();
    // Live mDNS presence, keyed by uuid. Source of truth for "is this device online right now";
    // merged with PairedDeviceStore (on disk) into _deviceRows, the unified list the UI binds to.
    private readonly Dictionary<string, DiscoveredDevice> _discovered = new();
    private readonly Dictionary<string, DiscoveredDevice> _castDiscovered = new();
    private IReadOnlyList<string> _lanHosts = Array.Empty<string>();
    private CancellationTokenSource? _lanScan;
    private readonly ObservableCollection<DeviceRow> _deviceRows = new();
    private readonly Dictionary<string, DateTimeOffset> _driveAutoDialAfter = new();
    // The Settings page's blacklist, same "replace, don't mutate" convention as _deviceRows.
    private readonly ObservableCollection<BlockedDevice> _blockedRows = new();
    private readonly X509Certificate2 _identity;
    private readonly string _selfUuid;
    private readonly string _deviceNamePath = Path.Combine(MeshDir, "device_name.txt");
    private string _selfName = Environment.MachineName + MeshApp.DeviceNameSuffix;
    private bool _deviceNameSaved;
    private readonly string _themePath = Path.Combine(MeshDir, "theme.txt");
    private readonly string _languagePath = Path.Combine(MeshDir, "language.txt");
    private string _theme = "dark";
    private string _language = "en";
    internal string LocalDeviceName => _selfName;
    private readonly PairingListener _listener;
    private readonly CancellationTokenSource _shutdown = new();
    private ExplorerPeer? _explorerPeer;
    private readonly MeshDriveManager _drives = new();
    private readonly ShareAccessStore _sharing = new(MeshDir);
    private readonly HashSet<string> _shareStatePeers = new();
    private readonly MeshDriveRefreshMonitor _driveRefresh;
    private MeshWebDavBridge? _webDav;
    private Forms.NotifyIcon? _trayIcon;
    private bool _exitRequested;
    private ClipboardPeer? _clipboardPeer;
    private ControlPeer? _controlPeer;
    private volatile bool _remoteControlAllowed;
    private readonly SemaphoreSlim _remoteControlPromptGate = new(1, 1);
    private readonly ExplorerStore _localExplorerStore = new();
    private ExplorerEndpoint? _localExplorer;

    private readonly DarkPopup _popup;
    private readonly DispatcherTimer _toastTimer = new() { Interval = TimeSpan.FromSeconds(2) };
    private readonly DispatcherTimer _clipboardStatusTimer = new() { Interval = TimeSpan.FromSeconds(3) };
    private readonly DispatcherTimer _castInlineOverlayTimer = new() { Interval = TimeSpan.FromSeconds(1) };
    private Point? _castInlinePointer;
    private (CastStartMessage Message, string PeerUuid, string PeerName, MeshSession Session)? _pendingInboundCast;
    private readonly Dictionary<string, string> _knownPeerPlatforms = new();

    // The device page currently shown, if any — independent of which single peer is actually
    // connected right now (_meshPeerUuid/_meshSession). The page shows that peer's persisted chat
    // regardless of connection state; Send is only enabled while that peer is the connected one.
    private string? _openPeerUuid;
    private readonly ObservableCollection<ChatRowVm> _chatRows = new();
    // The device row / chat message whose popup is open, highlighted until it closes.
    private string? _highlightedDeviceUuid;
    private string? _highlightedMsgId;
    // The bubble holding a text selection, so a click elsewhere can drop it.
    private TextBox? _selectionBubble;
    // The one cast this PC is currently receiving, if any. One at a time, like the session.
    private CastSession? _castSession;
    private CastPlaybackControls CastControlsPanel => InlinePlaybackControls;
    private readonly Dictionary<string, int> _castDirections = new();
    private readonly Dictionary<string, CastSettings> _receiveCastDrafts = new();
    private bool _renderingCastDirection;
    private string? _outboundCastId;
    private bool _outboundMediaActive;
    private CancellationTokenSource? _outboundCastStop;
    private readonly SemaphoreSlim _outboundCastMediaGate = new(1, 1);
    private CastSettings? _outboundCastSettings;
    private IReadOnlyList<CastMonitor>? _outboundReceiverMonitors;
    private string? _outboundReceiverMonitorId;
    private bool _outboundRendering;
    private MirroringSession? _googleCastMirror;
    private CastSettings? _googleCastAppliedSettings;
    private Task? _googleCastStartTask;
    private Task? _googleCastReconfigureTask;
    private CancellationTokenSource? _googleCastLaunch;
    private CancellationTokenSource? _googleCastReconfigureCancel;
    private DiscoveredDevice? _googleCastRoute;
    private string? _googleCastRouteId;
    private string? _googleCastTargetUuid;
    private DateTimeOffset _googleCastStartedAt;
    private bool _googleCastConfirmed;
    private bool _googleCastStopping;
    private bool _googleCastReconfiguring;
    private int _googleCastSettingsVersion;
    private string? _googleCastError;
    private readonly DispatcherTimer _googleCastStatsTimer = new() { Interval = TimeSpan.FromSeconds(1) };
    private readonly DispatcherTimer _googleCastSettingsTimer = new() { Interval = TimeSpan.FromMilliseconds(450) };

    // All pairing work is marshalled onto the UI thread, so a plain flag is enough to keep
    // a double-click or an incoming connection from racing an attempt already in flight.
    private bool _pairingInFlight;

    // The persistent post-pairing channel to the (single) connected peer, plus what we need to
    // re-establish it. Only touched on the UI thread.
    private MeshSession? _meshSession;
    private string? _meshPeerUuid;
    private string? _meshPeerName;
    private (string Ip, int Port) _meshPeerEndpoint = ("", 0);
    // The session the (single) running reconnect loop is currently trying to replace; null when no
    // loop is running. Tracking the instance instead of a plain "in flight" flag lets a newer
    // session's disconnect retarget a loop that was started for an older, since-replaced session.
    private MeshSession? _meshReconnectTarget;
    // A dead session whose peer no longer passes the trust check: retrying can never succeed, so
    // it is left alone until the user re-pairs (which replaces it).
    private MeshSession? _meshTrustLostSession;
    // Set by Disconnect; blocks the reconnect loop from restarting until the user connects again
    // (manually, or by accepting an incoming pairing). Cleared whenever a session actually
    // attaches, so a later real drop still reconnects normally.
    private bool _userDisconnected;
    // When the current/most recent session was attached, so the reconnect loop can tell a quick
    // flap (reset nothing — keep escalating) from a session that actually ran for a while (reset
    // backoff — this is a fresh problem). See FlapResetThreshold.
    private DateTimeOffset _meshSessionAttachedAt = DateTimeOffset.MinValue;
    // uuid of the row currently mid-Pair/Connect (manual, UI-driven only), so its State column
    // shows "Connecting". Automatic background reconnects don't touch this.
    private string? _connectingUuid;
    // Dialer side, first-time pairing only: the "Connecting..." dialog for the attempt in flight.
    // EnterPinAsync (called deep inside RunAsync) closes it and asks for the code instead.
    private DarkDialog? _pendingConnectingDialog;
    // Listener side only: the PIN confirm dialog for the pairing attempt currently in flight,
    // kept open (showing "Connecting") after Allow is clicked instead of closing immediately, so
    // the user sees it is still waiting on the dialer. Closed once HandleIncomingAsync's RunAsync
    // call actually finishes.
    private DarkDialog? _pendingConfirmDialog;
    // Listener side only: the incoming PairingSession currently in flight, so a Cancel click on
    // the "Connecting" confirm dialog (after the user already clicked Allow) can abort it by
    // closing the socket — RunAsync's own exception handling turns that into a PairingFailed
    // outcome instead of crashing.
    private PairingSession? _pendingIncomingSession;
    // Dialer side only: the outgoing PairingSession currently in flight, so a Cancel click on
    // the "Connecting..." dialog can abort it by closing the socket, same mechanism as
    // _pendingIncomingSession on the listener side.
    private PairingSession? _pendingDialerSession;

    /// <summary>One row bound by <c>ChatBubbleTemplate</c>: the stored message, whether we sent
    /// it (right-aligned) or the peer did (left-aligned), and whether its popup is open.</summary>
    private sealed class ChatRowVm : INotifyPropertyChanged
    {
        private bool _isHighlighted;

        public ChatRowVm(ChatMessage message, bool isOwn, string peerUuid, bool isHighlighted)
        {
            Message = message;
            IsOwn = isOwn;
            PeerUuid = peerUuid;
            _isHighlighted = isHighlighted;
        }

        public ChatMessage Message { get; }
        public bool IsOwn { get; }
        public string PeerUuid { get; }

        public bool IsHighlighted
        {
            get => _isHighlighted;
            set
            {
                if (_isHighlighted == value) return;
                _isHighlighted = value;
                PropertyChanged?.Invoke(this, new PropertyChangedEventArgs(nameof(IsHighlighted)));
            }
        }

        public event PropertyChangedEventHandler? PropertyChanged;
    }

    public MainWindow()
    {
        InitializeComponent();
        if (File.Exists(_themePath) && File.ReadAllText(_themePath).Trim() == "light") _theme = "light";
        if (File.Exists(_languagePath) && File.ReadAllText(_languagePath).Trim() == "ru") _language = "ru";
        ApplyTheme();
        ApplyLanguage();
        _driveRefresh = new MeshDriveRefreshMonitor(_drives);
        try { AppStartupSettings.Apply(_drives.HasMappings); }
        catch (Exception ex) { DebugLog.Write("Startup setting: " + ex); }
        Title = MeshApp.Name;
        InlinePlaybackControls.SettingsChanged += SendCastSettings;
        InlinePlaybackControls.RotateRequested += () =>
        {
            CastInlineRotation.Angle = (CastInlineRotation.Angle + 90) % 360;
        };
        _castInlineOverlayTimer.Tick += (_, _) =>
        {
            _castInlineOverlayTimer.Stop();
            if (InlinePlaybackControls.IsMenuOpen) _castInlineOverlayTimer.Start();
            else CastInlineOverlay.Visibility = Visibility.Collapsed;
        };
        DeviceListBox.ItemsSource = _deviceRows;
        BlockedListBox.ItemsSource = _blockedRows;
        ChatListBox.ItemsSource = _chatRows;
        _popup = new DarkPopup(PopupLayer);
        _toastTimer.Tick += (_, _) =>
        {
            _toastTimer.Stop();
            Toast.Visibility = Visibility.Collapsed;
        };
        _clipboardStatusTimer.Tick += (_, _) =>
        {
            _clipboardStatusTimer.Stop();
            ClipboardStatusText.Text = "";
        };
        _googleCastStatsTimer.Tick += GoogleCastStatsTick;
        _castStateTimer.Tick += (_, _) => SendCastState();
        _googleCastSettingsTimer.Tick += (_, _) =>
        {
            _googleCastSettingsTimer.Stop();
            if (!_googleCastReconfiguring && !_googleCastStopping && _googleCastMirror != null)
                _googleCastReconfigureTask = ReconfigureGoogleCastAsync();
        };

        // Loaded once and cached for the window's lifetime.
        _identity = IdentityStore.LoadOrCreate(Path.Combine(MeshDir, "identity.pfx"));
        _selfUuid = DeviceIdentity.GetOrCreateUuid(Path.Combine(MeshDir, "device_id.txt"));
        if (File.Exists(_deviceNamePath))
        {
            var saved = File.ReadAllText(_deviceNamePath).Trim();
            if (saved.Length is > 0 and <= 64 && !saved.Any(char.IsControl)) _selfName = saved;
        }
        try { SharedFolder.OpenLocalInDocuments(_selfName); }
        catch (Exception ex) { DebugLog.Write("Local shared folder: " + ex); }
        DeviceNameBox.Text = _selfName;

        // Port 0: the OS picks a free ephemeral port; that actual port is what we advertise.
        _listener = PairingListener.Open(59330);
        try { _webDav = new MeshWebDavBridge(uuid => _meshPeerUuid == uuid &&
            _meshSession?.State == MeshSessionState.Connected && _sharing.Remote(uuid) ? _explorerPeer?.Remote : null); }
        catch (Exception ex) { DebugLog.Write("WebDAV listener failed: " + ex); }
        _ = ListenLoopAsync();
        StartDiscovery();
        _castStateTimer.Start();
        _trustProbeTimer.Tick += (_, _) =>
        {
            foreach (var device in _discovered.Values.ToArray()) ScheduleTrustProbe(device);
        };
        _trustProbeTimer.Start();
        _networkRefreshTimer.Tick += (_, _) =>
        {
            _networkRefreshTimer.Stop();
            _discovery.Dispose();
            _discovery = new MeshDiscovery();
            _discovered.Clear();
            _castDiscovered.Clear();
            _lanHosts = Array.Empty<string>();
            RebuildDeviceRows();
            StartDiscovery();
        };
        NetworkChange.NetworkAddressChanged += OnNetworkAddressChanged;

        var trayMenu = new Forms.ContextMenuStrip();
        trayMenu.Items.Add("Открыть Mesh", null, (_, _) => Dispatcher.Invoke(RestoreFromTray));
        var trayStopCast = trayMenu.Items.Add("Остановить трансляцию", null, (_, _) =>
            Dispatcher.InvokeAsync(() =>
            {
                if (_googleCastRouteId != null) _ = StopGoogleCastMirrorAsync();
                else if (_outboundCastId != null) StopOutboundCast("Stopped on this PC.");
            }));
        var trayExit = trayMenu.Items.Add("Выход", null, (_, _) => Dispatcher.InvokeAsync(ExitFromTray));
        trayMenu.Opening += (_, _) =>
        {
            var casting = _googleCastRouteId != null || _outboundCastId != null;
            trayStopCast.Enabled = casting;
            trayExit.Text = casting ? "Выход и остановка трансляции" : "Выход";
        };
        _trayIcon = new Forms.NotifyIcon
        {
            Icon = System.Drawing.Icon.ExtractAssociatedIcon(Environment.ProcessPath!) ?? System.Drawing.SystemIcons.Application,
            Text = MeshApp.Name,
            ContextMenuStrip = trayMenu,
            Visible = true
        };
        _trayIcon.DoubleClick += (_, _) => Dispatcher.Invoke(RestoreFromTray);

        SourceInitialized += (_, _) => ApplyDarkTitleBar();
        Loaded += OnWindowLoaded;
        Closing += (_, args) =>
        {
            if (_exitRequested) return;
            args.Cancel = true;
            Hide();
            ShowInTaskbar = false;
            if (_googleCastRouteId != null || _outboundCastId != null)
                _trayIcon?.ShowBalloonTip(2500, MeshApp.Name,
                    "Трансляция продолжается. Остановить её можно через значок Mesh в трее.", Forms.ToolTipIcon.Info);
        };
        Closed += OnWindowClosed;
    }

    private void RestoreFromTray()
    {
        ShowInTaskbar = true;
        Show();
        WindowState = WindowState.Normal;
        Activate();
    }

    private async void ExitFromTray()
    {
        await StopGoogleCastMirrorAsync();
        _exitRequested = true;
        Close();
    }

    private void OnNetworkAddressChanged(object? sender, EventArgs e) =>
        Dispatcher.InvokeAsync(() =>
        {
            _networkRefreshTimer.Stop();
            _networkRefreshTimer.Start();
        });

    private async void OnWindowLoaded(object sender, RoutedEventArgs e)
    {
        RebuildDeviceRows(); // show already-paired devices immediately, even before mDNS finds any
        foreach (var paired in PairedDeviceStore.Load(_pairedDevicesPath))
            if (_drives.LetterFor(paired.Uuid) != null)
                _drives.SetDisplayName(paired.Uuid, paired.Name);
        try { await AuthorshipWeb.EnsureCoreWebView2Async(); }
        catch (Exception ex) { ShowAuthorshipFallback(ex); }
    }

    /// <summary>Not part of the app: diagnostics only. The Android app dropped its status line
    /// too — the device table already shows the connection state — so failures go to the log.</summary>
    private static void SetStatus(string text) => DebugLog.Write($"status: {text}");

    // Navigation ------------------------------------------------------------------------

    /// <summary>Shows a paired device's page — plain navigation, replacing the Devices page.
    /// Only one device page is ever open; see <see cref="OpenDevicesPage"/> to go back.</summary>
    private void OpenDevicePage(string uuid, string name)
    {
        _popup.Dismiss();
        if (_openPeerUuid != uuid) _googleCastError = null;
        _openPeerUuid = uuid;
        DeviceNameText.Text = name;
        DevicesPage.Visibility = Visibility.Collapsed;
        SettingsPage.Visibility = Visibility.Collapsed;
        DevicePage.Visibility = Visibility.Visible;
        var paired = _deviceRows.FirstOrDefault(r => r.Uuid == uuid)?.IsPaired == true;
        ChatSectionTab.Opacity = paired ? 1 : 0.4;
        ExplorerSectionTab.Opacity = paired ? 1 : 0.4;
        ChatInputBox.Clear();
        CastTechnologySelect.SelectedIndex = _deviceRows.FirstOrDefault(r => r.Uuid == uuid)?.GoogleCastRouteId != null
            ? 1 : 0;
        SelectSection(paired ? Section.Chat : Section.Cast);
        ReloadChat(uuid);
        RefreshDevicePageState();
        RefreshCastSection();
    }

    private void OpenDevicesPage()
    {
        // A popup belongs to the page it was opened on; leaving the page closes it.
        _popup.Dismiss();
        _openPeerUuid = null;
        _chatRows.Clear();
        DevicePage.Visibility = Visibility.Collapsed;
        SettingsPage.Visibility = Visibility.Collapsed;
        DevicesPage.Visibility = Visibility.Visible;
    }

    /// <summary>The gear: the Settings page, which so far holds the blacklist.</summary>
    private void OpenSettingsPage()
    {
        _popup.Dismiss();
        RebuildBlockedRows();
        RefreshStartupOption();
        SettingsPage.Visibility = Visibility.Visible;
    }

    private void RefreshStartupOption()
    {
        var pinned = _drives.HasMappings;
        LaunchAtStartupCheckBox.IsChecked = AppStartupSettings.Enabled || pinned;
        LaunchAtStartupCheckBox.IsEnabled = !pinned;
        StartupInfo.Visibility = pinned ? Visibility.Visible : Visibility.Collapsed;
        StartupInfo.Text = _language == "ru"
            ? "Включено, пока закреплён сетевой диск."
            : "Enabled while a network drive is pinned.";
    }

    private void LaunchAtStartup_Click(object sender, RoutedEventArgs e)
    {
        try { AppStartupSettings.SetEnabled(LaunchAtStartupCheckBox.IsChecked == true, _drives.HasMappings); }
        catch (Exception ex)
        {
            DebugLog.Write("Startup setting: " + ex);
            StartupInfo.Text = _language == "ru" ? "Не удалось сохранить настройку." : "Could not save setting.";
            StartupInfo.Visibility = Visibility.Visible;
            LaunchAtStartupCheckBox.IsChecked = AppStartupSettings.Enabled || _drives.HasMappings;
        }
    }

    private void CloseSettings_Click(object sender, RoutedEventArgs e) => SettingsPage.Visibility = Visibility.Collapsed;
    private void LanguageRu_Click(object sender, RoutedEventArgs e) => SetLanguage("ru");
    private void LanguageEn_Click(object sender, RoutedEventArgs e) => SetLanguage("en");
    private void ThemeDark_Click(object sender, RoutedEventArgs e) => SetTheme("dark");
    private void ThemeLight_Click(object sender, RoutedEventArgs e) => SetTheme("light");

    private void SetLanguage(string value)
    {
        _language = value;
        Directory.CreateDirectory(MeshDir);
        File.WriteAllText(_languagePath, value);
        ApplyLanguage();
        RebuildDeviceRows();
    }

    private void ApplyLanguage()
    {
        var ru = _language == "ru";
        SettingsHeading.Text = ru ? "Настройки" : "Settings";
        DeviceNameLabel.Text = ru ? "Имя устройства" : "Device name";
        SaveDeviceNameButton.Content = _deviceNameSaved ? (ru ? "Сохранено ✓" : "Saved ✓")
            : (ru ? "Сохранить" : "Save");
        if (_deviceNameSaved) DeviceNameError.Text = ru ? "Имя устройства сохранено." : "Device name saved.";
        LanguageLabel.Text = ru ? "Язык" : "Language";
        ThemeLabel.Text = ru ? "Тема" : "Theme";
        SystemHeading.Text = ru ? "Система" : "System";
        LaunchAtStartupCheckBox.Content = ru ? "Запускать вместе с Windows" : "Launch at startup";
        ThemeDark.Content = ru ? "Тёмная" : "Dark";
        ThemeLight.Content = ru ? "Светлая" : "Light";
        CloseSettingsButton.Content = ru ? "Закрыть" : "Close";
        BlacklistHeading.Text = ru ? "Чёрный список" : "Blacklist";
        NoBlockedDevicesText.Text = ru ? "Нет заблокированных устройств." : "No blocked devices.";
        ChatSectionLabel.Text = ru ? "чат" : "chat";
        ExplorerSectionLabel.Text = ru ? "общая папка" : "shared";
        CastSectionLabel.Text = ru ? "трансляция" : "cast";
        DevicesHeading.Text = ru ? "Устройства" : "Devices";
        DevicesStatusHeading.Text = ru ? "Статус" : "Status";
        DevicesNameHeading.Text = ru ? "Имя" : "Name";
        DevicesStateHeading.Text = ru ? "Состояние" : "State";
        ExplorerSection.SetLanguage(ru);
        DeviceRow.UseRussian = ru;
        OutboundAudioCheck.Content = ru ? "Звук" : "Sound";
        LanguageRu.Tag = ru ? "active" : null;
        LanguageEn.Tag = ru ? null : "active";
    }

    private void SetTheme(string value)
    {
        _theme = value;
        Directory.CreateDirectory(MeshDir);
        File.WriteAllText(_themePath, value);
        ApplyTheme();
    }

    private void ApplyTheme()
    {
        var light = _theme == "light";
        var colors = new Dictionary<string, (string dark, string light)>
        {
            ["BgScreen"] = ("#0C2036", "#F3EDDF"), ["BgHeader"] = ("#193553", "#E0D5C3"),
            ["BgCard"] = ("#1D3B59", "#FFFDF8"), ["BgBubblePeer"] = ("#1D3B59", "#FFFDF8"),
            ["BgBubbleSelf"] = ("#2B5275", "#E8DFD0"),
            ["BgBubblePeerHover"] = ("#2B5275", "#D3C3A9"), ["BgBubbleSelfHover"] = ("#365F82", "#D3C3A9"),
            ["BgHover"] = ("#2B5275", "#D3C3A9"),
            ["BgPressed"] = ("#365F82", "#D3C3A9"), ["BgPopup"] = ("#193553", "#FFFDF8"),
            ["BgPopupItemPressed"] = ("#2B5275", "#D3C3A9"), ["BgMdnsError"] = ("#3A1F1D", "#F8E2DF"),
            ["Divider"] = ("#3A617C", "#B7A88F"), ["DividerPopup"] = ("#3A617C", "#B7A88F"),
            ["TextPrimary"] = ("#F5FAFF", "#152B3C"), ["TextSecondary"] = ("#ADC5D8", "#5E6870"),
            ["TextMuted"] = ("#D2E1ED", "#3B4B56"), ["StatusOnline"] = ("#55D49B", "#22815D"),
            ["StatusOfflineRing"] = ("#8299AA", "#8D968F"),
            ["ActionPositive"] = ("#55D49B", "#22815D"), ["ActionNegative"] = ("#FF453A", "#C44743"),
            ["ConnConnected"] = ("#55D49B", "#22815D"), ["ConnDisconnected"] = ("#ADC5D8", "#5E6870"),
            ["ConnUnpaired"] = ("#FF7771", "#C44743"), ["ConnOffline"] = ("#8299AA", "#8D968F"),
            ["ToggleTrackOff"] = ("#36566F", "#B7A88F"),
            ["BgSelectedActive"] = ("#276380", "#C9E5E8")
        };
        foreach (var (key, pair) in colors)
            Application.Current.Resources[key] = new SolidColorBrush(
                (Color)ColorConverter.ConvertFromString(light ? pair.light : pair.dark));
        ThemeDark.Tag = light ? null : "active";
        ThemeLight.Tag = light ? "active" : null;
        RefreshDevicePageState();
    }

    private void AuthorshipBadge_Click(object sender, RoutedEventArgs e) =>
        System.Diagnostics.Process.Start(new System.Diagnostics.ProcessStartInfo("https://github.com/murpiano") { UseShellExecute = true });

    private void AuthorshipWeb_Initialized(object sender, CoreWebView2InitializationCompletedEventArgs e)
    {
        if (!e.IsSuccess)
        {
            ShowAuthorshipFallback(e.InitializationException);
            return;
        }
        AuthorshipWeb.CoreWebView2.Settings.AreDefaultContextMenusEnabled = false;
        AuthorshipWeb.CoreWebView2.Settings.IsStatusBarEnabled = false;
        AuthorshipWeb.CoreWebView2.NavigationStarting += (_, args) =>
        {
            if (args.Uri != "https://github.com/murpiano") return;
            args.Cancel = true;
            System.Diagnostics.Process.Start(new System.Diagnostics.ProcessStartInfo(args.Uri) { UseShellExecute = true });
        };
        AuthorshipWeb.CoreWebView2.NewWindowRequested += (_, args) =>
        {
            args.Handled = true;
            if (args.Uri == "https://github.com/murpiano")
                System.Diagnostics.Process.Start(new System.Diagnostics.ProcessStartInfo(args.Uri) { UseShellExecute = true });
        };
        try
        {
            using var stream = typeof(MainWindow).Assembly.GetManifestResourceStream(
                "Mesh.App.Resources.signature-pointer.html")
                ?? throw new IOException("Embedded authorship badge is missing.");
            using var reader = new StreamReader(stream);
            AuthorshipWeb.CoreWebView2.NavigateToString(reader.ReadToEnd());
        }
        catch (Exception ex) { ShowAuthorshipFallback(ex); }
    }

    private void ShowAuthorshipFallback(Exception? ex)
    {
        DebugLog.Write("Authorship WebView: " + ex);
        AuthorshipWeb.Visibility = Visibility.Collapsed;
        AuthorshipFallback.Visibility = Visibility.Visible;
    }

    private void GearButton_Click(object sender, RoutedEventArgs e) => OpenSettingsPage();

    private void DeviceNameBox_TextChanged(object sender, TextChangedEventArgs e)
    {
        if (SaveDeviceNameButton == null) return;
        _deviceNameSaved = false;
        SaveDeviceNameButton.IsEnabled = DeviceNameBox.Text.Trim() != _selfName;
        SaveDeviceNameButton.Content = _language == "ru" ? "Сохранить" : "Save";
        if (DeviceNameError != null) DeviceNameError.Text = "";
    }

    private void SaveDeviceName_Click(object sender, RoutedEventArgs e)
    {
        var name = DeviceNameBox.Text.Trim();
        if (name.Length is < 1 or > 64 || name.Any(char.IsControl))
        {
            DeviceNameError.Text = "Enter a device name up to 64 characters.";
            return;
        }
        try
        {
            SharedFolder.OpenLocalInDocuments(name, _selfName);
            Directory.CreateDirectory(MeshDir);
            File.WriteAllText(_deviceNamePath, name);
            _selfName = name;
            ExplorerSection.RefreshLocalFolder();
            if (_meshPeerUuid is { } peer && _meshSession?.State == MeshSessionState.Connected)
                SetSharing(peer, _sharing.Own(peer));
            _discovery.UpdateAdvertisement(_selfUuid, name, "windows", _listener.Port);
            _deviceNameSaved = true;
            SaveDeviceNameButton.IsEnabled = false;
            SaveDeviceNameButton.Content = _language == "ru" ? "Сохранено ✓" : "Saved ✓";
            DeviceNameError.Foreground = Brush("ActionPositive");
            DeviceNameError.Text = _language == "ru" ? "Имя устройства сохранено." : "Device name saved.";
        }
        catch (Exception ex) { DeviceNameError.Foreground = Brush("ActionNegative"); DeviceNameError.Text = ex.Message; }
    }

    private void MeshTitle_Click(object sender, RoutedEventArgs e) => OpenDevicesPage();

    private void BackButton_Click(object sender, RoutedEventArgs e) => OpenDevicesPage();

    private void ChatSectionTab_Click(object sender, RoutedEventArgs e) => SelectSection(Section.Chat);

    private void ExplorerSectionTab_Click(object sender, RoutedEventArgs e) => SelectSection(Section.Explorer);

    private void CastSectionTab_Click(object sender, RoutedEventArgs e) => SelectSection(Section.Cast);

    /// <summary>The active section tab reads as a darker patch with brighter text — no underline.</summary>
    private void SelectSection(Section section)
    {
        if (section != Section.Cast && _openPeerUuid != null &&
            _deviceRows.FirstOrDefault(r => r.Uuid == _openPeerUuid)?.IsPaired != true)
        {
            if (!_openPeerUuid.StartsWith("lan:", StringComparison.Ordinal)) ShowToast("Connect with Mesh");
            return;
        }
        _popup.Dismiss();
        ChatSection.Visibility = section == Section.Chat ? Visibility.Visible : Visibility.Collapsed;
        CastSection.Visibility = section == Section.Cast ? Visibility.Visible : Visibility.Collapsed;
        ExplorerSection.Visibility = section == Section.Explorer ? Visibility.Visible : Visibility.Collapsed;
        // Tag, not Background: the style's pointer triggers would lose to a background set here.
        ChatSectionTab.Tag = section == Section.Chat ? "active" : null;
        CastSectionTab.Tag = section == Section.Cast ? "active" : null;
        ExplorerSectionTab.Tag = section == Section.Explorer ? "active" : null;
        ChatSectionLabel.SetResourceReference(TextBlock.ForegroundProperty, section == Section.Chat ? "TextPrimary" : "TextSecondary");
        CastSectionLabel.SetResourceReference(TextBlock.ForegroundProperty, section == Section.Cast ? "TextPrimary" : "TextSecondary");
        ExplorerSectionLabel.SetResourceReference(TextBlock.ForegroundProperty, section == Section.Explorer ? "TextPrimary" : "TextSecondary");
        if (section == Section.Chat) ScrollChatToEnd();
        if (section == Section.Explorer)
        {
            BindExplorer();
            ExplorerSection.Activate();
        }
    }

    /// <summary>Esc drops a text selection and an open popup, and once nothing is open goes back
    /// to the Devices page — the desktop counterpart of the Android Back button.</summary>
    private void Window_PreviewKeyDown(object sender, KeyEventArgs e)
    {
        if (e.Key != Key.Escape || DialogLayer.Children.Count > 0) return;
        var hadSelection = _selectionBubble != null;
        ClearChatSelection();
        if (_popup.IsOpen) _popup.Dismiss();
        else if (hadSelection) { /* the selection was what Esc closed */ }
        else if (_openPeerUuid != null || SettingsPage.Visibility == Visibility.Visible) OpenDevicesPage();
        else return;
        e.Handled = true;
    }

    /// <summary>A click anywhere outside the open popup closes it and still goes through, so
    /// clicking another message or device opens that one's popup in the same click. The mouse
    /// "back" side button goes back to the Devices page.</summary>
    private void Window_PreviewMouseDown(object sender, MouseButtonEventArgs e)
    {
        if (e.ChangedButton == MouseButton.XButton1 && DialogLayer.Children.Count == 0 &&
            (_openPeerUuid != null || SettingsPage.Visibility == Visibility.Visible))
        {
            OpenDevicesPage();
            e.Handled = true;
            return;
        }
        var source = e.OriginalSource as DependencyObject;
        if (_popup.IsOpen && !_popup.IsInside(source)) _popup.Dismiss();
        // Any click that is neither on the selected message itself nor inside the popup it opened
        // ends the selection: another message, the empty chat space, a button, the header.
        if (_selectionBubble != null && !_popup.IsInside(source) && !IsWithin(source, _selectionBubble))
        {
            ClearChatSelection();
        }
    }

    private void ShowToast(string text)
    {
        ToastText.Text = text;
        Toast.Visibility = Visibility.Visible;
        _toastTimer.Stop();
        _toastTimer.Start();
    }

    // Devices page ------------------------------------------------------------------------

    /// <summary>Opens a paired device's page. An unpaired device has no chat to show yet — its
    /// popup (right-click) is how it gets paired.</summary>
    private void DeviceRow_Click(object sender, RoutedEventArgs e)
    {
        if (sender is not FrameworkElement { DataContext: DeviceRow row } ||
            (!row.IsPaired && !row.HasCastOption)) return;
        OpenDevicePage(row.Uuid, row.Name);
    }

    private void DeviceState_DropDownClosed(object sender, EventArgs e)
    {
        if (sender is not ComboBox { DataContext: DeviceRow row } selector ||
            selector.SelectedItem is not string selected || selected == row.StateLabel) return;
        if (row.IsConnecting) { _pendingDialerSession?.Dispose(); return; }
        HandleDeviceAction(selected == row.ConnectedStateLabel ? "Connect" : "Disconnect", row);
    }

    /// <summary>The row's 0/1 switch: flicking it on connects (pairing first if this device has
    /// never been paired), flicking it off cancels a connection still being made or drops the
    /// one that is up. The click stops here, so the row underneath does not open the device page
    /// as well.</summary>
    private void DeviceToggle_Click(object sender, RoutedEventArgs e)
    {
        if (sender is not FrameworkElement { DataContext: DeviceRow row }) return;
        e.Handled = true;
        if (row.IsConnecting)
        {
            // Closing the socket is what aborts an attempt in flight: RunAsync fails, and
            // ConnectOrPairAsync's finally clears the Connecting state and the switch with it.
            // Same mechanism as the Cancel button on the first-time pairing dialog.
            _pendingDialerSession?.Dispose();
            return;
        }
        HandleDeviceAction(row.IsConnectedNow ? "Disconnect" : "Connect", row);
    }

    private void DeviceCast_Click(object sender, RoutedEventArgs e)
    {
        if (sender is not FrameworkElement { DataContext: DeviceRow row }) return;
        e.Handled = true;
        _popup.Show(new[] { "Mesh" }, _ =>
        {
            if (_outboundCastId != null) StopOutboundCast("Stopped on this PC.");
            else StartOutboundCast(row);
        }, enabled: _ => _googleCastRouteId == null && row.SupportsCast && row.SupportsJpeg && row.IsConnectedNow,
            availableColor: (Brush)Application.Current.FindResource("TextPrimary"));
    }

    private void StartOutboundCast(DeviceRow row)
    {
        if (_meshSession?.State != MeshSessionState.Connected || _meshPeerUuid != row.Uuid) return;
        if (_googleCastRouteId != null) { ShowToast("Stop the current cast first."); return; }
        if (IsPeerSharingScreen(row.Uuid)) { ShowToast("Stop the incoming cast first."); return; }
        // Take whatever the person picked in the outbound controls before starting; only the
        // monitor list is refreshed, since screens can change between two casts.
        var monitors = OutboundMonitors();
        var selected = monitors.FirstOrDefault(m => m.IsPrimary) ?? monitors.FirstOrDefault();
        if (selected == null) { ShowToast("No display is available."); return; }
        var preset = _outboundCastSettings ?? DefaultOutboundCastSettings();
        var monitorId = preset.Placement.MonitorId;
        if (monitorId.Length == 0 || monitors.All(m => m.Id != monitorId)) monitorId = selected.Id;
        _outboundCastSettings = preset with
        {
            Placement = preset.Placement with { MonitorId = monitorId },
            Monitors = monitors
        };
        _outboundReceiverMonitors = null;
        _outboundReceiverMonitorId = null;
        _outboundCastId = Guid.NewGuid().ToString();
        _outboundMediaActive = false;
        _outboundCastStop = CancellationTokenSource.CreateLinkedTokenSource(_shutdown.Token);
        _ = _meshSession.SendAsync(new CastStartMessage(_outboundCastId));
        RefreshCastSection();
        ShowToast("Screen sharing started. The other device chooses whether to receive.");
    }

    private void StopOutboundCast(string reason)
    {
        var id = _outboundCastId;
        if (id == null) return;
        _outboundCastId = null;
        _outboundMediaActive = false;
        _outboundCastSettings = null;
        _outboundReceiverMonitors = null;
        _outboundReceiverMonitorId = null;
        _outboundCastStop?.Cancel();
        _outboundCastStop?.Dispose();
        _outboundCastStop = null;
        if (_meshSession?.State == MeshSessionState.Connected)
            _ = _meshSession.SendAsync(new CastStopMessage(id, reason));
        RebuildDeviceRows();
        RefreshCastSection();
    }

    private async void OnCastReadyReceived(CastReadyMessage message, string peerUuid, MeshSession session)
    {
        if (_outboundCastId != message.CastId || !ReferenceEquals(session, _meshSession) ||
            peerUuid != _meshPeerUuid || _outboundCastStop == null) return;
        var stop = _outboundCastStop;
        var entered = false;
        try
        {
            await _outboundCastMediaGate.WaitAsync(stop.Token);
            entered = true;
            if (_outboundCastId != message.CastId) return;
            RebuildDeviceRows();
            var fingerprint = PairedDeviceStore.Find(_pairedDevicesPath, peerUuid)?.Fingerprint
                ?? throw new IOException("Pair this device again.");
            using var channel = await CastChannel.ConnectAsync(_identity, _meshPeerEndpoint.Ip,
                message.Port, message.Token, stop.Token, expectedFingerprint: fingerprint);
            if (_outboundCastId != message.CastId) return;
            _outboundMediaActive = true;
            RebuildDeviceRows();
            RefreshCastSection();
            if (_outboundCastSettings is { } settings)
                await session.SendAsync(new CastSettingsMessage(message.CastId, settings));
            ShowToast("Sharing this PC's screen.");
            await DesktopCaster.RunAsync(channel, () => Volatile.Read(ref _outboundCastSettings), reason =>
                Dispatcher.InvokeAsync(() =>
                {
                    if (_outboundCastId != message.CastId) return;
                    UpdateOutboundCastSettings(s => s with { Audio = false });
                    ShowToast("System sound unavailable: " + reason);
                }), stop.Token);
        }
        catch (OperationCanceledException) when (stop.IsCancellationRequested) { }
        catch (Exception ex) { ShowToast("Receiver unavailable: " + ex.Message); }
        finally
        {
            if (_outboundCastId == message.CastId)
            {
                _outboundMediaActive = false;
                RebuildDeviceRows();
                RefreshCastSection();
            }
            if (entered && _outboundCastId == message.CastId)
            {
                RebuildDeviceRows();
                RefreshCastSection();
            }
            if (entered) _outboundCastMediaGate.Release();
        }
    }

    /// <summary>Right-click (the Android long-press): this device's actions, with its row
    /// highlighted until the popup closes.</summary>
    private void DeviceRow_RightClick(object sender, MouseButtonEventArgs e)
    {
        if (sender is not FrameworkElement { DataContext: DeviceRow row }) return;
        e.Handled = true;
        _popup.Show(ActionsFor(row), action => HandleDeviceAction(action, row), onDismiss: () =>
        {
            _highlightedDeviceUuid = null;
            RebuildDeviceRows();
        });
        _highlightedDeviceUuid = row.Uuid;
        RebuildDeviceRows();
    }

    /// <summary>Connecting and disconnecting live on the row's switch now, so the popup is left
    /// with what is permanent: drop the pairing, or block the device outright. A device that was
    /// never paired has no pairing to drop.</summary>
    private static IReadOnlyList<string> ActionsFor(DeviceRow row) =>
        row.IsPaired ? new[] { "Unpair", "Blacklist" } : new[] { "Blacklist" };

    private async void HandleDeviceAction(string action, DeviceRow row)
    {
        switch (action)
        {
            case "Connect" when !row.IsPaired:
                await ConnectOrPairAsync(row, isFirstTimePair: true);
                break;
            case "Connect":
                // Only one active connection at a time: drop a different connected device first.
                if (_meshSession != null && _meshPeerUuid != row.Uuid) await DisconnectCurrentSessionAsync();
                await ConnectOrPairAsync(row, isFirstTimePair: false);
                break;
            case "Disconnect":
                await DisconnectCurrentSessionAsync();
                break;
            case "Unpair":
                await UnpairDeviceAsync(row);
                break;
            case "Blacklist":
                await BlacklistDeviceAsync(row);
                break;
        }
    }

    // Device page --------------------------------------------------------------------------

    private ConnectionStatus ConnectionStatusFor(string uuid)
    {
        var row = _deviceRows.FirstOrDefault(r => r.Uuid == uuid);
        if (row == null) return ConnectionStatus.Unpaired;
        if (!row.IsPaired) return row.HasCastOption ? ConnectionStatus.Available : ConnectionStatus.Unpaired;
        if (row.IsConnectedNow) return ConnectionStatus.Connected;
        return row.IsOnline ? ConnectionStatus.Disconnected : ConnectionStatus.Offline;
    }

    /// <summary>Updates the status stripe and word, and enables Send only while the open device
    /// is the one single peer currently connected. Called from <see cref="RebuildDeviceRows"/>,
    /// which already runs after every event that could change this.</summary>
    private void RefreshDevicePageState()
    {
        if (_openPeerUuid == null) return;
        var (brushKey, label) = ConnectionStatusFor(_openPeerUuid) switch
        {
            ConnectionStatus.Connected => ("ConnConnected", "connected"),
            ConnectionStatus.Disconnected => ("ConnDisconnected", "disconnect"),
            ConnectionStatus.Available => ("ConnConnected", "available"),
            ConnectionStatus.Unpaired => ("ConnUnpaired", "unpaired"),
            _ => ("ConnOffline", "offline")
        };
        ConnectionStatusStripe.Background = label == "connected" ? Brush(brushKey) : Brushes.Transparent;
        ConnectionStatusLabel.Foreground = Brush(brushKey);
        ConnectionStatusLabel.Text = label;

        var isActive = _meshPeerUuid == _openPeerUuid && _meshSession?.State == MeshSessionState.Connected;
        ChatInputBox.IsEnabled = isActive;
        SendButton.IsEnabled = isActive;
        NotConnectedHint.Visibility = isActive ? Visibility.Collapsed : Visibility.Visible;
        if (CastSection.Visibility == Visibility.Visible) RefreshCastSection();
    }

    /// <summary>Reloads the open device page's messages from <see cref="ChatHistoryStore"/>. A
    /// no-op unless <paramref name="uuid"/> is the device whose page is open.</summary>
    private void ReloadChat(string uuid)
    {
        if (_openPeerUuid != uuid) return;
        _chatRows.Clear();
        foreach (var message in ChatHistoryStore.GetAllForPeer(_chatDbPath, uuid))
        {
            _chatRows.Add(new ChatRowVm(message, message.SenderUuid == _selfUuid, uuid,
                message.MsgId == _highlightedMsgId));
        }
        ScrollChatToEnd();
    }

    private void ScrollChatToEnd()
    {
        if (_chatRows.Count > 0) ChatListBox.ScrollIntoView(_chatRows[^1]);
    }

    /// <summary>A click on a message bubble opens its menu. A click that ended a drag-selection
    /// inside the bubble opens the selection's own Copy popup instead.</summary>
    private void ChatBubble_LeftClick(object sender, MouseButtonEventArgs e)
    {
        if (sender is not Border { DataContext: ChatRowVm row } bubble) return;
        // A drag that selected part of the text is not a click on the message: it gets the one
        // thing that makes sense for a selection, right under where it ends.
        if (bubble.Child is TextBox { SelectionLength: > 0 } text)
        {
            ShowSelectionCopy(text);
            return;
        }
        ShowBubbleMenu(row);
    }

    private void ChatBubble_RightClick(object sender, MouseButtonEventArgs e)
    {
        if (sender is not Border { DataContext: ChatRowVm row }) return;
        e.Handled = true;
        ShowBubbleMenu(row);
    }

    /// <summary>The Copy popup for a piece of selected text, placed just under the selection's
    /// last character rather than in the middle of the window.</summary>
    private void ShowSelectionCopy(TextBox text)
    {
        var selected = text.SelectedText;
        _selectionBubble = text;
        var end = text.GetRectFromCharacterIndex(text.SelectionStart + text.SelectionLength, trailingEdge: true);
        var at = text.TranslatePoint(new Point(end.X, end.Bottom + 6), PopupLayer);
        _popup.Show(new[] { "Copy" }, _ =>
        {
            try { Clipboard.SetText(selected); }
            catch (COMException ex) { SetStatus($"Clipboard is busy, try again: {ex.Message}"); }
            ClearChatSelection();
        }, at: at);
    }

    /// <summary>Drops the text selection a chat bubble is holding, if any.</summary>
    private void ClearChatSelection()
    {
        _selectionBubble?.Select(0, 0);
        _selectionBubble = null;
    }

    /// <summary>True if <paramref name="element"/> is <paramref name="ancestor"/> or sits inside
    /// it.</summary>
    private static bool IsWithin(DependencyObject? element, DependencyObject ancestor)
    {
        for (var current = element; current != null; current = VisualTreeHelper.GetParent(current))
        {
            if (ReferenceEquals(current, ancestor)) return true;
        }
        return false;
    }

    private void ShowBubbleMenu(ChatRowVm row)
    {
        var items = row.IsOwn ? new[] { "Copy", "Edit", "Delete" } : new[] { "Copy" };
        _popup.Show(items, action =>
        {
            switch (action)
            {
                case "Copy":
                    try { Clipboard.SetText(row.Message.Text); }
                    catch (COMException ex) { SetStatus($"Clipboard is busy, try again: {ex.Message}"); }
                    break;
                case "Edit":
                    ShowEditDialog(row);
                    break;
                case "Delete":
                    _ = ConfirmAndDeleteAsync(row);
                    break;
            }
        }, onDismiss: () =>
        {
            row.IsHighlighted = false;
            _highlightedMsgId = null;
        });
        row.IsHighlighted = true;
        _highlightedMsgId = row.Message.MsgId;
    }

    private void ShowEditDialog(ChatRowVm row)
    {
        var dialog = new DarkDialog(DialogLayer, "Edit message", "", "Save", "Cancel", inputText: row.Message.Text);
        dialog.PositiveClicked += () =>
        {
            var newText = dialog.Input!.Text;
            dialog.Close();
            if (!string.IsNullOrEmpty(newText) && newText != row.Message.Text)
                EditChatMessage(row.PeerUuid, row.Message.MsgId, newText);
        };
        dialog.NegativeClicked += dialog.Close;
        dialog.Show();
    }

    private async Task ConfirmAndDeleteAsync(ChatRowVm row)
    {
        var confirmed = await ShowConfirmAsync("Delete message", "Delete this message?", "Delete", "Cancel",
            CancellationToken.None);
        if (confirmed) DeleteChatMessage(row.PeerUuid, row.Message.MsgId);
    }

    private void SendButton_Click(object sender, RoutedEventArgs e) => SendFromInput();

    /// <summary>Enter sends; Shift+Enter starts a new line.</summary>
    private void ChatInputBox_PreviewKeyDown(object sender, KeyEventArgs e)
    {
        if (e.Key != Key.Enter || Keyboard.Modifiers.HasFlag(ModifierKeys.Shift)) return;
        e.Handled = true;
        SendFromInput();
    }

    private void ChatInputBox_TextChanged(object sender, TextChangedEventArgs e) =>
        ChatInputHint.Visibility = ChatInputBox.Text.Length == 0 ? Visibility.Visible : Visibility.Collapsed;

    private void SendFromInput()
    {
        var text = ChatInputBox.Text;
        if (_openPeerUuid == null || string.IsNullOrEmpty(text) || !SendButton.IsEnabled) return;
        ChatInputBox.Clear();
        SendChatMessage(_openPeerUuid, text);
    }

    // Discovery -------------------------------------------------------------------------------

    private void StartDiscovery()
    {
        MdnsErrorBanner.Visibility = Visibility.Collapsed;
        try
        {
            _discovery.Advertise(_selfUuid, _selfName, "windows", _listener.Port);
        }
        catch (MeshDiscoveryException)
        {
            ShowMdnsError();
        }
        _discovery.StartBrowsing(
            device => Dispatcher.InvokeAsync(() => OnDeviceFound(device)),
            uuid => Dispatcher.InvokeAsync(() => OnDeviceLost(uuid)),
            _ => Dispatcher.InvokeAsync(ShowMdnsError));
        _discovery.StartCastBrowsing(
            device => Dispatcher.InvokeAsync(() => OnCastFound(device)),
            uuid => Dispatcher.InvokeAsync(() => OnCastLost(uuid)),
            _ => Dispatcher.InvokeAsync(ShowMdnsError));
        _lanScan?.Cancel();
        var scan = CancellationTokenSource.CreateLinkedTokenSource(_shutdown.Token);
        _lanScan = scan;
        _ = Task.Run(async () =>
        {
            try
            {
                var hosts = await LanScanner.ScanAsync(scan.Token);
                await Dispatcher.InvokeAsync(() =>
                {
                    if (_lanScan != scan) return;
                    _lanHosts = hosts;
                    RebuildDeviceRows();
                });
            }
            catch (OperationCanceledException) { }
            catch (Exception ex) { DebugLog.Write("LAN scan: " + ex); }
            finally
            {
                await Dispatcher.InvokeAsync(() => { if (_lanScan == scan) _lanScan = null; });
                scan.Dispose();
            }
        });
    }

    private void ShowMdnsError() => MdnsErrorBanner.Visibility = Visibility.Visible;

    private void RefreshButton_Click(object sender, RoutedEventArgs e) => StartDiscovery();

    private void OnDeviceFound(DiscoveredDevice device)
    {
        if (device.Uuid == _selfUuid || LanScanner.LocalAddresses().Contains(device.IpAddress)) return;
        _discovered[device.Uuid] = device; // same peer, possibly new IP/port after a restart
        if (_drives.LetterFor(device.Uuid) != null) _drives.SetDisplayName(device.Uuid, device.Name);
        if (_meshPeerUuid == device.Uuid)
        {
            _meshPeerName = device.Name;
            if (ExplorerSection.Visibility == Visibility.Visible) BindExplorer();
        }
        RebuildDeviceRows();
        ScheduleTrustProbe(device);
        if (_drives.LetterFor(device.Uuid) == null || _pairingInFlight || _userDisconnected ||
            _meshSession?.State == MeshSessionState.Connected ||
            _driveAutoDialAfter.GetValueOrDefault(device.Uuid) > DateTimeOffset.UtcNow) return;
        var row = _deviceRows.FirstOrDefault(r => r.Uuid == device.Uuid && r.IsPaired && r.Port > 0);
        if (row == null) return;
        _driveAutoDialAfter[device.Uuid] = DateTimeOffset.UtcNow.AddSeconds(30);
        _ = AutoConnectDriveAsync(row);
    }

    private async Task AutoConnectDriveAsync(DeviceRow row)
    {
        try { await ConnectOrPairAsync(row, isFirstTimePair: false); }
        catch (Exception ex) { DebugLog.Write("Network drive automatic connect: " + ex); }
    }

    private void ScheduleTrustProbe(DiscoveredDevice device)
    {
        if (!device.SupportsTrustProbe || device.Port <= 0 ||
            PairedDeviceStore.Find(_pairedDevicesPath, device.Uuid) == null)
            return;
        var now = DateTimeOffset.UtcNow;
        if (_trustProbeAfter.GetValueOrDefault(device.Uuid) > now) return;
        _trustProbeAfter[device.Uuid] = now.AddSeconds(30);
        _ = ProbeTrustAsync(device);
    }

    private async Task ProbeTrustAsync(DiscoveredDevice device)
    {
        // Stagger both platforms so their incoming listener is not busy with an outbound probe.
        try { await Task.Delay(string.CompareOrdinal(_selfUuid, device.Uuid) < 0 ? 2_000 : 10_000, _shutdown.Token); }
        catch (OperationCanceledException) { return; }
        if (_pairingInFlight || PairedDeviceStore.Find(_pairedDevicesPath, device.Uuid) == null) return;
        _pairingInFlight = true;
        try
        {
            using var session = await PairingSession.ConnectAsync(_identity, device.IpAddress, device.Port, _shutdown.Token);
            await session.ExchangeIdentityAsync(_selfUuid, _selfName);
            await session.ExchangeManualIntentAsync(isManualConnect: false, isTrustProbe: true);
            if (session.PeerUuid != device.Uuid || !session.IsPeerTrusted(_pairedDevicesPath, device.Uuid)) return;
            if (await session.ExchangeTrustAsync(localTrustsPeer: true)) return;
            // An authenticated peer explicitly denied mutual trust. Keep chat history, but
            // revoke the stale local trust and shared-folder access.
            if (_meshPeerUuid == device.Uuid) await DisconnectCurrentSessionAsync();
            PairedDeviceStore.Remove(_pairedDevicesPath, device.Uuid);
            _sharing.Forget(device.Uuid);
            await _drives.DisconnectAsync(device.Uuid);
            RebuildDeviceRows();
        }
        catch (Exception ex) { DebugLog.Write("Trust probe: " + ex.Message); }
        finally { _pairingInFlight = false; }
    }

    private void OnDeviceLost(string uuid)
    {
        if (_discovered.Remove(uuid)) RebuildDeviceRows();
    }

    private void OnCastFound(DiscoveredDevice device)
    {
        if (LanScanner.LocalAddresses().Contains(device.IpAddress)) return;
        _castDiscovered[device.Uuid] = device;
        RebuildDeviceRows();
    }

    private void OnCastLost(string uuid)
    {
        if (_castDiscovered.Remove(uuid)) RebuildDeviceRows();
    }

    /// <summary>
    /// Recomputes the unified device list — every paired device (online or not) plus every
    /// currently-discovered-but-unpaired device — from <see cref="PairedDeviceStore"/> and the
    /// live <see cref="_discovered"/> map. Call after anything that could change a row: mDNS
    /// found/lost, pairing/unpairing, the mesh session's connected peer/state, or a row's popup
    /// opening or closing.
    /// </summary>
    private void RebuildDeviceRows()
    {
        var paired = PairedDeviceStore.Load(_pairedDevicesPath).ToDictionary(d => d.Uuid);
        var uuids = new HashSet<string>(paired.Keys);
        uuids.UnionWith(_discovered.Keys);
        uuids.Remove(_selfUuid);
        // A blacklisted device is not on this screen at all — the Settings page is where it can
        // be found and let back in.
        var blockedUuids = BlockedDeviceStore.Load(_blockedDevicesPath)
            .Select(device => device.Uuid).ToHashSet();
        uuids.ExceptWith(blockedUuids);
        var ownAddresses = LanScanner.LocalAddresses();
        var legacyPcAddresses = new HashSet<string>();
#if DEBUG
        foreach (var device in _discovered.Values)
            if (device.Platform == "windows" && !device.SupportsCastState && !paired.ContainsKey(device.Uuid))
                legacyPcAddresses.Add(device.IpAddress);
#endif

        var rows = uuids.Select(uuid =>
        {
            var isPaired = paired.TryGetValue(uuid, out var pairedDevice);
            var isOnline = _discovered.TryGetValue(uuid, out var discovered);
            if (isOnline) _knownPeerPlatforms[uuid] = discovered!.Platform;
            _knownPeerPlatforms.TryGetValue(uuid, out var platform);
            var name = isOnline ? discovered!.Name : pairedDevice?.Name ?? uuid;
            var isConnectedNow = _meshPeerUuid == uuid && _meshSession != null &&
                _meshSession.State == MeshSessionState.Connected;
            var isConnecting = _connectingUuid == uuid;
            var ip = isOnline ? discovered!.IpAddress : pairedDevice?.LastIp ?? "";
            var port = isOnline ? discovered!.Port : isPaired && ip.Length > 0 ? 59330 : 0;
            var cast = isOnline ? _castDiscovered.Values.FirstOrDefault(c => c.IpAddress == ip && ip.Length > 0) : null;
            return new DeviceRow(uuid, name, isOnline, isPaired, isConnectedNow, isConnecting, ip, port,
                IsHighlighted: _highlightedDeviceUuid == uuid,
                SupportsCast: isConnectedNow || (isOnline && discovered!.SupportsCast),
                SupportsJpeg: isConnectedNow || (isOnline && discovered!.SupportsJpeg),
                IsReceivingMinimized: _castSession?.PeerUuid == uuid &&
                    _castSession.Settings.Placement.Width != CastWindowSize.InApp && !_castSession.Window.IsViewing,
                GoogleCastRouteId: cast?.Uuid,
                OutgoingCastLabel: IsPeerSharingScreen(uuid)
                    ? "Sharing screen (Mesh)" : _googleCastConfirmed && _googleCastTargetUuid == uuid
                    ? "Receiving screen (Google Cast)" : _outboundMediaActive && _meshPeerUuid == uuid
                    ? "Receiving screen (Mesh)" : null,
                IsPhone: platform == "android",
                IsTelevision: platform == "android-tv");
        }).Where(row => !ownAddresses.Contains(row.IpAddress) &&
            !(legacyPcAddresses.Contains(row.IpAddress) && !row.IsPaired))
        .ToList();
        var knownCastIds = rows.Select(r => r.GoogleCastRouteId).Where(id => id != null).ToHashSet();
        rows.AddRange(_castDiscovered.Values.Where(c => !ownAddresses.Contains(c.IpAddress) &&
            !knownCastIds.Contains(c.Uuid) &&
            !blockedUuids.Contains(c.Uuid)).Select(c => new DeviceRow(c.Uuid, c.Name,
                true, false, false, false, c.IpAddress, c.Port, false, false,
                GoogleCastRouteId: c.Uuid,
                OutgoingCastLabel: _googleCastConfirmed && _googleCastTargetUuid == c.Uuid
                    ? "Google Cast (screen)" : null)));
        var knownIps = rows.Select(r => r.IpAddress).Where(ip => ip.Length > 0).ToHashSet();
        rows.AddRange(_lanHosts.Where(ip => !ownAddresses.Contains(ip) &&
            !legacyPcAddresses.Contains(ip) &&
            !knownIps.Contains(ip) && !blockedUuids.Contains("lan:" + ip))
            .Select(ip => new DeviceRow("lan:" + ip, ip, true, false, false, false, ip, 0, false, false)));
        rows = rows.OrderBy(r => r.Name, StringComparer.OrdinalIgnoreCase).ToList();

        _deviceRows.Clear();
        foreach (var row in rows) _deviceRows.Add(row);
        RefreshDevicePageState();
        if (ExplorerSection.Visibility == Visibility.Visible) BindExplorer();
    }

    // Pairing -------------------------------------------------------------------------------

    private async Task ListenLoopAsync()
    {
        // Runs for the window's lifetime: one incoming connection at a time, then back to
        // listening. Continuations resume on the UI thread (captured dispatcher context).
        await _listener.RunAcceptLoopAsync(_identity, HandleIncomingAsync,
            ex =>
            {
                DebugLog.Write($"ListenLoopAsync: accept/handler error {ex.GetType().Name}: {ex.Message}");
                Dispatcher.InvokeAsync(() => SetStatus($"Incoming connection failed: {ex.Message}"));
            },
            _shutdown.Token);
    }

    private async Task HandleIncomingAsync(PairingSession session)
    {
        DebugLog.Write($"HandleIncomingAsync: enter from {session.PeerIp}, pairingInFlight={_pairingInFlight}");
        if (_pairingInFlight)
        {
            DebugLog.Write("HandleIncomingAsync: busy, dropping incoming session");
            return; // busy: the loop closes this session; peer sees a failure
        }
        _pairingInFlight = true;
        _pendingIncomingSession = session;
        try
        {
            var outcome = await session.RunAsync(_selfUuid, _selfName, _pairedDevicesPath, this,
                isBlocked: IsDeviceBlocked);
            DebugLog.Write($"HandleIncomingAsync: RunAsync result={outcome.Result} detail={outcome.Detail}");
            var peerName = outcome.PeerName ?? session.PeerIp;
            if (outcome.Result != PairingResult.Probed) SetStatus(OutcomeText(outcome, peerName));
            if (outcome.Result is PairingResult.Paired or PairingResult.Reconnected)
            {
                if (_meshSession?.State == MeshSessionState.Connected &&
                    _meshPeerUuid != outcome.PeerUuid && !session.PeerRequestedManualConnect)
                {
                    DebugLog.Write($"Ignoring background reconnect from {peerName} while connected to {_meshPeerName}");
                    return;
                }
                // The socket we accepted came from the peer's ephemeral port, so its listening
                // endpoint (needed to reconnect later) comes from mDNS when we have it.
                var endpoint = ResolvePeerEndpoint(outcome.PeerUuid!, (session.PeerIp, 0));
                await AttachMeshSessionAsync(session, outcome.PeerUuid!, peerName, endpoint);
                // Only a first-time pairing opens the device page — a silent background/manual
                // reconnect to an already-paired device must not change the screen on its own.
                if (outcome.Result == PairingResult.Paired) OpenDevicePage(outcome.PeerUuid!, peerName);
            }
            RebuildDeviceRows();
        }
        finally
        {
            _pairingInFlight = false;
            _pendingIncomingSession = null;
            _pendingConfirmDialog?.Close();
            _pendingConfirmDialog = null;
        }
    }

    private async Task ConnectOrPairAsync(DeviceRow target, bool isFirstTimePair)
    {
        if (_pairingInFlight) return;
        _pairingInFlight = true;
        _connectingUuid = target.Uuid;
        RebuildDeviceRows();
        // First-time pairing only, as on Android: nothing to show the dialer until the listener
        // approves and EnterPinAsync swaps this for the code prompt. A manual reconnect to an
        // already-trusted device shows nothing here — its row's State reads "Connecting".
        if (isFirstTimePair)
        {
            _pendingConnectingDialog = new DarkDialog(DialogLayer, "Connecting", $"Connecting to {target.Name}...",
                positive: null, negative: "Cancel");
            _pendingConnectingDialog.NegativeClicked += () =>
            {
                _pendingDialerSession?.Dispose();
                _pendingConnectingDialog?.Close();
            };
            _pendingConnectingDialog.Show();
        }
        try
        {
            PairingSession session;
            try
            {
                session = await PairingSession.ConnectAsync(_identity, target.IpAddress, target.Port);
            }
            catch (Exception ex)
            {
                SetStatus($"Connection failed: {ex.Message}");
                return;
            }
            _pendingDialerSession = session;

            // On success the transport is detached into a MeshSession, which makes this
            // using's Dispose a no-op; on every other outcome it closes the socket as before.
            using (session)
            {
                var outcome = await session.RunAsync(_selfUuid, _selfName, _pairedDevicesPath, this,
                    isManualConnect: true, isBlocked: IsDeviceBlocked);
                var peerName = outcome.PeerName ?? target.Name;
                SetStatus(OutcomeText(outcome, peerName));
                if (outcome.Result is PairingResult.Paired or PairingResult.Reconnected)
                {
                    await AttachMeshSessionAsync(session, outcome.PeerUuid!, peerName,
                        (target.IpAddress, target.Port));
                    if (outcome.Result == PairingResult.Paired) OpenDevicePage(outcome.PeerUuid!, peerName);
                }
            }
        }
        finally
        {
            // Reset the flag before anything that could throw (e.g. closing a dialog), so a
            // problem here can never leave _pairingInFlight stuck true and silently dropping
            // every later incoming/outgoing attempt.
            _pairingInFlight = false;
            _connectingUuid = null;
            _pendingDialerSession = null;
            _pendingConnectingDialog?.Close();
            _pendingConnectingDialog = null;
            RebuildDeviceRows();
        }
    }

    /// <summary>
    /// Closes the current mesh session on purpose and stops the reconnect loop. No further
    /// background reconnect happens for this peer until the user reconnects (Connect, or an
    /// incoming trusted-reconnect from the peer).
    /// </summary>
    private async Task DisconnectCurrentSessionAsync()
    {
        var session = _meshSession;
        if (session == null) return;
        _userDisconnected = true;
        ClearSessionCast("The connection to the device ended.");
        _clipboardPeer?.Dispose(); _clipboardPeer = null;
        _controlPeer?.Dispose(); _controlPeer = null; _remoteControlAllowed = false;
        _explorerPeer?.Dispose(); _explorerPeer = null;
        _meshSession = null;
        _meshReconnectTarget = null;
        // Best-effort: tells the peer this is intentional, so its own reconnect loop stops too
        // instead of dialing back in later and silently undoing the disconnect. If this never
        // arrives (peer already gone), the peer's own idle timeout notices the drop regardless.
        try { await session.SendAsync(new GoodbyeMessage()).WaitAsync(TimeSpan.FromSeconds(2)); }
        catch { /* best effort */ }
        session.Dispose(); // cancels its loops without firing StateChanged (no event to react to)
        EndCast(null, "The connection to the device ended.");
        RebuildDeviceRows();
    }

    /// <summary>The peer disconnected on purpose (sent <see cref="GoodbyeMessage"/>): stop
    /// trying to reconnect to them until the user reconnects, same as our own Disconnect.</summary>
    private void OnPeerGoodbye(MeshSession session)
    {
        if (!ReferenceEquals(session, _meshSession)) return; // a replaced/disposed session
        _userDisconnected = true;
        ClearSessionCast("The connection to the device ended.");
        _driveRefresh.Stop();
        _clipboardPeer?.Dispose(); _clipboardPeer = null;
        _controlPeer?.Dispose(); _controlPeer = null; _remoteControlAllowed = false;
        _explorerPeer?.Dispose(); _explorerPeer = null;
        _meshSession = null;
        _meshReconnectTarget = null;
        SetStatus($"Disconnected by {_meshPeerName}");
        session.Dispose();
        RebuildDeviceRows();
    }

    /// <summary>
    /// "Connection failed" = TCP/TLS/transport problem (incl. the 10 s timeout);
    /// "Pairing failed" = connected, but the PIN was rejected/declined/timed out.
    /// </summary>
    private static string OutcomeText(PairingOutcome outcome, string peerName) => outcome.Result switch
    {
        PairingResult.Paired => $"Paired with {peerName}.",
        PairingResult.Reconnected => $"Connected to {peerName} (trusted).",
        PairingResult.Probed => "",
        PairingResult.ConnectionFailed => $"Connection failed: {outcome.Detail}",
        _ => $"Pairing failed: {outcome.Detail}"
    };

    /// <summary>Removes the local trust record for the device, after confirmation. Local-only
    /// (see <see cref="PairedDeviceStore.Remove"/>): the peer's own trust of us is untouched.
    /// Also drops the live session if this happened to be the currently-connected device.</summary>
    private async Task UnpairDeviceAsync(DeviceRow target)
    {
        var confirmed = await ShowConfirmAsync("Unpair", $"Remove pairing with {target.Name}?", "Unpair", "Cancel",
            CancellationToken.None);
        if (!confirmed) return;

        if (_meshPeerUuid == target.Uuid) await DisconnectCurrentSessionAsync();
        await _drives.DisconnectAsync(target.Uuid);
        _sharing.Forget(target.Uuid);
        PairedDeviceStore.Remove(_pairedDevicesPath, target.Uuid);
        // Unpairing loses the chat too, same as the trust record — the peer's own copy is
        // untouched (unpair is local-only) and restores ours if we re-pair with them later (see
        // AttachMeshSessionAsync's history sync).
        ChatHistoryStore.DeleteForPeer(_chatDbPath, target.Uuid);
        if (_openPeerUuid == target.Uuid) OpenDevicesPage();
        RebuildDeviceRows();
    }

    /// <summary>Whether this device is blacklisted. Passed into every pairing attempt, incoming
    /// and outgoing, so a blocked peer is hung up on as soon as it says who it is.</summary>
    private bool IsDeviceBlocked(string uuid) => BlockedDeviceStore.IsBlocked(_blockedDevicesPath, uuid);

    /// <summary>Blocks the device, after confirmation: the live session (or the attempt still
    /// being made) ends, the pairing and the chat go the way <see cref="UnpairDeviceAsync"/>
    /// takes them, and the device drops off the Devices page until it is let back in from the
    /// Settings page.</summary>
    private async Task BlacklistDeviceAsync(DeviceRow target)
    {
        var confirmed = await ShowConfirmAsync("Blacklist",
            $"Block {target.Name}? It leaves the device list and its connections are refused.",
            "Block", "Cancel", CancellationToken.None);
        if (!confirmed) return;

        if (target.IsConnecting) _pendingDialerSession?.Dispose();
        if (_meshPeerUuid == target.Uuid) await DisconnectCurrentSessionAsync();
        await _drives.DisconnectAsync(target.Uuid);
        _sharing.Forget(target.Uuid);
        PairedDeviceStore.Remove(_pairedDevicesPath, target.Uuid);
        ChatHistoryStore.DeleteForPeer(_chatDbPath, target.Uuid);
        BlockedDeviceStore.Add(_blockedDevicesPath,
            new BlockedDevice { Uuid = target.Uuid, Name = target.Name, BlockedAt = DateTimeOffset.UtcNow });
        if (_openPeerUuid == target.Uuid) OpenDevicesPage();
        RebuildDeviceRows();
        RebuildBlockedRows();
    }

    /// <summary>Settings page: lets a blocked device back in. It comes back as an ordinary
    /// unpaired device — blocking dropped the pairing, so the two have to pair again.</summary>
    private void UnblockButton_Click(object sender, RoutedEventArgs e)
    {
        if (sender is not FrameworkElement { DataContext: BlockedDevice blocked }) return;
        BlockedDeviceStore.Remove(_blockedDevicesPath, blocked.Uuid);
        RebuildBlockedRows();
        RebuildDeviceRows();
    }

    private void RebuildBlockedRows()
    {
        _blockedRows.Clear();
        foreach (var blocked in BlockedDeviceStore.Load(_blockedDevicesPath)
                     .OrderBy(d => d.Name, StringComparer.OrdinalIgnoreCase))
            _blockedRows.Add(blocked);
        NoBlockedDevicesText.Visibility = _blockedRows.Count == 0 ? Visibility.Visible : Visibility.Collapsed;
    }

    // Mesh session lifecycle -------------------------------------------------------------

    /// <summary>
    /// Takes over <paramref name="session"/>'s authenticated transport as the new
    /// <see cref="MeshSession"/>, replacing (and disposing) any previous one. Messages the old
    /// session queued while it was disconnected are re-sent over the new one when it is the
    /// same peer, so nothing sent during an outage is lost.
    /// </summary>
    private async Task AttachMeshSessionAsync(PairingSession session, string peerUuid, string peerName,
        (string Ip, int Port) peerEndpoint)
    {
        var sharedRoot = SharedFolder.OpenLocalInDocuments(_selfName);
        var (transportClient, transportStream) = session.DetachTransport();
        var previous = _meshSession;
        var previousPeerUuid = _meshPeerUuid;

        // Handlers go into FromTransport itself so they are attached before its read loop starts:
        // a message the peer sends right after reconnecting can never hit an unsubscribed event.
        // The state handler only reads `current` once marshalled onto the UI thread, which is after
        // this (UI-thread) method has assigned it below.
        MeshSession? current = null;
        var earlyGate = new object();
        var earlyMessages = new Queue<MeshMessage>();
        var ready = false;
        current = MeshSession.FromTransport(transportClient, transportStream, peerUuid,
            peerEndpoint.Ip, peerEndpoint.Port,
            onMessageReceived: message =>
            {
                lock (earlyGate)
                {
                    if (!ready) { earlyMessages.Enqueue(message); return; }
                }
                OnMeshMessageReceived(message, peerUuid, peerName, current!);
            },
            onStateChanged: state => Dispatcher.InvokeAsync(() => OnMeshSessionStateChanged(current!, state)));
        _meshSession = current;
        _clipboardPeer?.Dispose();
        _controlPeer?.Dispose();
        _remoteControlAllowed = false;
        _clipboardPeer = new ClipboardPeer(packet => current.SendAsync(new ClipboardMessage(packet)), () =>
        {
            if (!System.Windows.Clipboard.ContainsText()) throw new IOException("Clipboard is not text.");
            return System.Windows.Clipboard.GetText();
        });
        _controlPeer = new ControlPeer(packet => current.SendAsync(new ControlMessage(packet)),
            (packet, token) => ServeRemoteControlAsync(current, peerName, packet, token));
        _explorerPeer?.Dispose();
        _explorerPeer = new ExplorerPeer(new ExplorerStore(_sharing.Own(peerUuid) ? new[] { sharedRoot } : Array.Empty<string>()),
            packet => current.SendAsync(new ExplorerMessage(packet)));
        _meshPeerUuid = peerUuid;
        _meshPeerName = peerName;
        _meshPeerEndpoint = peerEndpoint;
        _meshTrustLostSession = null; // only ever refers to a session this one has just replaced
        _userDisconnected = false; // a live session now exists; a later drop should reconnect again
        _meshSessionAttachedAt = DateTimeOffset.UtcNow;
        if (_castSession is { } runningCast)
        {
            if (runningCast.PeerUuid != peerUuid) EndCast(runningCast.CastId, "Connected to another device.");
            else _ = current.SendAsync(new CastSettingsMessage(runningCast.CastId, runningCast.Settings));
        }
        DebugLog.Write($"AttachMeshSessionAsync: attached session for {peerName}");
        _driveRefresh.Start(peerUuid, _explorerPeer.Remote);
        _ = Task.Run(async () =>
        {
            try { await _drives.ReconnectIfNeededAsync(peerUuid); }
            catch (Exception ex) { DebugLog.Write("Network drive reconnect: " + ex); }
        });
        if (ExplorerSection.Visibility == Visibility.Visible) BindExplorer();
        RebuildDeviceRows();
        lock (earlyGate)
        {
            while (earlyMessages.Count > 0)
                OnMeshMessageReceived(earlyMessages.Dequeue(), peerUuid, peerName, current);
            ready = true;
        }
        if (_shareStatePeers.Contains(peerUuid) ||
            _discovered.TryGetValue(peerUuid, out var sharePeer) && sharePeer.SupportsShareState)
            _ = current.SendAsync(new ShareStateMessage(_sharing.Own(peerUuid)));
        SendCastState();

        // Each side blasts its own local history for this conversation, independently; the
        // other merges in anything it's missing (see OnMeshMessageReceived's ChatHistorySyncMessage
        // case). This is what restores a chat after one side unpaired and re-paired, losing its
        // own copy — the side that kept it replays everything back.
        var syncEntries = ChatHistoryStore.GetAllForPeer(_chatDbPath, peerUuid)
            .Select(m => new ChatSyncEntry(m.MsgId, m.SenderUuid, m.Timestamp, m.Text))
            .ToList();
        _ = current.SendAsync(new ChatHistorySyncMessage(syncEntries));

        if (previous == null) return;
        // Dispose first so the old session cannot accept anything more, then drain (which waits
        // for any in-flight send on it to settle). Only carry queued messages over to the same
        // peer: a message written to one device must not leak to a different one.
        previous.Dispose();
        var pending = await previous.DrainPendingSendsAsync();
        if (previousPeerUuid != peerUuid) return;
        foreach (var message in pending)
        {
            await current.SendAsync(message); // queues again (in order) if this one drops too
        }
    }

    private void OnMeshSessionStateChanged(MeshSession session, MeshSessionState state)
    {
        // Runs on the UI thread (the handler passed to FromTransport marshals it here).
        DebugLog.Write($"OnMeshSessionStateChanged: state={state} isCurrent={ReferenceEquals(session, _meshSession)}");
        if (!ReferenceEquals(session, _meshSession)) return; // a replaced/disposed session
        if (ReferenceEquals(session, _meshTrustLostSession)) return; // keep "Re-pairing required"
        RebuildDeviceRows();
        if (state == MeshSessionState.Disconnected)
        {
            ClearSessionCast("Connection lost.");
            RebuildDeviceRows();
            RefreshCastSection();
            _driveRefresh.Stop();
            _clipboardPeer?.Dispose(); _clipboardPeer = null;
            _controlPeer?.Dispose(); _controlPeer = null; _remoteControlAllowed = false;
            _explorerPeer?.Dispose(); _explorerPeer = null;
            if (ExplorerSection.Visibility == Visibility.Visible) BindExplorer();
            EnsureMeshReconnect(session);
        }
    }

    /// <summary>
    /// Makes sure a reconnect loop is working on <paramref name="session"/>. At most one loop runs;
    /// if one is already running (possibly still asleep in backoff for an older, since-replaced
    /// session) it is retargeted to this session and picks it up when it wakes.
    /// </summary>
    private void EnsureMeshReconnect(MeshSession session)
    {
        if (_userDisconnected) return; // the user closed this on purpose; wait for them to reconnect
        var loopRunning = _meshReconnectTarget != null;
        _meshReconnectTarget = session;
        if (!loopRunning) _ = RunMeshReconnectLoopAsync();
    }

    /// <summary>A current session that is down and still worth reconnecting.</summary>
    private bool NeedsMeshReconnect(MeshSession? session) =>
        session != null && session.State != MeshSessionState.Connected &&
        !ReferenceEquals(session, _meshTrustLostSession) && !_userDisconnected;

    /// <summary>
    /// UI-level reconnect orchestration. <see cref="MeshSession"/> only detects that the transport
    /// died; re-establishing a usable channel needs a fresh TLS connection plus the trusted-reconnect
    /// handshake (identity + mutual trust, no PIN), which needs our identity and paired-device
    /// store. Runs on the UI thread, so every check-then-act below is atomic with respect to the
    /// state handler and the accept loop.
    ///
    /// The loop keeps going until the current <see cref="_meshSession"/> is healthy. Before every
    /// sleep and after every wake/attempt it re-decides what to work on: a newer target set by
    /// <see cref="EnsureMeshReconnect"/>, or — if its target was replaced (e.g. the peer reconnected
    /// to us) — whatever session is current now, if that one is itself down. So a session that
    /// drops while a loop for an older one is asleep is never left without a reconnect attempt.
    ///
    /// Only the side whose UUID sorts lower dials straight away (see
    /// <see cref="PassiveReconnectGrace"/>); a peer whose trust check fails stops the loop for good.
    /// </summary>
    private async Task RunMeshReconnectLoopAsync()
    {
        MeshSession? target = null;
        var attempt = 0;
        try
        {
            while (true)
            {
                if (!ReferenceEquals(target, _meshReconnectTarget))
                {
                    target = _meshReconnectTarget; // retargeted by a newer disconnect
                    // Only treat this as a fresh problem (reset backoff) if the session we're
                    // now chasing had actually been up for a while. A session that flapped —
                    // connected and died again within FlapResetThreshold — is the same ongoing
                    // episode; keep escalating, or a flaky link causes a 1 s-interval reconnect
                    // storm that never slows down.
                    if (DateTimeOffset.UtcNow - _meshSessionAttachedAt > FlapResetThreshold) attempt = 0;
                }
                if (!ReferenceEquals(_meshSession, target))
                {
                    // Replaced while we were asleep or attempting. Adopt the replacement if it is
                    // down too; otherwise there is nothing left to do.
                    if (!NeedsMeshReconnect(_meshSession)) return;
                    target = _meshReconnectTarget = _meshSession;
                    if (DateTimeOffset.UtcNow - _meshSessionAttachedAt > FlapResetThreshold) attempt = 0;
                }
                if (!NeedsMeshReconnect(target)) return;

                var peerUuid = _meshPeerUuid!;
                var peerName = _meshPeerName!;
                var isDialer = string.CompareOrdinal(_selfUuid, peerUuid) < 0;
                var delay = isDialer
                    ? MeshReconnectBackoff[Math.Min(attempt, MeshReconnectBackoff.Length - 1)]
                    : attempt == 0 ? PassiveReconnectGrace : PassiveReconnectInterval;
                attempt++;
                try { await Task.Delay(delay, _shutdown.Token); }
                catch (OperationCanceledException) { return; }

                // Anything may have changed while asleep: re-decide before dialing.
                if (!ReferenceEquals(target, _meshReconnectTarget) || !ReferenceEquals(_meshSession, target)) continue;
                if (_pairingInFlight) continue; // a user/incoming pairing owns the floor; retry later

                // Re-resolve every attempt: mDNS updates the peer's IP/port if it restarted or
                // moved networks; otherwise fall back to the last endpoint we connected through.
                var (ip, port) = ResolvePeerEndpoint(peerUuid, _meshPeerEndpoint);
                if (port <= 0) continue; // listening port not known yet (incoming-only peer)

                ReconnectAttemptResult result;
                _pairingInFlight = true;
                try
                {
                    result = await TryTrustedReconnectAsync(peerUuid, peerName, ip, port);
                }
                finally
                {
                    _pairingInFlight = false;
                }

                if (result == ReconnectAttemptResult.TrustLost && ReferenceEquals(_meshSession, target))
                {
                    // The peer answered as itself but the trust check failed (certificate changed,
                    // or either side removed the pairing). No amount of retrying fixes that.
                    _meshTrustLostSession = target;
                    SetStatus($"{peerName} is no longer trusted (certificate changed or pairing removed).");
                    RebuildDeviceRows();
                }
                // Reconnected / TrustLost / Failed: the checks at the top decide whether to stop.
            }
        }
        finally
        {
            _meshReconnectTarget = null;
        }
    }

    /// <summary>
    /// One silent trusted-reconnect attempt: connect, exchange identities, and proceed only if the
    /// peer is the expected one and both sides still trust each other. Never prompts the user —
    /// a peer that is no longer trusted needs an explicit re-pair via Connect.
    /// Returns <see cref="ReconnectAttemptResult.TrustLost"/> only when the expected peer answered
    /// but trust failed on either side (permanent); network errors, a busy peer or a different
    /// device on that endpoint are <see cref="ReconnectAttemptResult.Failed"/> (worth retrying).
    /// </summary>
    private async Task<ReconnectAttemptResult> TryTrustedReconnectAsync(string peerUuid, string peerName,
        string ip, int port)
    {
        PairingSession session;
        try
        {
            session = await PairingSession.ConnectAsync(_identity, ip, port, _shutdown.Token);
        }
        catch (Exception)
        {
            return ReconnectAttemptResult.Failed;
        }

        using (session)
        {
            try
            {
                await session.ExchangeIdentityAsync(_selfUuid, _selfName);
                // Automatic background reconnect: never manual, so the listener never gets the
                // "allow this reconnect?" prompt added for Connect. Must still be sent — RunAsync
                // on the other side expects this exact step, in this exact order.
                await session.ExchangeManualIntentAsync(isManualConnect: false);
                // Someone else now on that IP:port (e.g. DHCP reuse): not our peer, keep trying.
                if (session.PeerUuid != peerUuid) return ReconnectAttemptResult.Failed;
                // Our peer, but its certificate no longer matches our record (or the record is gone).
                if (!session.IsPeerTrusted(_pairedDevicesPath, peerUuid)) return ReconnectAttemptResult.TrustLost;
                // ExchangeTrustAsync returns false only if the peer explicitly answered "not
                // trusted"; a busy/closed peer throws instead and lands in the catch below.
                if (!await session.ExchangeTrustAsync(localTrustsPeer: true))
                    return ReconnectAttemptResult.TrustLost;
            }
            catch (Exception)
            {
                return ReconnectAttemptResult.Failed;
            }

            // Same bookkeeping RunAsync does on a trusted reconnect.
            try
            {
                var record = PairedDeviceStore.Find(_pairedDevicesPath, peerUuid);
                if (record != null)
                {
                    record.LastIp = session.PeerIp;
                    record.Name = session.PeerName ?? record.Name;
                    PairedDeviceStore.Upsert(_pairedDevicesPath, record);
                }
            }
            catch (Exception ex)
            {
                // Bookkeeping only; the channel is authenticated and usable regardless. An IO
                // failure here must not strand the reconnect loop for this session.
                SetStatus($"Could not update paired-device record: {ex.Message}");
            }

            var name = session.PeerName ?? peerName;
            await AttachMeshSessionAsync(session, peerUuid, name, (ip, port));
            SetStatus($"Reconnected to {name} (trusted).");
            return ReconnectAttemptResult.Reconnected;
        }
    }

    /// <summary>The peer's listening endpoint as currently advertised over mDNS, if seen.</summary>
    private (string Ip, int Port) ResolvePeerEndpoint(string peerUuid, (string Ip, int Port) fallback) =>
        _discovered.TryGetValue(peerUuid, out var discovered) ? (discovered.IpAddress, discovered.Port) : fallback;

    // Chat ---------------------------------------------------------------------------------

    private void SendChatMessage(string peerUuid, string text)
    {
        if (text.Length > MaxChatTextLength)
        {
            ShowToast("Message too long");
            return;
        }
        var id = Guid.NewGuid().ToString();
        var timestamp = DateTimeOffset.UtcNow;
        ChatMessage? entry;
        try
        {
            entry = ChatHistoryStore.Insert(_chatDbPath, id, peerUuid, _selfUuid, _selfName, text, timestamp);
        }
        catch (Exception ex)
        {
            DebugLog.Write($"SendChatMessage: Insert failed {ex.GetType().Name}: {ex.Message}");
            SetStatus($"Could not save chat message: {ex.Message}");
            return;
        }
        // Reload rather than append, so the list reflects the DB's own per-peer cap eviction
        // exactly (the 50th-oldest message disappearing from the DB also disappears here).
        if (entry != null) ReloadChat(peerUuid);
        if (_meshPeerUuid != peerUuid) return; // Send is disabled for this case already
        var sendTask = _meshSession?.SendAsync(new ChatSendMessage(id, timestamp, text));
        if (sendTask != null)
        {
            _ = sendTask.ContinueWith(t =>
                DebugLog.Write(t.IsFaulted
                    ? $"SendChatMessage: SendAsync faulted: {t.Exception?.InnerException?.Message}"
                    : "SendChatMessage: SendAsync completed"));
        }
    }

    /// <summary>Edits one of our own already-sent messages. Always applied locally; also sent
    /// live to the peer if they're the one currently connected — an edit made while that peer is
    /// offline is never retried/queued.</summary>
    private void EditChatMessage(string peerUuid, string msgId, string newText)
    {
        if (string.IsNullOrEmpty(newText) || newText.Length > MaxChatTextLength) return;
        try
        {
            ChatHistoryStore.UpdateText(_chatDbPath, peerUuid, msgId, newText);
        }
        catch (Exception ex)
        {
            SetStatus($"Could not edit chat message: {ex.Message}");
            return;
        }
        ReloadChat(peerUuid);
        if (_meshPeerUuid == peerUuid) _ = _meshSession?.SendAsync(new ChatEditMessage(msgId, newText));
    }

    /// <summary>Deletes one of our own already-sent messages. Same best-effort delivery caveat as
    /// <see cref="EditChatMessage"/>.</summary>
    private void DeleteChatMessage(string peerUuid, string msgId)
    {
        try
        {
            ChatHistoryStore.DeleteMessage(_chatDbPath, peerUuid, msgId);
        }
        catch (Exception ex)
        {
            SetStatus($"Could not delete chat message: {ex.Message}");
            return;
        }
        ReloadChat(peerUuid);
        if (_meshPeerUuid == peerUuid) _ = _meshSession?.SendAsync(new ChatDeleteMessage(msgId));
    }

    private void OnMeshMessageReceived(MeshMessage message, string peerUuid, string peerName, MeshSession session)
    {
        // Raised on MeshSession's read loop (background thread).
        if (message is not ExplorerMessage) DebugLog.Write($"OnMeshMessageReceived: {message.GetType().Name} sessionNull={session == null}");
        switch (message)
        {
            case ClipboardMessage clipboard:
                Dispatcher.InvokeAsync(() =>
                {
                    if (ReferenceEquals(session, _meshSession)) _ = _clipboardPeer?.ReceiveAsync(clipboard.Packet);
                });
                return;
            case ControlMessage control:
                if (ReferenceEquals(session, _meshSession)) _controlPeer?.Receive(control.Packet);
                return;
            case ExplorerMessage explorer:
                Dispatcher.InvokeAsync(() => { if (ReferenceEquals(session, _meshSession)) _explorerPeer?.Receive(explorer.Packet); });
                return;
            case ShareStateMessage share:
                Dispatcher.InvokeAsync(() => OnShareStateReceived(peerUuid, peerName, share.Enabled, session!));
                return;
            case ShareRequestMessage:
                Dispatcher.InvokeAsync(() => OnShareRequestReceived(peerUuid, peerName, session!));
                return;
            case ShareReplyMessage reply:
                Dispatcher.InvokeAsync(() => OnShareReplyReceived(peerUuid, peerName, reply.Accepted, session!));
                return;
            case GoodbyeMessage:
                Dispatcher.InvokeAsync(() => OnPeerGoodbye(session!));
                return;
            case ChatHistorySyncMessage sync:
                OnChatHistorySyncReceived(sync, peerUuid, peerName);
                return;
            case ChatEditMessage edit:
                try { ChatHistoryStore.UpdateText(_chatDbPath, peerUuid, edit.Id, edit.Text); }
                catch (Exception ex)
                {
                    Dispatcher.InvokeAsync(() => SetStatus($"Could not save chat edit: {ex.Message}"));
                    return;
                }
                Dispatcher.InvokeAsync(() => ReloadChat(peerUuid));
                return;
            case CastStartMessage castStart:
                Dispatcher.InvokeAsync(() => OnCastStartReceived(castStart, peerUuid, peerName, session!));
                return;
            case CastReadyMessage castReady:
                Dispatcher.InvokeAsync(() => OnCastReadyReceived(castReady, peerUuid, session!));
                return;
            case CastSettingsMessage castSettings:
                Dispatcher.InvokeAsync(() => OnCastSettingsReceived(castSettings, session!));
                return;
            case CastStopMessage castStop:
                Dispatcher.InvokeAsync(() =>
                {
                    if (ReferenceEquals(session, _meshSession))
                    {
                        if (_pendingInboundCast is { } pending && pending.Message.CastId == castStop.CastId)
                        {
                            _pendingInboundCast = null;
                            RebuildDeviceRows();
                            RefreshCastSection();
                        }
                        if (_outboundCastId == castStop.CastId)
                            StopOutboundCast(castStop.Reason);
                        EndCast(castStop.CastId, string.IsNullOrEmpty(castStop.Reason)
                            ? "The other device stopped the cast." : castStop.Reason);
                    }
                });
                return;
            case CastStateMessage castState:
                Dispatcher.InvokeAsync(() => OnCastStateReceived(castState, peerUuid, peerName, session!));
                return;
            case ChatDeleteMessage delete:
                try { ChatHistoryStore.DeleteMessage(_chatDbPath, peerUuid, delete.Id); }
                catch (Exception ex)
                {
                    Dispatcher.InvokeAsync(() => SetStatus($"Could not save chat delete: {ex.Message}"));
                    return;
                }
                Dispatcher.InvokeAsync(() => ReloadChat(peerUuid));
                return;
        }
        if (message is not ChatSendMessage send) return;
        if (send.Text.Length > MaxChatTextLength) return;
        ChatMessage? entry;
        try
        {
            // The sender is always "peer" from here — a ChatSendMessage only ever arrives from
            // the session's peer, never replayed from ourselves.
            entry = ChatHistoryStore.Insert(_chatDbPath, send.Id, peerUuid, peerUuid, peerName, send.Text,
                send.Timestamp);
        }
        catch (Exception ex)
        {
            Dispatcher.InvokeAsync(() => SetStatus($"Could not save chat message: {ex.Message}"));
            return;
        }
        if (entry == null) return; // already had this id (shouldn't happen for a live send, but harmless)
        Dispatcher.InvokeAsync(() => ReloadChat(peerUuid));
    }

    // Casting (receiving side) ------------------------------------------------------------

    // Cast controls ---------------------------------------------------------------------

    private void CastInlineImage_Click(object sender, MouseButtonEventArgs e)
    {
        CastInlineOverlay.Visibility = CastInlineOverlay.Visibility == Visibility.Visible
            ? Visibility.Collapsed : Visibility.Visible;
        _castInlinePointer = e.GetPosition(CastInlinePlayer);
        RestartInlineOverlayTimer();
        e.Handled = true;
    }

    private void CastInlineMouseMove(object sender, MouseEventArgs e)
    {
        var pointer = e.GetPosition(CastInlinePlayer);
        if (_castInlinePointer is Point previous && (pointer - previous).Length < 3) return;
        _castInlinePointer = pointer;
        CastInlineOverlay.Visibility = Visibility.Visible;
        RestartInlineOverlayTimer();
    }

    private void CastInlineOverlay_Click(object sender, MouseButtonEventArgs e)
    {
        if (InlinePlaybackControls.IsMouseOver) return;
        CastInlineOverlay.Visibility = Visibility.Collapsed;
        _castInlineOverlayTimer.Stop();
        _castInlinePointer = e.GetPosition(CastInlinePlayer);
        e.Handled = true;
    }

    private void RestartInlineOverlayTimer()
    {
        _castInlineOverlayTimer.Stop();
        if (CastInlineOverlay.Visibility == Visibility.Visible) _castInlineOverlayTimer.Start();
    }

    private void CastInlinePlayer_SizeChanged(object sender, SizeChangedEventArgs e) =>
        ClipInlineScreen();

    private void ClipInlineScreen()
    {
        var phone = _deviceRows.FirstOrDefault(r => r.Uuid == _castSession?.PeerUuid)?.IsPhone == true;
        CastInlinePlayer.Clip = phone && CastInlinePlayer.ActualWidth > 0 && CastInlinePlayer.ActualHeight > 0
            ? new RectangleGeometry(new Rect(0, 0, CastInlinePlayer.ActualWidth, CastInlinePlayer.ActualHeight), 23, 23)
            : null;
    }

    private void RefreshCastSection()
    {
        var row = _deviceRows.FirstOrDefault(r => r.Uuid == _openPeerUuid);
        var direction = CastDirection(_openPeerUuid);
        var activeReceive = _castSession;
        var inlineCast = activeReceive != null && _openPeerUuid != null &&
            activeReceive.PeerUuid == _openPeerUuid &&
            activeReceive.Settings.Placement.Mode == CastPlacementMode.Window &&
            activeReceive.Settings.Placement.Width == CastWindowSize.InApp;
        var inlineFrameReady = inlineCast && CastInlineImage.Source != null;
        CastInlineFrame.Visibility = inlineFrameReady && direction == 1 ? Visibility.Visible : Visibility.Collapsed;
        if (inlineCast && row != null)
        {
            CastInlineBezel.CornerRadius = row.IsPhone ? new CornerRadius(34) :
                row.IsTelevision ? new CornerRadius(10) : new CornerRadius(3);
            CastInlineBezel.BorderThickness = row.IsPhone ? new Thickness(11, 13, 11, 13) :
                row.IsTelevision ? new Thickness(9, 9, 9, 14) : new Thickness(6, 6, 6, 9);
            CastInlineStand.Visibility = row.IsPhone ? Visibility.Collapsed : Visibility.Visible;
            CastInlineTvLegs.Visibility = row.IsTelevision ? Visibility.Visible : Visibility.Collapsed;
            CastInlineStem.Visibility = row.IsTelevision ? Visibility.Collapsed : Visibility.Visible;
            CastInlineFoot.Visibility = row.IsTelevision ? Visibility.Collapsed : Visibility.Visible;
            CastInlineStem.Width = 13;
            CastInlineFoot.Width = 90;
            CastInlinePlayer.MaxWidth = row.IsPhone ? 265 : 720;
            ClipInlineScreen();
        }
        if (!inlineCast || direction != 1)
        {
            CastInlineOverlay.Visibility = Visibility.Collapsed;
        }
        CastActionPanel.Visibility = inlineFrameReady && direction == 1 ? Visibility.Collapsed : Visibility.Visible;
        _renderingCastDirection = true;
        CastDirectionSelect.SelectedIndex = direction;
        _renderingCastDirection = false;
        var meshAvailable = _castSession?.PeerUuid == _openPeerUuid ||
            row?.SupportsCast == true && row.SupportsJpeg && row.IsConnectedNow;
        var castAvailable = row?.GoogleCastRouteId != null && GoogleCastMirror.IsEncoderAvailable;
        var googleRunningHere = _googleCastRouteId != null && _googleCastTargetUuid == _openPeerUuid;
        var choices = new[] { meshAvailable, castAvailable || googleRunningHere,
            row?.GoogleCastRouteId != null && FindChrome() != null, false };
        for (var i = 0; i < choices.Length; i++)
            if (CastTechnologySelect.Items[i] is ComboBoxItem item)
            {
                item.IsEnabled = choices[i];
                item.Opacity = choices[i] ? 1 : 0.35;
                item.Foreground = Brush(choices[i] ? "TextPrimary" : "TextSecondary");
            }
        if (CastTechnologySelect.SelectedIndex < 0)
        {
            CastTechnologySelect.SelectedIndex = 0;
            return;
        }
        var selected = CastTechnologySelect.SelectedIndex;
        if (selected is < 0 or > 3) return;
        if (direction == 2 && _openPeerUuid is { } busyPeer && IsPeerSharingScreen(busyPeer))
        {
            CastTechnologyRow.Visibility = Visibility.Collapsed;
            CastMeshHint.Visibility = Visibility.Collapsed;
            CastControlsPanel.Visibility = Visibility.Collapsed;
            OutboundCastControlsPanel.Visibility = Visibility.Collapsed;
            CastStateText.Text = $"{DeviceNameText.Text} is busy sharing its screen. Stop casting on {DeviceNameText.Text} first.";
            CastStateText.Visibility = Visibility.Visible;
            StartCastButton.Visibility = Visibility.Collapsed;
            return;
        }
        string? meshHint = null;
        if (row?.IsMesh == true && !meshAvailable)
        {
            meshHint = !row.IsPaired && row.SupportsCast && row.SupportsJpeg
                ? $"Connect to {row.Name} in Devices to pair with Mesh and cast your screen."
                : row.IsPaired && !row.IsOnline
                    ? $"Make sure {row.Name} is reachable on the network, then connect in Devices to cast via Mesh."
                    : row.IsPaired && !row.IsConnectedNow
                        ? $"Connect to {row.Name} in Devices to cast your screen via Mesh."
                        : null;
        }
        CastMeshHint.Text = meshHint;
        CastMeshHint.Visibility = direction == 2 && meshHint != null && selected != 0 &&
            _outboundCastId == null && _googleCastRouteId == null
            ? Visibility.Visible : Visibility.Collapsed;
        CastTechnologyRow.Visibility = direction == 2 ? Visibility.Visible : Visibility.Collapsed;
        CastTechnologySelect.IsEnabled = direction == 2 && _outboundCastId == null && _googleCastRouteId == null;
        CastTechnologySelect.Opacity = CastTechnologySelect.IsEnabled ? 1 : 0.35;
        if (direction != 2)
        {
            var incoming = _castSession?.PeerUuid == _openPeerUuid ? _castSession : null;
            CastControlsPanel.Visibility = direction == 1 ? Visibility.Visible : Visibility.Collapsed;
            CastControlsPanel.IsEnabled = direction == 1;
            CastControlsPanel.Opacity = 1;
            if (direction == 1 && _openPeerUuid is { } receivePeer)
                CastControlsPanel.Render(incoming?.Settings ?? ReceiveCastDraft(receivePeer));
            OutboundCastControlsPanel.Visibility = Visibility.Collapsed;
            CastStateText.Text = direction == 0 ? "Casting is off for this device."
                : incoming != null ? $"Receiving {DeviceNameText.Text}'s screen."
                : $"Ready to receive from {DeviceNameText.Text}.";
            CastStateText.Visibility = Visibility.Visible;
            StartCastButton.Visibility = incoming != null && !inlineCast && !incoming.Window.IsViewing
                ? Visibility.Visible : Visibility.Collapsed;
            StartCastButton.Content = "Continue watching";
            return;
        }
        OutboundCastControlsPanel.Opacity = 1;
        CastControlsPanel.Opacity = 1;
        CastStateText.Visibility = Visibility.Visible;
        if (_googleCastRouteId != null && !googleRunningHere)
        {
            CastStateText.Text = "Stop the current Google Cast screen share before switching devices.";
            StartCastButton.Visibility = Visibility.Collapsed;
            CastControlsPanel.Visibility = Visibility.Collapsed;
            OutboundCastControlsPanel.Visibility = Visibility.Collapsed;
            return;
        }
        if (!choices[selected])
        {
            var name = selected == 0 ? "Mesh screen" : selected is 1 or 2 ? "Google Cast" : "Miracast";
            CastStateText.Text = selected == 1 && row?.GoogleCastRouteId != null && !GoogleCastMirror.IsEncoderAvailable
                ? "FFmpeg is missing. Install it or put ffmpeg.exe next to Mesh.App.exe to cast this PC screen."
                : selected == 0 && meshHint != null ? meshHint
                : "This device does not support " + name + ".";
            StartCastButton.Visibility = Visibility.Collapsed;
            CastControlsPanel.Visibility = Visibility.Collapsed;
            OutboundCastControlsPanel.Visibility = Visibility.Collapsed;
            return;
        }
        if (selected == 1)
        {
            var castStats = _googleCastMirror?.Snapshot();
            CastStateText.Text = googleRunningHere
                ? _googleCastReconfiguring ? "Applying cast settings to " + DeviceNameText.Text + "..."
                    : _googleCastMirror == null ? "Connecting to " + DeviceNameText.Text + "..."
                    : _googleCastConfirmed
                        ? $"This PC's screen is on {DeviceNameText.Text} " +
                          $"({castStats!.FramesPerSecond:0} fps, sound {(castStats.AudioActive ? "on" : "off")})." +
                          (castStats.AudioUnavailableReason is { } audioReason ? " Audio: " + audioReason : "")
                    : "Waiting for " + DeviceNameText.Text + " to receive the screen..."
                : _googleCastError ?? "";
            CastStateText.Visibility = CastStateText.Text.Length == 0 ? Visibility.Collapsed : Visibility.Visible;
            StartCastButton.Content = googleRunningHere
                ? _googleCastMirror == null && !_googleCastReconfiguring ? "Cancel" : "Stop casting"
                : "Cast this screen";
            StartCastButton.IsEnabled = !_googleCastStopping;
            StartCastButton.Visibility = Visibility.Visible;
            CastControlsPanel.Visibility = Visibility.Collapsed;
            OutboundCastControlsPanel.Visibility = Visibility.Visible;
            OutboundCastControlsPanel.IsEnabled = !googleRunningHere || _googleCastMirror != null;
            RenderOutboundCastSettings(PrepareOutboundSettings(googleCast: true));
            return;
        }
        if (selected == 2)
        {
            CastStateText.Text = $"Open the file in Chrome (Ctrl+O), choose Cast, then Sources > Cast tab and {DeviceNameText.Text}.";
            StartCastButton.Content = "Open Chrome";
            StartCastButton.Visibility = Visibility.Visible;
            CastControlsPanel.Visibility = Visibility.Collapsed;
            OutboundCastControlsPanel.Visibility = Visibility.Collapsed;
            return;
        }
        var cast = _castSession;
        var running = cast != null && cast.PeerUuid == _openPeerUuid;
        CastControlsPanel.Visibility = running ? Visibility.Visible : Visibility.Collapsed;
        // Outbound settings stay visible for a connected phone even before the cast runs:
        // the PC is the source, and the person should be able to set quality, the screen to
        // share and sound before pressing "Cast this screen", not only while it is already on.
        OutboundCastControlsPanel.Visibility = running ? Visibility.Collapsed : Visibility.Visible;
        OutboundCastControlsPanel.IsEnabled = true;
        if (running)
        {
            CastStateText.Text = CastInlineImage.Source == null
                ? $"Waiting for {DeviceNameText.Text}'s screen..."
                : $"{DeviceNameText.Text}'s screen is showing on this PC.";
            CastControlsPanel.Render(cast!.Settings);
            StartCastButton.Visibility = inlineCast || cast!.Window.IsViewing ? Visibility.Collapsed : Visibility.Visible;
            StartCastButton.Content = DeviceRow.UseRussian ? "Продолжить просмотр" : "Continue watching";
            return;
        }
        CastStateText.Text = _outboundCastId == null ? "" : _outboundMediaActive
            ? $"This PC's screen is being sent to {DeviceNameText.Text}."
            : $"Waiting for {DeviceNameText.Text} to receive this PC's screen.";
        CastStateText.Visibility = _outboundCastId == null ? Visibility.Collapsed : Visibility.Visible;
        StartCastButton.Visibility = Visibility.Visible;
        StartCastButton.Content = _outboundCastId == null ? "Cast this screen" : "Stop casting";
        RenderOutboundCastSettings(PrepareOutboundSettings(googleCast: false));
    }

    private CastSettings ReceiveCastDraft(string peerUuid)
    {
        if (_receiveCastDrafts.TryGetValue(peerUuid, out var saved)) return saved;
        var monitors = CastMonitors.Current();
        var primary = monitors.FirstOrDefault(m => m.IsPrimary) ?? monitors.FirstOrDefault();
        var draft = new CastSettings(50, false,
            new CastPlacement(CastPlacementMode.Window, primary?.Id ?? "", 0, 0,
                CastWindowSize.InApp, CastWindowSize.InApp), monitors);
        _receiveCastDrafts[peerUuid] = draft;
        return draft;
    }

    /// <summary>The settings an outbound cast starts from when nothing was chosen yet: quality
    /// 50, no sound, the primary screen. Kept in <see cref="_outboundCastSettings"/> so a
    /// control moved before the cast starts is not lost when StartOutboundCast runs.</summary>
    private CastSettings DefaultOutboundCastSettings()
    {
        var monitors = OutboundMonitors();
        var selected = monitors.FirstOrDefault(m => m.IsPrimary) ?? monitors.FirstOrDefault();
        return new CastSettings(50, false,
            new CastPlacement(CastPlacementMode.Window, selected?.Id ?? "", 0, 0,
                CastWindowSize.InApp, CastWindowSize.InApp), monitors);
    }

    private CastSettings PrepareOutboundSettings(bool googleCast)
    {
        var current = _outboundCastSettings ?? DefaultOutboundCastSettings();
        var monitors = OutboundMonitors().Where(m => !googleCast || m.Id != DesktopCaster.AllDisplaysId).ToArray();
        var monitorId = current.Placement.MonitorId;
        if (monitors.All(m => m.Id != monitorId))
            monitorId = monitors.FirstOrDefault(m => m.IsPrimary)?.Id ?? monitors.FirstOrDefault()?.Id ?? "";
        var settings = current with
        {
            Monitors = monitors,
            Placement = current.Placement with { MonitorId = monitorId }
        };
        _outboundCastSettings = settings;
        return settings;
    }

    /// <summary>The PC's screens as the sender advertises them to the phone: one entry per
    /// monitor, plus an "all displays" entry when there is more than one.</summary>
    private static IReadOnlyList<CastMonitor> OutboundMonitors()
    {
        var screens = Forms.Screen.AllScreens;
        var monitors = screens.Select((s, index) => new CastMonitor(s.DeviceName,
            $"Display {index + 1} ({s.Bounds.Width} × {s.Bounds.Height})" + (s.Primary ? " (Primary)" : ""),
            s.Bounds.Width, s.Bounds.Height, s.Primary)).ToList();
        if (screens.Length > 1)
        {
            var virtualScreen = Forms.SystemInformation.VirtualScreen;
            monitors.Add(new CastMonitor(DesktopCaster.AllDisplaysId,
                DeviceRow.UseRussian ? "Все экраны на одном устройстве" : "All displays on one screen",
                virtualScreen.Width, virtualScreen.Height, false));
        }
        return monitors;
    }

    private void RenderOutboundCastSettings(CastSettings settings)
    {
        _outboundRendering = true;
        try
        {
            OutboundQualitySelect.SelectedIndex = CastQualityTier.Index(settings.Quality);
            var monitorIds = OutboundMonitorSelect.Items.OfType<ComboBoxItem>()
                .Select(item => item.Tag as string).ToArray();
            if (!monitorIds.SequenceEqual(settings.Monitors.Select(m => m.Id)))
            {
                OutboundMonitorSelect.Items.Clear();
                foreach (var monitor in settings.Monitors)
                    OutboundMonitorSelect.Items.Add(new ComboBoxItem { Content = monitor.Name, Tag = monitor.Id });
            }
            OutboundMonitorSelect.SelectedItem = OutboundMonitorSelect.Items.OfType<ComboBoxItem>()
                .FirstOrDefault(item => (string?)item.Tag == settings.Placement.MonitorId);
            var phoneTarget = _deviceRows.FirstOrDefault(r => r.Uuid == _openPeerUuid)?.IsPhone == true;
            var receiverMonitors = phoneTarget ? null : _outboundReceiverMonitors;
            var multipleReceiverDisplays = receiverMonitors?.Count > 1;
            OutboundWindow.Visibility = phoneTarget ? Visibility.Collapsed : Visibility.Visible;
            OutboundHalf.Visibility = phoneTarget ? Visibility.Collapsed : Visibility.Visible;
            OutboundQuarter.Visibility = phoneTarget ? Visibility.Collapsed : Visibility.Visible;
            OutboundAll.Visibility = multipleReceiverDisplays ? Visibility.Visible : Visibility.Collapsed;
            OutboundFull.Visibility = multipleReceiverDisplays ? Visibility.Collapsed : Visibility.Visible;
            OutboundFullscreenMonitors.Children.Clear();
            if (multipleReceiverDisplays && receiverMonitors != null)
            {
                foreach (var (monitor, index) in receiverMonitors.Select((value, index) => (value, index)))
                {
                    var number = monitor.Id.Split("DISPLAY", StringSplitOptions.None).LastOrDefault();
                    if (!int.TryParse(number, out _)) number = (index + 1).ToString();
                    var icon = new Grid { Width = 26, Height = 26 };
                    icon.Children.Add(new System.Windows.Shapes.Rectangle
                    {
                        Stroke = Brush("TextPrimary"), StrokeThickness = 1.5,
                        StrokeDashArray = new DoubleCollection { 2, 2 }
                    });
                    icon.Children.Add(new TextBlock { Text = number, FontSize = 16,
                        HorizontalAlignment = HorizontalAlignment.Center,
                        VerticalAlignment = VerticalAlignment.Center });
                    var label = $"Full screen (display {number})";
                    var button = new RadioButton
                    {
                        Content = icon, ToolTip = label, Tag = monitor.Id,
                        GroupName = "OutboundViewSize", Style = (Style)FindResource("CastModeIcon")
                    };
                    System.Windows.Automation.AutomationProperties.SetName(button, label);
                    button.Checked += OutboundViewSizeChanged;
                    button.IsChecked = settings.Placement.Mode == CastPlacementMode.Fullscreen &&
                        (_outboundReceiverMonitorId ?? receiverMonitors[0].Id) == monitor.Id;
                    OutboundFullscreenMonitors.Children.Add(button);
                }
            }
            OutboundFullNumber.Visibility = Visibility.Collapsed;
            OutboundFullSingleFrame.Visibility = Visibility.Visible;
            OutboundAllDisplaysIcon.Visibility = Visibility.Collapsed;
            var fullScreenLabel = "Full screen";
            OutboundFull.ToolTip = fullScreenLabel;
            System.Windows.Automation.AutomationProperties.SetName(OutboundFull, fullScreenLabel);
            OutboundViewSizePanel.Visibility = CastTechnologySelect.SelectedIndex == 0
                ? Visibility.Visible : Visibility.Collapsed;
            var sizeButton = settings.Placement.Mode == CastPlacementMode.AllMonitors ? OutboundAll
                : settings.Placement.Mode == CastPlacementMode.Fullscreen ? OutboundFull
                : settings.Placement.Width == CastWindowSize.InApp ? OutboundInApp
                : settings.Placement.Width == CastWindowSize.Half ? OutboundHalf
                : settings.Placement.Width == CastWindowSize.Quarter ? OutboundQuarter : OutboundWindow;
            if (!multipleReceiverDisplays || settings.Placement.Mode != CastPlacementMode.Fullscreen)
                sizeButton.IsChecked = true;
            OutboundAudioCheck.IsChecked = settings.Audio;
        }
        finally { _outboundRendering = false; }
    }

    private void UpdateOutboundCastSettings(Func<CastSettings, CastSettings> change)
    {
        var current = _outboundCastSettings ?? DefaultOutboundCastSettings();
        var next = change(current);
        Volatile.Write(ref _outboundCastSettings, next);
        RenderOutboundCastSettings(next);
        if (_outboundCastId is { } id && _meshSession?.State == MeshSessionState.Connected)
        {
            var receiverMonitors = _outboundReceiverMonitors;
            var outbound = receiverMonitors is { Count: > 0 }
                ? next with { Monitors = receiverMonitors,
                    Placement = next.Placement with
                    {
                        MonitorId = _outboundReceiverMonitorId ?? receiverMonitors[0].Id
                    } }
                : next;
            _ = _meshSession.SendAsync(new CastSettingsMessage(id, outbound));
        }
        if (_googleCastRouteId != null && !_googleCastStopping)
        {
            _googleCastSettingsVersion++;
            _googleCastSettingsTimer.Stop();
            if (_googleCastMirror != null && !_googleCastReconfiguring)
                _googleCastSettingsTimer.Start();
        }
    }

    private void OutboundQualityChanged(object sender, SelectionChangedEventArgs e)
    {
        if (!_outboundRendering && OutboundQualitySelect?.SelectedIndex >= 0)
            UpdateOutboundCastSettings(s => s with { Quality = CastQualityTier.Values[OutboundQualitySelect.SelectedIndex] });
    }

    private void OutboundMonitorChanged(object sender, SelectionChangedEventArgs e)
    {
        if (!_outboundRendering && OutboundMonitorSelect?.SelectedItem is ComboBoxItem { Tag: string id })
            UpdateOutboundCastSettings(s => s with { Placement = s.Placement with { MonitorId = id } });
    }

    private void OutboundViewSizeChanged(object sender, RoutedEventArgs e)
    {
        if (_outboundRendering || OutboundFull == null) return;
        if (sender is RadioButton { Tag: string receiverMonitorId })
            _outboundReceiverMonitorId = receiverMonitorId;
        UpdateOutboundCastSettings(s => s with { Placement = sender switch
        {
            RadioButton button when button == OutboundInApp => CastWindowSize.Window(s.Placement, CastWindowSize.InApp),
            RadioButton button when button == OutboundAll => s.Placement with { Mode = CastPlacementMode.AllMonitors },
            RadioButton button when button == OutboundFull || button.Tag is string =>
                s.Placement with { Mode = CastPlacementMode.Fullscreen },
            RadioButton button when button == OutboundHalf => CastWindowSize.Window(s.Placement, CastWindowSize.Half),
            RadioButton button when button == OutboundQuarter => CastWindowSize.Window(s.Placement, CastWindowSize.Quarter),
            _ => CastWindowSize.Window(s.Placement, 0)
        } });
    }

    private void OutboundAudioChanged(object sender, RoutedEventArgs e)
    {
        if (!_outboundRendering && OutboundAudioCheck != null)
            UpdateOutboundCastSettings(s => s with { Audio = OutboundAudioCheck.IsChecked == true });
    }

    private void CastTechnologySelect_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (_popup != null) RefreshCastSection();
    }

    private int CastDirection(string? peerUuid) => peerUuid != null && _castDirections.TryGetValue(peerUuid, out var mode)
        ? mode : 1;

    private bool IsPeerSharingScreen(string peerUuid) =>
        _meshPeerUuid == peerUuid && _meshSession?.State == MeshSessionState.Connected &&
        (_castSession?.PeerUuid == peerUuid ||
        _pendingInboundCast is { } pending && pending.PeerUuid == peerUuid &&
        ReferenceEquals(pending.Session, _meshSession) && pending.Session.State == MeshSessionState.Connected);

    private void SendCastState()
    {
        var session = _meshSession;
        var peerUuid = _meshPeerUuid;
        if (session?.State != MeshSessionState.Connected || peerUuid == null) return;
        if (_discovered.TryGetValue(peerUuid, out var peer) && peer.SupportsCastState)
            _ = session.SendAsync(new CastStateMessage(_outboundCastId ?? "",
                _castSession?.PeerUuid == peerUuid ? _castSession.CastId : ""));
        else if (_outboundCastId is { } outbound)
            _ = session.SendAsync(new CastStartMessage(outbound));
    }

    private void OnCastStateReceived(CastStateMessage state, string peerUuid, string peerName,
        MeshSession session)
    {
        if (!ReferenceEquals(session, _meshSession) || peerUuid != _meshPeerUuid) return;
        var announced = state.OutgoingId;
        if (announced.Length == 0)
        {
            if (_castSession?.PeerUuid == peerUuid) EndCast(_castSession.CastId, "The sender stopped casting.");
            if (_pendingInboundCast is { } pending && pending.PeerUuid == peerUuid)
            {
                _pendingInboundCast = null;
                RebuildDeviceRows();
                RefreshCastSection();
            }
            return;
        }
        if (_castSession is { } receiving && receiving.CastId == announced)
        {
            // An offer is not proof that the separate media connection succeeded.
            // Repeat readiness while waiting, including after a control reconnect.
            if (!receiving.MediaConnected)
                _ = session.SendAsync(new CastReadyMessage(announced, receiving.Port, receiving.Token));
            return;
        }
        if (_pendingInboundCast is { } existing && existing.PeerUuid == peerUuid &&
            existing.Message.CastId == announced) return;
        if (_castSession?.PeerUuid == peerUuid) EndCast(_castSession.CastId, "Another cast started.");
        _pendingInboundCast = null;
        OnCastStartReceived(new CastStartMessage(announced), peerUuid, peerName, session);
    }

    private void CastDirectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (_renderingCastDirection || _openPeerUuid == null || CastDirectionSelect.SelectedIndex < 0) return;
        var mode = CastDirectionSelect.SelectedIndex;
        _castDirections[_openPeerUuid] = mode;
        if (mode != 2) CastTechnologySelect.SelectedIndex = 0;
        if (mode == 0 && _castSession?.PeerUuid == _openPeerUuid && _castSession is { } incoming)
        {
            if (_meshSession != null && _meshPeerUuid == incoming.PeerUuid)
                _pendingInboundCast = (new CastStartMessage(incoming.CastId), incoming.PeerUuid,
                    _meshPeerName ?? incoming.PeerUuid, _meshSession);
            EndCast(incoming.CastId, "Reception was turned off.");
        }
        if (mode == 1 && _pendingInboundCast is { } pending && pending.PeerUuid == _openPeerUuid)
            OnCastStartReceived(pending.Message, pending.PeerUuid, pending.PeerName, pending.Session);
        if (mode != 2 && _outboundCastId != null && _meshPeerUuid == _openPeerUuid)
            StopOutboundCast("Casting was turned off.");
        if (mode != 2 && _googleCastTargetUuid == _openPeerUuid && _googleCastRouteId != null)
            _ = StopGoogleCastMirrorAsync();
        RefreshCastSection();
    }

    private void StartCastButton_Click(object sender, RoutedEventArgs e)
    {
        if (_castSession != null) { _castSession.Window.ResumeViewing(_castSession.Settings); return; }
        if (_outboundCastId != null) { StopOutboundCast("Stopped on this PC."); return; }
        if (_googleCastRouteId != null) { _ = StopGoogleCastMirrorAsync(); return; }
        if (CastTechnologySelect.SelectedIndex == 1)
        {
            var castRow = _deviceRows.FirstOrDefault(r => r.Uuid == _openPeerUuid);
            if (castRow?.GoogleCastRouteId is { } routeId && _castDiscovered.TryGetValue(routeId, out var route))
                _googleCastStartTask = StartGoogleCastMirrorAsync(castRow, route);
            return;
        }
        if (CastTechnologySelect.SelectedIndex == 2)
        {
            OpenChromeForCast();
            return;
        }
        var row = _deviceRows.FirstOrDefault(r => r.Uuid == _openPeerUuid);
        if (row?.SupportsCast == true && row.SupportsJpeg && row.IsConnectedNow)
            StartOutboundCast(row);
    }

    private async Task StartGoogleCastMirrorAsync(DeviceRow row, DiscoveredDevice route)
    {
        if (_castSession != null || _outboundCastId != null || _googleCastRouteId != null)
        {
            ShowToast("Stop the current cast first.");
            return;
        }
        var launch = CancellationTokenSource.CreateLinkedTokenSource(_shutdown.Token);
        _googleCastLaunch = launch;
        _googleCastRoute = route;
        _googleCastRouteId = route.Uuid;
        _googleCastTargetUuid = row.Uuid;
        _googleCastConfirmed = false;
        _googleCastError = null;
        _googleCastStartedAt = DateTimeOffset.UtcNow;
        RebuildDeviceRows();
        RefreshCastSection();
        try
        {
            var settings = _outboundCastSettings ?? DefaultOutboundCastSettings();
            var mirror = await GoogleCastMirror.StartAsync(route, settings, launch.Token);
            if (launch.IsCancellationRequested)
            {
                await mirror.DisposeAsync();
                return;
            }
            _googleCastMirror = mirror;
            _googleCastAppliedSettings = settings;
            WatchGoogleCastFaults(mirror);
            _googleCastStatsTimer.Start();
            RefreshCastSection();
        }
        catch (OperationCanceledException) when (launch.IsCancellationRequested) { }
        catch (Exception ex) { _googleCastError = "Google Cast failed: " + ex.Message; }
        finally
        {
            if (ReferenceEquals(_googleCastLaunch, launch)) _googleCastLaunch = null;
            launch.Dispose();
            if (_googleCastMirror == null && !_googleCastStopping)
            {
                _googleCastRouteId = null;
                _googleCastRoute = null;
                _googleCastTargetUuid = null;
                RebuildDeviceRows();
                RefreshCastSection();
            }
        }
    }

    private void WatchGoogleCastFaults(MirroringSession mirror) =>
        mirror.Faulted += reason => Dispatcher.InvokeAsync(() =>
        {
            if (!ReferenceEquals(_googleCastMirror, mirror)) return;
            DebugLog.Write("Google Cast stopped: " + reason);
            _ = StopGoogleCastMirrorAsync("Google Cast stopped: " + reason);
        });

    private async Task ReconfigureGoogleCastAsync()
    {
        var old = _googleCastMirror;
        var route = _googleCastRoute;
        if (old == null || route == null) return;

        var version = _googleCastSettingsVersion;
        _googleCastReconfiguring = true;
        try
        {
            var settings = _outboundCastSettings ?? DefaultOutboundCastSettings();
            if (_googleCastAppliedSettings is { } applied &&
                settings.Quality == applied.Quality && settings.Audio == applied.Audio &&
                settings.Placement.MonitorId != applied.Placement.MonitorId)
            {
                var display = DisplayEnumerator.Enumerate()
                    .FirstOrDefault(d => d.Name == settings.Placement.MonitorId);
                if (display != null)
                {
                    try
                    {
                        if (await old.TrySwitchDisplayAsync(display))
                        {
                            _googleCastAppliedSettings = settings;
                            RefreshCastSection();
                            return;
                        }
                    }
                    catch (Exception ex)
                    {
                        _googleCastError = "Could not switch screen: " + ex.Message;
                        RefreshCastSection();
                        return;
                    }
                }
            }

            _googleCastStatsTimer.Stop();
            _googleCastMirror = null;
            _googleCastConfirmed = false;
            RebuildDeviceRows();
            RefreshCastSection();
            await old.DisposeAsync();
            if (_googleCastStopping) return;

            using var cancel = CancellationTokenSource.CreateLinkedTokenSource(_shutdown.Token);
            _googleCastReconfigureCancel = cancel;
            // The Cast receiver can briefly reject a new launch while its previous
            // mirroring app is still shutting down.
            await Task.Delay(900, cancel.Token);
            MirroringSession next;
            try { next = await GoogleCastMirror.StartAsync(route, settings, cancel.Token); }
            catch (InvalidOperationException ex) when (ex.Message.Contains("SYSTEM_ERROR", StringComparison.Ordinal))
            {
                await Task.Delay(1400, cancel.Token);
                next = await GoogleCastMirror.StartAsync(route, settings, cancel.Token);
            }
            if (_googleCastStopping)
            {
                await next.DisposeAsync();
                return;
            }
            _googleCastMirror = next;
            _googleCastAppliedSettings = settings;
            WatchGoogleCastFaults(next);
            _googleCastStartedAt = DateTimeOffset.UtcNow;
            _googleCastStatsTimer.Start();
        }
        catch (OperationCanceledException) when (_googleCastStopping) { }
        catch (Exception ex)
        {
            if (!_googleCastStopping)
            {
                _googleCastError = "Could not apply cast settings: " + ex.Message;
                _googleCastRouteId = null;
                _googleCastRoute = null;
                _googleCastTargetUuid = null;
            }
        }
        finally
        {
            _googleCastReconfigureCancel = null;
            _googleCastReconfiguring = false;
            RebuildDeviceRows();
            RefreshCastSection();
            if (!_googleCastStopping && _googleCastMirror != null && version != _googleCastSettingsVersion)
                _googleCastSettingsTimer.Start();
        }
    }

    private async Task StopGoogleCastMirrorAsync(string? failure = null)
    {
        if (_googleCastStopping || _googleCastRouteId == null) return;
        _googleCastStopping = true;
        _googleCastStatsTimer.Stop();
        _googleCastSettingsTimer.Stop();
        _googleCastLaunch?.Cancel();
        _googleCastReconfigureCancel?.Cancel();
        RefreshCastSection();
        try
        {
            if (_googleCastStartTask is { } starting) await starting;
            if (_googleCastReconfigureTask is { } reconfiguring) await reconfiguring;
            _googleCastStartTask = null;
            _googleCastReconfigureTask = null;
            var mirror = _googleCastMirror;
            _googleCastMirror = null;
            if (mirror != null) await mirror.DisposeAsync();
        }
        catch (Exception ex) { failure = "Could not stop Google Cast: " + ex.Message; }
        finally
        {
            _googleCastRouteId = null;
            _googleCastRoute = null;
            _googleCastTargetUuid = null;
            _googleCastConfirmed = false;
            _googleCastStopping = false;
            _googleCastError = failure;
            RebuildDeviceRows();
            RefreshCastSection();
        }
    }

    private void GoogleCastStatsTick(object? sender, EventArgs e)
    {
        var mirror = _googleCastMirror;
        if (mirror == null) return;
        var stats = mirror.Snapshot();
        if (stats.ReceiverAcknowledged && !_googleCastConfirmed)
        {
            _googleCastConfirmed = true;
            RebuildDeviceRows();
            ShowToast("Sharing this PC's screen with " + mirror.Device.FriendlyName + ".");
        }
        if (!stats.ReceiverAcknowledged && DateTimeOffset.UtcNow - _googleCastStartedAt > TimeSpan.FromSeconds(15))
        {
            _ = StopGoogleCastMirrorAsync("The TV did not confirm the screen stream.");
            return;
        }
        if (_openPeerUuid == _googleCastTargetUuid && CastTechnologySelect.SelectedIndex == 1)
            RefreshCastSection();
    }

    private static string? FindChrome()
    {
        return new[]
        {
            Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ProgramFiles),
                "Google", "Chrome", "Application", "chrome.exe"),
            Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ProgramFilesX86),
                "Google", "Chrome", "Application", "chrome.exe")
        }.FirstOrDefault(File.Exists);
    }

    private void OpenChromeForCast()
    {
        var chrome = FindChrome();
        if (chrome == null)
        {
            ShowToast("Google Chrome is not installed. Install it to cast this PC screen to a Google Cast TV.");
            return;
        }
        try
        {
            System.Diagnostics.Process.Start(new System.Diagnostics.ProcessStartInfo(chrome, "--new-window chrome://newtab")
            {
                UseShellExecute = true
            });
        }
        catch (Exception ex) { ShowToast("Could not open Chrome: " + ex.Message); }
    }

    /// <summary>A control on this PC moved: apply the whole record here — this device decides
    /// where its own window goes — and send what was actually applied to the phone.</summary>
    private void SendCastSettings(Func<CastSettings, CastSettings> change)
    {
        var cast = _castSession;
        if (cast == null)
        {
            if (_openPeerUuid is { } peer && CastDirection(peer) == 1)
            {
                var draft = change(ReceiveCastDraft(peer));
                var monitors = CastMonitors.Current();
                _receiveCastDrafts[peer] = draft with
                {
                    Placement = CastSettings.CorrectPlacement(draft.Placement, monitors),
                    Monitors = monitors
                };
                RefreshCastSection();
            }
            return;
        }
        var previousPlacement = cast.Settings.Placement;
        var applied = cast.Apply(change(cast.Settings));
        _receiveCastDrafts[cast.PeerUuid] = applied;
        RefreshCastSection();
        RaiseInlineViewer(previousPlacement, applied.Placement, cast.PeerUuid);
        var session = _meshSession;
        if (session != null && _meshPeerUuid == cast.PeerUuid)
            _ = session.SendAsync(new CastSettingsMessage(cast.CastId, applied));
    }

    private void RaiseInlineViewer(CastPlacement previous, CastPlacement current, string peerUuid)
    {
        // The receiving device owns navigation. A sender's placement change only updates
        // the viewer when its page is already open; it never steals focus or changes tabs.
    }

    /// <summary>The peer wants to put its screen on this PC. The devices are already paired and
    /// connected and Android has already made the person confirm the capture, so this does not
    /// ask again: it opens the media listener and answers with the port and one-time token the
    /// sender needs (see the design document). A current outbound cast blocks reception;
    /// an older inbound cast is replaced.</summary>
    private void OnCastStartReceived(CastStartMessage message, string peerUuid, string peerName, MeshSession session)
    {
        if (!ReferenceEquals(session, _meshSession) || peerUuid != _meshPeerUuid) return;
        if (string.IsNullOrWhiteSpace(message.CastId)) return;
        if (CastDirection(peerUuid) != 1)
        {
            _pendingInboundCast = (message, peerUuid, peerName, session);
            RebuildDeviceRows();
            RefreshCastSection();
            return;
        }
        if (_outboundCastId != null || _googleCastRouteId != null)
        {
            _ = session.SendAsync(new CastStopMessage(message.CastId, "Stop the current cast before receiving another screen."));
            return;
        }
        if (_castSession is { } existingCast && existingCast.CastId == message.CastId)
        {
            _ = session.SendAsync(new CastReadyMessage(message.CastId, existingCast.Port, existingCast.Token));
            return;
        }
        EndCast(_castSession?.CastId, "Another cast started.");

        var fingerprint = PairedDeviceStore.Find(_pairedDevicesPath, peerUuid)?.Fingerprint;
        if (fingerprint == null)
        {
            _ = session.SendAsync(new CastStopMessage(message.CastId, "This device is not paired any more."));
            return;
        }
        _pendingInboundCast = null;

        var cast = CastSession.Create(message.CastId, peerUuid, peerName, fingerprint, _identity);
        _receiveCastDrafts[peerUuid] = cast.Apply(ReceiveCastDraft(peerUuid));
        cast.SettingsCorrected += settings => Dispatcher.InvokeAsync(() =>
        {
            RefreshCastSection();
            if (_meshPeerUuid == peerUuid && _meshSession is { } active)
                _ = active.SendAsync(new CastSettingsMessage(message.CastId, settings));
        });
        cast.Ended += reason => Dispatcher.InvokeAsync(() =>
        {
            if (_castSession?.CastId != message.CastId) return;
            _castSession = null;
            CastInlineImage.Source = null;
            RebuildDeviceRows();
            RefreshCastSection();
            if (_meshPeerUuid == peerUuid && _meshSession is { } active)
                _ = active.SendAsync(new CastStopMessage(message.CastId, reason));
        });

        cast.Window.SettingsChanged += SendCastSettings;
        cast.Window.PictureChanged += source =>
        {
            if (_castSession != cast) return;
            var frameAvailabilityChanged = (CastInlineImage.Source == null) != (source == null);
            CastInlineImage.Source = source;
            if (frameAvailabilityChanged) RefreshCastSection();
        };
        cast.Window.ViewingChanged += () => Dispatcher.InvokeAsync(() =>
        {
            if (_castSession != cast) return;
            RebuildDeviceRows();
            RefreshCastSection();
        });
        cast.AudioFailed += reason => Dispatcher.InvokeAsync(() =>
        {
            if (_castSession?.CastId != message.CastId) return;
            SendCastSettings(s => s with { Audio = false });
            ShowToast(reason);
        });
        _castSession = cast;
        CastInlineImage.Source = null;
        cast.Start();
        RebuildDeviceRows();
        RefreshCastSection();
        _ = session.SendAsync(new CastReadyMessage(message.CastId, cast.Port, cast.Token));
        // The monitor list is this device's to tell, so the phone can offer it right away.
        _ = session.SendAsync(new CastSettingsMessage(message.CastId, cast.Settings));
    }

    private void OnCastSettingsReceived(CastSettingsMessage message, MeshSession session)
    {
        if (!ReferenceEquals(session, _meshSession)) return;
        if (_outboundCastId == message.CastId && _outboundCastSettings is { } outbound)
        {
            _outboundReceiverMonitors = message.Settings.Monitors;
            _outboundReceiverMonitorId = message.Settings.Placement.MonitorId;
            // A receiver advertises its own displays. Keep our source monitor list while
            // accepting picture, sound and receiver-window changes from that device.
            var accepted = outbound with
            {
                Quality = message.Settings.Quality,
                Audio = message.Settings.Audio,
                Placement = outbound.Placement with
                {
                    Mode = message.Settings.Placement.Mode,
                    Width = message.Settings.Placement.Width,
                    Height = message.Settings.Placement.Height
                }
            };
            Volatile.Write(ref _outboundCastSettings, accepted);
            RefreshCastSection();
            return;
        }
        var cast = _castSession;
        if (cast == null || cast.CastId != message.CastId) return; // a cast that already ended
        var sameReceiverMonitors = message.Settings.Monitors.Select(m => m.Id)
            .SequenceEqual(cast.Settings.Monitors.Select(m => m.Id));
        var requested = sameReceiverMonitors ? message.Settings : cast.Settings with
        {
            Quality = message.Settings.Quality,
            Audio = message.Settings.Audio
        };
        var previousPlacement = cast.Settings.Placement;
        var applied = cast.Apply(requested);
        _receiveCastDrafts[cast.PeerUuid] = applied;
        if (!sameReceiverMonitors && _meshPeerUuid == cast.PeerUuid && _meshSession is { } activeSession)
            _ = activeSession.SendAsync(new CastSettingsMessage(message.CastId, applied));
        RefreshCastSection();
        RaiseInlineViewer(previousPlacement, applied.Placement, cast.PeerUuid);
    }

    /// <summary>Ends the cast with this id, if it is the one running. Used by a stop from the
    /// peer, by the session dropping, and by unpairing or blacklisting the device.</summary>
    private void ClearSessionCast(string reason)
    {
        _pendingInboundCast = null;
        StopOutboundCast(reason);
        EndCast(null, reason);
        CastInlineImage.Source = null;
        RefreshCastSection();
    }

    private void EndCast(string? castId, string reason)
    {
        var cast = _castSession;
        if (cast == null || (castId != null && cast.CastId != castId)) return;
        _castSession = null;
        CastInlineImage.Source = null;
        cast.Window.ShowState(reason);
        cast.Dispose();
        RebuildDeviceRows();
        RefreshCastSection();
    }

    /// <summary>Merges the peer's own history for this conversation into ours, deduping by
    /// <see cref="ChatMessage.MsgId"/>. Restores a chat after we unpaired and re-paired with the
    /// same device (see UnpairDeviceAsync).</summary>
    private void OnChatHistorySyncReceived(ChatHistorySyncMessage sync, string peerUuid, string peerName)
    {
        var anyNew = false;
        foreach (var remoteEntry in sync.Entries)
        {
            var label = remoteEntry.SenderUuid == _selfUuid ? _selfName : peerName;
            try
            {
                if (ChatHistoryStore.Insert(_chatDbPath, remoteEntry.Id, peerUuid, remoteEntry.SenderUuid, label,
                        remoteEntry.Text, remoteEntry.Timestamp) != null)
                {
                    anyNew = true;
                }
            }
            catch (Exception ex)
            {
                DebugLog.Write($"OnChatHistorySyncReceived: Insert failed {ex.GetType().Name}: {ex.Message}");
            }
        }
        if (!anyNew) return;
        Dispatcher.InvokeAsync(() => ReloadChat(peerUuid));
    }

    // IPairingPrompt -------------------------------------------------------------------

    public Task<bool> ConfirmCertificateChangedAsync(string peerName, CancellationToken ct) =>
        ShowConfirmAsync("Certificate changed",
            $"Certificate changed for {peerName} — re-pair?\n\nThis device no longer presents the " +
            "certificate you paired with. Only continue if you know why (e.g. the app was reinstalled).",
            "Re-pair", "Cancel", ct);

    public Task<bool> ConfirmPinAsync(string peerName, string pin, CancellationToken ct) =>
        ShowConfirmAsync("Pairing request", $"Code: {pin}", "Allow", "Deny", ct,
            keepOpenOnYes: true, onCancelWhileConnecting: () => _pendingIncomingSession?.Dispose());

    /// <summary>Dialer side: the listener has just approved, so the "Connecting..." placeholder
    /// gives way to the code prompt. Resolves null on Cancel or when <paramref name="ct"/> fires.</summary>
    public Task<string?> EnterPinAsync(string peerName, CancellationToken ct)
    {
        _pendingConnectingDialog?.Close();
        _pendingConnectingDialog = null;
        var answer = new TaskCompletionSource<string?>();
        var dialog = new DarkDialog(DialogLayer, "Enter code", $"Code from {peerName}",
            "Submit", "Cancel", inputText: "");
        dialog.Input!.FontSize = 28;
        dialog.Input.MinHeight = 56;
        dialog.Input.HorizontalContentAlignment = HorizontalAlignment.Center;
        dialog.Input.MaxLength = 6;
        dialog.PositiveClicked += () =>
        {
            answer.TrySetResult(dialog.Input!.Text.Trim());
            dialog.Close();
        };
        dialog.NegativeClicked += dialog.Close;
        dialog.Closed += () => answer.TrySetResult(null); // no-op if Submit already answered
        var registration = ct.Register(() => Dispatcher.InvokeAsync(dialog.Close));
        _ = answer.Task.ContinueWith(_ => registration.Dispose(), TaskScheduler.Default);
        dialog.Show();
        return answer.Task;
    }

    /// <summary>Listener side, already-trusted peer, manual Connect only: lightweight "X wants to
    /// connect, allow?" with no PIN — trust is already established.</summary>
    public Task<bool> ConfirmReconnectAsync(string peerName, CancellationToken ct) =>
        ShowConfirmAsync("Connect?", $"{peerName} wants to connect. Allow?", "Allow", "Deny", ct);

    /// <summary>
    /// Shows a yes/no dialog and resolves once an answer is known (closing it any other way, or
    /// <paramref name="ct"/> firing, counts as no).
    /// <paramref name="keepOpenOnYes"/> (PIN confirm only): "yes" does not close the dialog — its
    /// positive button turns into a disabled "Connecting" and the negative one into "Cancel",
    /// and the dialog is tracked in <see cref="_pendingConfirmDialog"/> for HandleIncomingAsync's
    /// finally to close once the pairing attempt actually finishes.
    /// <paramref name="onCancelWhileConnecting"/> fires if the user clicks that Cancel during the
    /// wait — the answer stays "yes", this just lets the caller abort the attempt (close the socket).
    /// </summary>
    private Task<bool> ShowConfirmAsync(string title, string message, string yes, string no, CancellationToken ct,
        bool keepOpenOnYes = false, Action? onCancelWhileConnecting = null)
    {
        var answer = new TaskCompletionSource<bool>();
        var dialog = new DarkDialog(DialogLayer, title, message, yes, no);
        var connecting = false;
        dialog.PositiveClicked += () =>
        {
            // Answer first, close second: Close() raises Closed synchronously, and that handler
            // records the "no" that dismissing a dialog without answering means. Whichever call
            // lands first is the answer, so closing first would turn every "yes" into a "no".
            answer.TrySetResult(true);
            if (keepOpenOnYes)
            {
                connecting = true;
                dialog.SetPositive("Connecting", enabled: false);
                dialog.SetNegative("Cancel");
                _pendingConfirmDialog = dialog;
            }
            else
            {
                dialog.Close();
            }
        };
        dialog.NegativeClicked += () =>
        {
            if (connecting) onCancelWhileConnecting?.Invoke();
            answer.TrySetResult(false); // no-op once "yes" was already given
            dialog.Close();
        };
        dialog.Closed += () => answer.TrySetResult(false);
        var registration = ct.Register(() => Dispatcher.InvokeAsync(() =>
        {
            if (!connecting) dialog.Close();
        }));
        _ = answer.Task.ContinueWith(_ => registration.Dispose(), TaskScheduler.Default);
        dialog.Show();
        return answer.Task;
    }

    // Window -------------------------------------------------------------------------------

    [DllImport("dwmapi.dll")]
    private static extern int DwmSetWindowAttribute(IntPtr hwnd, int attribute, ref int value, int size);

    /// <summary>Dark title bar in the header color, so the window frame matches the app.
    /// Windows 10 honors only the dark-mode flag, Windows 11 also the caption color; failures are
    /// ignored — the frame just stays light.</summary>
    private void ApplyDarkTitleBar()
    {
        const int useImmersiveDarkMode = 20;
        const int captionColor = 35;
        var hwnd = new WindowInteropHelper(this).Handle;
        var enabled = 1;
        DwmSetWindowAttribute(hwnd, useImmersiveDarkMode, ref enabled, sizeof(int));
        var header = ((SolidColorBrush)Brush("BgHeader")).Color;
        var colorRef = header.R | (header.G << 8) | (header.B << 16);
        DwmSetWindowAttribute(hwnd, captionColor, ref colorRef, sizeof(int));
    }

    private static Brush Brush(string key) => (Brush)Application.Current.FindResource(key);

    private void BindExplorer()
    {
        _localExplorer ??= new ExplorerEndpoint((packet, token) => _localExplorerStore.ExecuteAsync(packet, token));
        var device = _openPeerUuid != null && _discovered.TryGetValue(_openPeerUuid, out var found) ? found : null;
        var compatible = device?.SupportsSharedFolder == true;
        if (compatible && device!.SupportsShareState) compatible = _sharing.Remote(_openPeerUuid!);
        if (_meshPeerUuid == _openPeerUuid && _explorerPeer != null)
        {
            _explorerPeer.RemoteSupported = compatible;
        }
        var shared = compatible && _meshPeerUuid == _openPeerUuid && _meshSession?.State == MeshSessionState.Connected
            ? _explorerPeer?.Remote : null;
        var peerId = _openPeerUuid ?? "";
        ExplorerSection.Bind(shared, peerId, device?.Name ?? PairedDeviceStore.Find(_pairedDevicesPath, peerId)?.Name
            ?? _meshPeerName ?? "Device", _drives,
            _sharing.Own(peerId), _sharing.Granted(peerId) || _drives.LetterFor(peerId) != null,
            _meshPeerUuid == peerId && _meshSession?.State == MeshSessionState.Connected && _sharing.Remote(peerId),
            enabled => SetSharing(peerId, enabled), () => RequestSharing(peerId));
    }

    private void RequestSharing(string peerId)
    {
        if (_meshPeerUuid != peerId || _meshSession?.State != MeshSessionState.Connected)
        { ShowToast(_language == "ru" ? "Подключитесь к устройству по Mesh" : "Connect to the device via Mesh"); return; }
        _ = _meshSession.SendAsync(new ShareRequestMessage());
    }

    private void OnShareRequestReceived(string peerId, string peerName, MeshSession session)
    {
        if (!ReferenceEquals(session, _meshSession) || _meshPeerUuid != peerId) return;
        if (!IsVisible) RestoreFromTray();
        else Activate();
        var dialog = new DarkDialog(DialogLayer, _language == "ru" ? "Общий доступ" : "Shared folder",
            _language == "ru" ? $"{peerName} запрашивает доступ к вашей папке." : $"{peerName} requests access to your folder.",
            _language == "ru" ? "Разрешить" : "Allow", _language == "ru" ? "Отклонить" : "Decline");
        dialog.PositiveClicked += () =>
        {
            try
            {
                SetSharing(peerId, true);
                _ = session.SendAsync(new ShareReplyMessage(true));
            }
            catch (Exception ex)
            {
                ShowToast(ex.Message);
                _ = session.SendAsync(new ShareReplyMessage(false));
            }
            dialog.Close();
        };
        dialog.NegativeClicked += () => { _ = session.SendAsync(new ShareReplyMessage(false)); dialog.Close(); };
        dialog.Show();
    }

    private async void OnShareReplyReceived(string peerId, string peerName, bool accepted, MeshSession session)
    {
        if (!ReferenceEquals(session, _meshSession) || _meshPeerUuid != peerId) return;
        if (!accepted) { ShowToast(_language == "ru" ? "Запрос отклонён" : "Request declined"); return; }
        _sharing.SetGranted(peerId, peerName);
        _sharing.SetRemote(peerId, true, peerName);
        if (ExplorerSection.Visibility == Visibility.Visible) BindExplorer();
        try { await _drives.ConnectAsync(peerId, peerName); }
        catch (Exception ex) { DebugLog.Write("Network drive: " + ex); ShowToast("Network drive: " + ex.Message); }
        if (ExplorerSection.Visibility == Visibility.Visible) BindExplorer();
    }

    private void SetSharing(string peerId, bool enabled)
    {
        if (!Guid.TryParse(peerId, out _)) return;
        _sharing.SetOwn(peerId, enabled);
        if (_meshPeerUuid == peerId && _meshSession?.State == MeshSessionState.Connected)
        {
            var root = SharedFolder.OpenLocalInDocuments(_selfName);
            _explorerPeer?.Dispose();
            var current = _meshSession;
            _explorerPeer = new ExplorerPeer(new ExplorerStore(enabled ? new[] { root } : Array.Empty<string>()),
                packet => current.SendAsync(new ExplorerMessage(packet)));
            _driveRefresh.Start(peerId, _explorerPeer.Remote);
            if (_shareStatePeers.Contains(peerId) ||
                _discovered.TryGetValue(peerId, out var device) && device.SupportsShareState)
                _ = current.SendAsync(new ShareStateMessage(enabled));
        }
        BindExplorer();
    }

    private async void OnShareStateReceived(string peerId, string peerName, bool enabled, MeshSession session)
    {
        if (!ReferenceEquals(session, _meshSession) || _meshPeerUuid != peerId) return;
        var firstShareState = _shareStatePeers.Add(peerId);
        if (firstShareState && (!_discovered.TryGetValue(peerId, out var advertised) ||
            !advertised.SupportsShareState))
            _ = session.SendAsync(new ShareStateMessage(_sharing.Own(peerId)));
        _sharing.SetRemote(peerId, enabled, peerName);
        if (ExplorerSection.Visibility == Visibility.Visible) BindExplorer();
        try
        {
            if (enabled)
                await _drives.ConnectAsync(peerId, peerName);
            // Retain the drive letter. Windows reports it unavailable while its peer is offline.
        }
        catch (Exception ex) { DebugLog.Write("Network drive: " + ex); ShowToast("Network drive: " + ex.Message); }
        if (ExplorerSection.Visibility == Visibility.Visible) BindExplorer();
    }

    private async void GetClipboard_Click(object sender, RoutedEventArgs e)
    {
        var session = _meshSession;
        var peer = _clipboardPeer;
        var peerId = _openPeerUuid;
        _clipboardStatusTimer.Stop();
        GetClipboardButton.IsEnabled = false;
        ClipboardStatusText.Text = "Getting clipboard...";
        try
        {
            if (session?.State != MeshSessionState.Connected || peer == null || peerId != _meshPeerUuid)
                throw new IOException("Connect to this device first.");
            if (peerId == null || !_discovered.TryGetValue(peerId, out var device) || !device.SupportsClipboard)
                throw new IOException("Refresh devices and update Mesh on both devices to use clipboard sharing.");
            var text = await peer.RequestAsync(_shutdown.Token);
            if (!ReferenceEquals(session, _meshSession) || _openPeerUuid != peerId)
                throw new IOException("Device changed. Request the clipboard again.");
            System.Windows.Clipboard.SetText(text);
            ClipboardStatusText.Text = "Clipboard received.";
        }
        catch (TimeoutException) { ClipboardStatusText.Text = "No reply. Open Mesh on the other device and try again."; }
        catch (OperationCanceledException) { ClipboardStatusText.Text = "Clipboard request cancelled."; }
        catch (Exception ex) { ClipboardStatusText.Text = ex is IOException ? ex.Message : "Cannot access the clipboard. Try again."; }
        finally
        {
            GetClipboardButton.IsEnabled = true;
            _clipboardStatusTimer.Start();
        }
    }

    private async Task<ControlPacket> ServeRemoteControlAsync(MeshSession session, string peerName,
        ControlPacket request, CancellationToken token)
    {
        if (request.Op == ControlOp.Info) return new ControlPacket(Text: "Windows desktop");
        if (!ReferenceEquals(session, _meshSession) || session.State != MeshSessionState.Connected)
            throw new IOException("Device disconnected.");
        if (!_remoteControlAllowed)
        {
            await _remoteControlPromptGate.WaitAsync(token);
            try
            {
                if (!_remoteControlAllowed)
                {
                    var approved = await await Dispatcher.InvokeAsync(() => ShowConfirmAsync(
                        "Remote control", $"Allow {peerName} to view and control this PC?",
                        "Allow", "Deny", token));
                    if (!approved) throw new IOException("Remote control was denied on the PC.");
                    if (!ReferenceEquals(session, _meshSession)) throw new IOException("Device disconnected.");
                    _remoteControlAllowed = true;
                }
            }
            finally { _remoteControlPromptGate.Release(); }
        }
        return request.Op switch
        {
            ControlOp.DesktopFrame => new ControlPacket(Text: await Dispatcher.InvokeAsync(RemoteDesktopHost.CaptureJpeg)),
            ControlOp.PointerClick => await Dispatcher.InvokeAsync(() =>
            {
                RemoteDesktopHost.Click((int)(request.Number >> 32), (int)request.Number,
                    request.Arg == "right");
                return new ControlPacket(Text: "OK");
            }),
            ControlOp.PointerScroll => await Dispatcher.InvokeAsync(() =>
            {
                RemoteDesktopHost.Scroll((int)request.Number);
                return new ControlPacket(Text: "OK");
            }),
            ControlOp.TypeText => await Dispatcher.InvokeAsync(() =>
            {
                RemoteDesktopHost.Type(request.Text);
                return new ControlPacket(Text: "OK");
            }),
            _ => throw new IOException("Remote command is unavailable.")
        };
    }

    private void OnWindowClosed(object? sender, EventArgs e)
    {
        _castStateTimer.Stop();
        _trustProbeTimer.Stop();
        _googleCastStatsTimer.Stop();
        _googleCastSettingsTimer.Stop();
        _googleCastLaunch?.Cancel();
        _googleCastReconfigureCancel?.Cancel();
        if (_googleCastMirror is { } mirror) _ = mirror.DisposeAsync();
        _castSession?.Dispose();
        _castSession = null;
        NetworkChange.NetworkAddressChanged -= OnNetworkAddressChanged;
        _networkRefreshTimer.Stop();
        _clipboardStatusTimer.Stop();
        _driveRefresh.Dispose();
        _trayIcon?.Dispose();
        _webDav?.Dispose();
        _clipboardPeer?.Dispose();
        _controlPeer?.Dispose();
        _explorerPeer?.Dispose();
        _ = Task.Run(_localExplorerStore.Dispose);
        _shutdown.Cancel();
        _meshSession?.Dispose();
        _listener.Dispose();
        _discovery.Dispose();
    }
}
