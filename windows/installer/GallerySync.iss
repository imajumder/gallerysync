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
#define AppVersion "0.1.0"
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

[Languages]
Name: "english"; MessagesFile: "compiler:Default.isl"

[Tasks]
Name: "desktopicon"; Description: "Create a desktop shortcut"; GroupDescription: "Shortcuts:"; Flags: unchecked

[Files]
Source: "..\publish\*"; DestDir: "{app}"; Flags: ignoreversion recursesubdirs createallsubdirs

[Icons]
Name: "{group}\GallerySync"; Filename: "{app}\{#AppExe}"
Name: "{group}\Uninstall GallerySync"; Filename: "{uninstallexe}"
Name: "{autodesktop}\GallerySync"; Filename: "{app}\{#AppExe}"; Tasks: desktopicon

[Run]
Filename: "{app}\{#AppExe}"; Description: "Start GallerySync"; Flags: nowait postinstall skipifsilent
