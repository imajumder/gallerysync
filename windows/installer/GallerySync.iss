; GallerySync — per-user installer. No admin rights, nothing installed outside the user's profile.
;
; Build the payload first:
;   dotnet publish src/GallerySync.Tray/GallerySync.Tray.csproj -c Release -r win-x64 --self-contained -o publish
; Then:
;   "C:\Program Files (x86)\Inno Setup 6\ISCC.exe" installer\GallerySync.iss
;
; What this installer deliberately never touches:
;   * the sync destination (Pictures\GallerySync) — those photos are the user's, not the app's;
;   * the Supabase credentials — they live in %APPDATA%\GallerySync, sealed with DPAPI for this
;     user, and are left alone on uninstall so a reinstall does not ask for them again.

#define AppName "GallerySync"
; The release workflow overrides this from the git tag: ISCC /DAppVersion=0.1.0
#ifndef AppVersion
  #define AppVersion "0.1.8"
#endif
#define AppExe "GallerySync.Tray.exe"

[Setup]
AppId={{7C4B2E1A-9F3D-4A6B-8C21-5E0D9B7A4F32}
AppName={#AppName}
AppVersion={#AppVersion}
AppPublisher=GallerySync
DefaultDirName={localappdata}\Programs\GallerySync
DefaultGroupName=GallerySync
DisableProgramGroupPage=yes
PrivilegesRequired=lowest
OutputDir=Output
OutputBaseFilename=GallerySyncSetup-{#AppVersion}
SetupIconFile=..\assets\GallerySync.ico
UninstallDisplayIcon={app}\{#AppExe}
Compression=lzma2
SolidCompression=yes
WizardStyle=modern
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
MinVersion=10.0
; The tray app holds its own files open. Without this, a silent uninstall cannot replace
; unins000.exe and dies part-way through, leaving the program installed. force closes the
; app without a prompt (a silent run has no prompt to show) and does not restart it.
CloseApplications=force
RestartApplications=no

[Languages]
Name: "english"; MessagesFile: "compiler:Default.isl"

[Tasks]
Name: "desktopicon"; Description: "Create a desktop shortcut"; GroupDescription: "Shortcuts:"; Flags: unchecked
; checkedonce keeps whatever the user chose on a reinstall or upgrade.
Name: "autostart"; Description: "Start GallerySync when I sign in"; GroupDescription: "Startup:"; Flags: checkedonce

[Registry]
; The app writes and removes the same value from its own checkbox; uninsdeletevalue makes an
; uninstall clean it up too. Nothing here is a secret.
; One entry per line: Inno reads every line as a new entry, so a wrapped line is a syntax error.
Root: HKCU; Subkey: "Software\Microsoft\Windows\CurrentVersion\Run"; ValueType: string; ValueName: "GallerySync"; ValueData: """{app}\{#AppExe}"" --autostart"; Flags: uninsdeletevalue; Tasks: autostart

[Files]
Source: "..\publish\*"; DestDir: "{app}"; Flags: ignoreversion recursesubdirs createallsubdirs

[Icons]
Name: "{group}\GallerySync"; Filename: "{app}\{#AppExe}"
Name: "{group}\Uninstall GallerySync"; Filename: "{uninstallexe}"
Name: "{autodesktop}\GallerySync"; Filename: "{app}\{#AppExe}"; Tasks: desktopicon

; There is deliberately no [Run] entry. Measured behaviour: a [Run] entry with
; postinstall skipifsilent unchecked still started the app during /VERYSILENT, and the running
; app then blocked its own uninstaller. Install leaves the app stopped; the Start Menu
; shortcut is the way in.

[UninstallDelete]
; Setup does not remove a program folder it did not create itself (a pre-existing empty
; dir survives an otherwise complete uninstall). Remove it when it is empty, and never
; touch anything that is not: the destination folder is a different path entirely.
Type: dirifempty; Name: "{app}"
Type: dirifempty; Name: "{group}"

[Code]
// A tray app holds its own exe and DLLs open. Restart Manager (CloseApplications) did not
// close it in a silent run, so stop it directly before the first file is deleted.
procedure StopTrayApp;
var
  ResultCode: Integer;
begin
  Exec(ExpandConstant('{sys}\taskkill.exe'), '/F /IM {#AppExe}', '', SW_HIDE,
    ewWaitUntilTerminated, ResultCode);
  Sleep(500);
end;

procedure CurUninstallStepChanged(CurUninstallStep: TUninstallStep);
begin
  if CurUninstallStep = usUninstall then
    StopTrayApp;
end;

// Same problem on a reinstall or upgrade over a running copy.
procedure CurStepChanged(CurStep: TSetupStep);
begin
  if CurStep = ssInstall then
    StopTrayApp;
end;
