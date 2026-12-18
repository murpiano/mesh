using System;

namespace Mesh.App;

/// <summary>
/// One row in the unified device list: every paired device (whether or not it is currently
/// visible over mDNS) plus every currently-discovered-but-unpaired device. Replaced wholesale in
/// <c>MainWindow</c>'s <c>ObservableCollection</c> whenever anything changes (mDNS, pairing,
/// session state, the row's popup opening or closing) — same "replace, don't mutate" convention
/// <c>DiscoveredDevice</c> already used, so no <c>INotifyPropertyChanged</c> plumbing is needed here.
/// Mirrors the Android app's DeviceRow.
/// </summary>
public sealed record DeviceRow(
    string Uuid,
    string Name,
    bool IsOnline,
    bool IsPaired,
    bool IsConnectedNow,
    bool IsConnecting,
    string IpAddress,
    int Port,
    bool IsHighlighted,
    bool SupportsCast,
    bool SupportsJpeg = false,
    bool IsReceivingMinimized = false)
{
    public static bool UseRussian { get; set; }
    public bool IsLanOnly => Uuid.StartsWith("lan:", StringComparison.Ordinal);
    public bool IsMesh => !IsLanOnly;
    /// <summary>The State column: empty when never paired, otherwise whichever of
    /// Connecting/Connected/Trusted currently applies.</summary>
    public string StateLabel => UseRussian
        ? (IsLanOnly || !IsPaired ? "Доступно" : IsConnecting ? "Подключение" : IsConnectedNow ? "Подключено" : "Сопряжено")
        : (IsLanOnly || !IsPaired ? "Available" : IsConnecting ? "Connecting" : IsConnectedNow ? "Connected" : "Trusted");

    public string InactiveStateLabel => UseRussian
        ? (IsPaired ? "Сопряжено" : "Доступно")
        : (IsPaired ? "Trusted" : "Available");
    public string ConnectedStateLabel => UseRussian ? "Подключено" : "Connected";
    public string[] StateOptions => IsLanOnly
        ? new[] { StateLabel }
        : IsConnecting || IsConnectedNow
            ? new[] { StateLabel, InactiveStateLabel }
            : new[] { StateLabel, ConnectedStateLabel };

    /// <summary>The row's 0/1 switch: on from the moment a connection starts until it is
    /// gone.</summary>
    public bool IsSwitchOn => IsConnecting || IsConnectedNow;
}
