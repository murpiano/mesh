#ifndef AppVersion
  #define AppVersion "1.5.0"
#endif

[Setup]
AppId=org.murpiano.Mesh
AppName=Mesh
AppVersion={#AppVersion}
AppPublisher=murpiano
AppPublisherURL=https://github.com/murpiano/mesh
AppSupportURL=https://github.com/murpiano/mesh/issues
DefaultDirName={localappdata}\Programs\Mesh
DefaultGroupName=Mesh
DisableProgramGroupPage=yes
PrivilegesRequired=lowest
OutputDir=..\dist
OutputBaseFilename=Mesh-windows-x64-setup
SetupIconFile=..\resources\logo\mesh-logo.ico
UninstallDisplayIcon={app}\Mesh.exe
Compression=lzma2
SolidCompression=yes
WizardStyle=modern
CloseApplications=yes

[Files]
Source: "..\publish\Mesh.App.exe"; DestDir: "{app}"; DestName: "Mesh.exe"; Flags: ignoreversion
Source: "..\publish\ThirdParty\ClassicCast-LICENSE"; DestDir: "{app}\ThirdParty"; Flags: ignoreversion
Source: "..\publish\ThirdParty\ClassicCast-NOTICE"; DestDir: "{app}\ThirdParty"; Flags: ignoreversion

[Icons]
Name: "{group}\Mesh"; Filename: "{app}\Mesh.exe"; WorkingDir: "{app}"
Name: "{group}\Uninstall Mesh"; Filename: "{uninstallexe}"

[Run]
Filename: "{app}\Mesh.exe"; Description: "Launch Mesh"; Flags: nowait postinstall skipifsilent

[Code]
procedure CurUninstallStepChanged(CurUninstallStep: TUninstallStep);
begin
  if CurUninstallStep = usUninstall then
    RegDeleteValue(HKCU, 'Software\Microsoft\Windows\CurrentVersion\Run', 'Mesh');
end;
