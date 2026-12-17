<h1><img src="docs/logo.png" width="48" valign="middle" alt=""> Mesh</h1>

<p>
  <img src="docs/screenshot-desktop.png" width="100%" alt="Illustrative preview of the Windows Shared folders screen">
</p>

---

Mesh connects Windows PCs and Android phones on the same local network. Pair them to chat, share each device's local folder, and cast a screen between supported devices.

[![CI](https://github.com/murpiano/mesh/actions/workflows/ci.yml/badge.svg)](https://github.com/murpiano/mesh/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/murpiano/mesh?color=informational)](https://github.com/murpiano/mesh/releases/tag/v1.5.0)
[![License: MIT](https://img.shields.io/badge/license-MIT-informational)](LICENSE)

[Download](https://github.com/murpiano/mesh/releases/tag/v1.5.0)&emsp;[Demo](https://murpiano.github.io/mesh/)

[What you can do](#what-you-can-do)&emsp;[Install](#install)&emsp;[Rough edges](#rough-edges)

## What you can do

Open Mesh on both devices, select the other device, and enter the six-digit pairing code. Send text in Chat and request the other device's text clipboard. Each device has a `mesh-[device name]` folder. A shared phone folder can be pinned as a Windows network drive; a shared PC folder appears in Android storage while the devices are connected. Either device can cast its screen to the other, and compatible TVs can appear as casting destinations even without Mesh installed.

## Screenshots

The images are illustrative English-language interface previews with sample devices and files. The [interactive desktop settings preview](https://murpiano.github.io/mesh/) demonstrates the interface and authorship badge; device features require the installed apps.

<p>
  <img src="docs/screenshot-phone.png" width="392" alt="Illustrative preview of the Android Devices screen">
</p>

## How it works

### Pairing and discovery

The apps discover each other through mDNS on the local network. Pairing compares a six-digit code derived from both devices' certificates and fresh random values, then remembers the peer certificate. Later connections use that trust record.

### Shared folder

The Android folder is in shared storage; the Windows folder is in Documents. While both apps are connected and sharing is enabled, the Windows app maps the phone's folder through a local WebDAV bridge and the Android app mirrors the PC's folder into shared storage.

### Screen casting

The apps can cast a screen between paired devices after the required system confirmation. TV options use the routes available on the phone and TV; availability depends on the devices and network.

## Install

[Download](https://github.com/murpiano/mesh/releases/tag/v1.5.0)

### For users

Choose the file for your device. Each file installs or runs without internet access; the two devices need the same local network to connect.

| Device | File |
|---|---|
| Windows 10/11, x64 – installer | [Mesh-1.5.0-windows-x64-setup.exe](https://github.com/murpiano/mesh/releases/download/v1.5.0/Mesh-1.5.0-windows-x64-setup.exe) |
| Windows 10/11, x64 – portable | [Mesh-1.5.0-windows-x64.exe](https://github.com/murpiano/mesh/releases/download/v1.5.0/Mesh-1.5.0-windows-x64.exe) |
| Android 8.0 or newer | [Mesh-1.5.0-android.apk](https://github.com/murpiano/mesh/releases/download/v1.5.0/Mesh-1.5.0-android.apk) |

Run the Windows installer to add Mesh to the Start menu and Installed apps. The optional portable executable runs without installation. Install the APK on the phone. Windows may show a SmartScreen warning because the executable is unsigned. The Windows app can be set to launch at startup in Settings. Install a newer release over the existing app. A debug build is a separate Mesh Dev app with separate pairings.

To remove Mesh, uninstall it from Windows Installed apps, or delete the portable executable, and uninstall the Android app. Windows settings and pairings remain in `%AppData%\Mesh`; the phone's `mesh-[device name]` folder remains in shared storage. Remove any pinned network drive from Mesh or File Explorer when no longer needed.

### For developers

Requires the .NET 8 SDK on Windows for the desktop app, and JDK 17 plus the Android SDK for the phone app. The release workflow builds a Windows installer, a portable executable, and a signed Android APK.

```bash
git clone https://github.com/murpiano/mesh.git
cd mesh

dotnet test src/windows/Mesh.sln
dotnet publish src/windows/Mesh.App/Mesh.App.csproj -c Release -r win-x64 --self-contained true -p:PublishSingleFile=true -o publish

cd android
./gradlew testDebugUnitTest assembleDebug
```

The desktop executable appears in `publish/`; the debug APK appears in `android/app/build/outputs/apk/debug/`. See [Release assets](.github/workflows/assets.yml) for the signed release builds.

## System access

| What it touches | Why |
|---|---|
| Local network | Discover, pair, chat, transfer files, and cast between devices. |
| Clipboard | Read text only when you press Get clipboard in Chat. |
| `%AppData%\Mesh` | Store the Windows identity, pairings, chat, and mapped-drive settings. |
| Windows network drives and `HKCU\Software\Microsoft\Windows\CurrentVersion\Run` | Keep a pinned phone folder available in File Explorer and start Mesh when you sign in while a drive is pinned. |
| Windows WebClient service | Map the phone folder as a drive; the first pin may request administrator approval to start and configure the service. |
| Phone `mesh-[device name]` folder | Share the files you place there with paired devices. |

## Requirements

Windows 10/11 x64 and Android 8.0 or newer. Both devices must be on the same reachable local network; discovery also needs multicast traffic. Pinning a network drive needs the Windows WebClient service.

## Settings

| What | Where |
|---|---|
| Windows identity, pairings, chat, drive mappings | `%AppData%\Mesh` |
| Phone shared files | `mesh-[device name]` in Android shared storage |

## Testing

```bash
dotnet test src/windows/Mesh.sln
cd android && ./gradlew testDebugUnitTest assembleDebug lintDebug
```

CI runs Windows tests and builds on Windows, and Android tests and builds on Linux.

## Where things live

```text
android/               Android app and tests
src/windows/Mesh.Core/ Windows protocol and storage
src/windows/Mesh.App/  Windows interface and network-drive bridge
src/windows/Mesh.Tests/ Windows tests
docs/                  README images
resources/logo/        Source icon assets
```

The protocol has matching Android and Windows implementations.

## Rough edges

- One paired device can be connected at a time.
- The network drive is usable while the phone and PC are connected; outside the reachable network, File Explorer reports a connection error.
- TV casting depends on routes supported by the phone, TV, and current network. Mesh on Windows receives casts from the phone; it does not cast the PC screen to a TV.
- No iOS or macOS app.

---

<a href="https://github.com/murpiano"><img src="resources/murpiano-signature.gif" alt="Authored by murpiano" height="95"></a>
