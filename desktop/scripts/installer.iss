; Inno Setup script for iDuanJu Windows x64 installer (supports silent auto-update & version rollback)
#ifndef AppVersion
  #define AppVersion "1.0.6"
#endif
#ifndef SourceDir
  #define SourceDir "..\build\windows\x64\runner\Release"
#endif
#ifndef OutputDir
  #define OutputDir "..\dist"
#endif
#ifndef OutputBaseName
  #define OutputBaseName "Xduanju-windows-x64-setup"
#endif

[Setup]
AppId={{8E92D67B-4B6A-4F8C-9E3A-1D2E5F8A7C01}
AppName=X短剧
AppVersion={#AppVersion}
AppVerName=X短剧 {#AppVersion}
AppPublisher=X短剧
DefaultDirName={localappdata}\iDuanJu
DefaultGroupName=X短剧
AllowNoIcons=yes
PrivilegesRequired=lowest
PrivilegesRequiredOverridesAllowed=dialog
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
OutputDir={#OutputDir}
OutputBaseFilename={#OutputBaseName}
Compression=lzma2/ultra64
SolidCompression=yes
WizardStyle=modern
DisableProgramGroupPage=yes
UsePreviousAppDir=yes
CloseApplications=force
CloseApplicationsFilter=Xduanju.exe
RestartApplications=yes
SetupIconFile=..\windows\runner\resources\app_icon.ico
UninstallDisplayIcon={app}\Xduanju.exe,0
VersionInfoVersion={#AppVersion}.0
; Allow seamless downgrade / rollback over a newer version
DisableWelcomePage=no

[Languages]
Name: "english"; MessagesFile: "compiler:Default.isl"

[Tasks]
Name: "desktopicon"; Description: "创建桌面快捷方式 (Create a desktop shortcut)"; GroupDescription: "附加任务:"; Flags: unchecked

[Files]
Source: "{#SourceDir}\*"; DestDir: "{app}"; Flags: ignoreversion recursesubdirs createallsubdirs

[Icons]
Name: "{autoprograms}\X短剧"; Filename: "{app}\Xduanju.exe"; IconFilename: "{app}\Xduanju.exe"; IconIndex: 0
Name: "{autodesktop}\X短剧"; Filename: "{app}\Xduanju.exe"; IconFilename: "{app}\Xduanju.exe"; IconIndex: 0; Tasks: desktopicon

[Run]
Filename: "{app}\Xduanju.exe"; Description: "立即启动 X短剧"; Flags: nowait postinstall skipifsilent
Filename: "{app}\Xduanju.exe"; Flags: nowait skipifnotsilent

[UninstallDelete]
Type: files; Name: "{app}\.iduanju-installed"
