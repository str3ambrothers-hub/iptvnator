#ifndef SourceDir
  #error SourceDir missing
#endif
[Setup]
AppId=StreamBrosWindows
AppName=StreamBros
AppVersion={#AppVer}
AppPublisher=StreamBros
DefaultDirName={localappdata}\Programs\StreamBros
DisableProgramGroupPage=yes
DisableDirPage=yes
PrivilegesRequired=lowest
OutputDir={#OutDir}
OutputBaseFilename=streambros-windows-setup
Compression=lzma2/fast
SolidCompression=yes
WizardStyle=modern
UninstallDisplayIcon={app}\StreamBros.exe
#ifexist "streambros.ico"
SetupIconFile=streambros.ico
#endif
[Files]
Source: "{#SourceDir}\*"; DestDir: "{app}"; Flags: recursesubdirs createallsubdirs ignoreversion
[Icons]
Name: "{autoprograms}\StreamBros"; Filename: "{app}\StreamBros.exe"
Name: "{autodesktop}\StreamBros"; Filename: "{app}\StreamBros.exe"
[Run]
Filename: "{app}\StreamBros.exe"; Description: "Start StreamBros"; Flags: nowait postinstall skipifsilent
Filename: "{app}\StreamBros.exe"; Flags: nowait; Check: IsUpdateRun
[UninstallRun]
Filename: "{cmd}"; Parameters: "/C taskkill /F /IM StreamBros.exe"; Flags: runhidden; RunOnceId: "StopStreamBros"
[Code]
function IsUpdateRun: Boolean;
begin
  { started by the app's own update (/update=1): open the new version when done }
  Result := ExpandConstant('{param:update|0}') = '1';
end;

function PrepareToInstall(var NeedsRestart: Boolean): String;
var
  Code: Integer;
begin
  { an older copy left running would hold its files and its port }
  Exec(ExpandConstant('{cmd}'), '/C taskkill /F /IM StreamBros.exe', '', SW_HIDE, ewWaitUntilTerminated, Code);
  Result := '';
end;
