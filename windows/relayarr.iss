; Relayarr's installer for Windows (docs/setup.md): Relayarr as a Windows service, on Java of its own, run
; from boot before anyone signs in. One model with Linux: it installs only Relayarr and records the apps it finds;
; Relayarr itself fetches upstream's own Windows builds of the apps chosen on its page, and runs them as its children.
; Built by build-installer.ps1, which stages what goes in (the Java runtime, WinSW, the launcher and its key, and
; Relayarr: its jar and bundle.info, in app\) and passes Version and Stage.
; What it installs is the runtime: the service runs the launcher (relaunch.jar, relaunch's), which runs
; the Relayarr in app\ or a newer one it updated itself to, from Relayarr's signed bundles. So Setup is run again only for
; a release that needs a newer runtime (Relayarr says so on its page and to Couchdog), or to bring the launcher to an
; install from before it.
;
; What it does, in order:
;   1. "Ready to install": looks for Sonarr, Radarr, Prowlarr and SABnzbd on this PC (find-apps.ps1: their services,
;      config files and ports) and shows what it found, each key read from the app's own config where it can be.
;   2. Stops the service if it's there (an update), and ends any Java left running from its runtime, then puts the
;      program in C:\Program Files\Relayarr.
;   3. Registers the service (WinSW, relayarr-service.xml) as its own virtual account, NT SERVICE\Relayarr.
;   4. Makes the data folder, C:\ProgramData\Relayarr, private to that account, SYSTEM and Administrators (it holds the
;      apps' keys and the household's provider), and writes there what it found and the library folder chosen on the
;      "Library folder" page (relayarr.env). Makes the library folder if it's new, writable by the service, readable by
;      the PC's users, and changeable by no one else; an existing one only gets the service's write added.
;   5. Lets other devices on private and work networks reach it through Windows Firewall: its java.exe, on its page's
;      and HTTPS ports (8789 and 8790, or relayarr.env's), the apps' own pages' ports (8791-8794, and 8795-8798 over
;      HTTPS), and mDNS (UDP 5353).
;   6. Starts it, waits until it answers, and offers to open its page, with the setup code Relayarr made in the link.
; The Start menu gets Relayarr › Open, Show log and Reset password (the last two ask Windows for an administrator's say).
; Uninstalling removes the service, the firewall rule and the program, and keeps the data folder (with the versions it
; updated itself to, so an install again runs the newest it had).
; Updates run the next version's installer over this one: /VERYSILENT /SUPPRESSMSGBOXES /NORESTART.

#ifndef Version
  #error Pass the version: ISCC /DVersion=0.1.0 /DStage=<staged folder> relayarr.iss
#endif
#ifndef Stage
  #error Pass the staged folder: ISCC /DVersion=0.1.0 /DStage=<staged folder> relayarr.iss
#endif
; Light or dark as Windows is; Theme=light or Theme=dark only for the pull request's pictures.
#ifndef Theme
  #define Theme "dynamic"
#endif

; Preview: a build that installs nothing (no service, no firewall rule, nothing in Program Files) and walks through
; its pages as if it did, for the pull request's pictures of them. Never shipped.
#define Service "Relayarr"
#define Port "8789"
#define HttpsPort "8790"
#define AppsPort "8791"
#define AppsHttpsPort "8795"

[Setup]
; Never change: Windows knows an installed Relayarr by it, so a new version updates it rather than installing beside it.
AppId={{5C3B8E2A-7F14-4C2B-9E61-2B7D0A9F4E31}
AppName=Relayarr
AppVersion={#Version}
AppVerName=Relayarr {#Version}
AppPublisher=Relayarr
AppPublisherURL=https://github.com/relayarr/relayarr
VersionInfoVersion={#Version}
VersionInfoDescription=Relayarr Setup
VersionInfoProductName=Relayarr
VersionInfoProductVersion={#Version}
#ifdef Preview
DefaultDirName={tmp}\RelayarrPreview
Uninstallable=no
CreateUninstallRegKey=no
#else
DefaultDirName={autopf}\Relayarr
#endif
DefaultGroupName=Relayarr
DisableProgramGroupPage=yes
; Always C:\Program Files\Relayarr: what the service runs at boot must be where only Administrators may write.
DisableDirPage=yes
DisableWelcomePage=yes
#ifdef Preview
PrivilegesRequired=lowest
#else
PrivilegesRequired=admin
#endif
SetupArchitecture=x64
ArchitecturesAllowed=x64compatible
MinVersion=10.0.17763
SetupIconFile=relayarr.ico
WizardImageFile=wizard-100.png,wizard-125.png,wizard-150.png,wizard-200.png
WizardSmallImageFile=wizard-small-100.png,wizard-small-125.png,wizard-small-150.png,wizard-small-200.png
UninstallDisplayIcon={app}\relayarr.ico
UninstallDisplayName=Relayarr
WizardStyle=modern {#Theme} windows11
Compression=lzma2/max
SolidCompression=yes
CloseApplications=no
OutputBaseFilename=Relayarr-Setup-{#Version}

[Messages]
ReadyLabel1=Setup will install Relayarr to C:\Program Files\Relayarr and run it as a Windows service.
WizardReady=Ready to install
ButtonInstall=&Install
WizardInstalling=Installing
InstallingLabel=Please wait while Setup installs Relayarr.
FinishedHeadingLabel=Relayarr is running.
ClickFinish=

[InstallDelete]
; The last version's Relayarr and runtime, so nothing stale is left among them; where an install from before the
; launcher kept its jar, beside the service; and the launcher from before relaunch, app-launcher.jar.
Type: filesandordirs; Name: "{app}\app"
Type: filesandordirs; Name: "{app}\runtime"
Type: files; Name: "{app}\relayarr.jar"
Type: files; Name: "{app}\app-launcher.jar"

[Files]
; Setup's own scripts first: the archive is one solid stream, so a file is only reached by unpacking all before it, and
; find-apps.ps1 is wanted as the wizard opens (after the Java runtime, that took ~3 s).
Source: "find-apps.ps1"; Flags: dontcopy
Source: "wait-until-started.ps1"; Flags: dontcopy
Source: "{#Stage}\*"; DestDir: "{app}"; Flags: recursesubdirs createallsubdirs ignoreversion

#ifndef Preview
[INI]
; Relayarr › Open: its page on this PC.
Filename: "{group}\Open.url"; Section: "InternetShortcut"; Key: "URL"; String: "http://localhost:{#Port}/"
Filename: "{group}\Open.url"; Section: "InternetShortcut"; Key: "IconFile"; String: "{app}\relayarr.ico"
Filename: "{group}\Open.url"; Section: "InternetShortcut"; Key: "IconIndex"; String: "0"

[Icons]
; Relayarr › Show log: its log, which holds the setup link until the account exists. Administrators only, as the data
; folder is: Windows asks first.
Name: "{group}\Show log"; Filename: "{sys}\WindowsPowerShell\v1.0\powershell.exe"; \
  Parameters: "-NoProfile -WindowStyle Hidden -Command ""Start-Process -Verb RunAs notepad.exe -ArgumentList '{commonappdata}\Relayarr\logs\relayarr.out.log'"""; \
  IconFilename: "{app}\relayarr.ico"; Comment: "Relayarr's log"
; Relayarr › Reset password: the reset window (relayarr reset-password --window), as an administrator: the Relayarr
; Setup installed, in Program Files, which only Administrators may write, never one from the data folder (which the
; service can write). It keeps what a newer Relayarr the service updated itself to has in settings.json (keepUnknown).
Name: "{group}\Reset password"; Filename: "{sys}\WindowsPowerShell\v1.0\powershell.exe"; \
  Parameters: "-NoProfile -WindowStyle Hidden -Command ""Start-Process -Verb RunAs '{app}\runtime\bin\javaw.exe' -ArgumentList '-jar','\""{app}\app\relayarr.jar\""','reset-password','--window'"""; \
  IconFilename: "{app}\relayarr.ico"; Comment: "A new password for Relayarr's account"

#endif

[UninstallDelete]
Type: files; Name: "{group}\Open.url"
; Where the launcher unpacked the version it ran, made afresh at each start: nothing of the household's.
Type: filesandordirs; Name: "{commonappdata}\Relayarr\launcher\run"

[Run]
Filename: "{code:SetupLink}"; Description: "Open Relayarr in your browser"; Flags: postinstall shellexec nowait skipifsilent; Check: IsStarted

[Code]
var
  ServiceExisted: Boolean;
  StoppedForUpdate: Boolean;
  DataProblem: String;
  Installed: Boolean;
  Registered: Boolean;
  Started: Boolean;
  Address: String;
  SetupCode: String;
  { The apps found, for the Ready page: their names, whether found, and how. }
  FoundRows: TArrayOfString;
  StepLabels: array[0..2] of TNewStaticText;
  LibraryPage: TInputQueryWizardPage;
  LibraryLabel: TNewStaticText;
  { Whether Setup made the library folder (so it sets its permissions), rather than finding it there. }
  LibraryMade: Boolean;
  ShownFoundApps: Boolean;

function DataDir: String;
begin
  Result := ExpandConstant('{commonappdata}\Relayarr');
end;

function EnvFile: String;
begin
  Result := DataDir + '\relayarr.env';
end;

{ The library folder chosen on its page. }
function MediaDir: String;
begin
  Result := RemoveBackslashUnlessRoot(Trim(LibraryPage.Values[0]));
end;

{ KEY's value in relayarr.env, else Default: so the firewall rule follows ports changed there, and an update offers the
  library folder already in use. }
function EnvValue(const Key, Default: String): String;
var
  Lines: TArrayOfString;
  I: Integer;
  Line: String;
begin
  Result := Default;
  if LoadStringsFromFile(ExpandConstant('{commonappdata}\Relayarr\relayarr.env'), Lines) then
    for I := 0 to GetArrayLength(Lines) - 1 do
    begin
      Line := Trim(Lines[I]);
      { A byte order mark (the file saved by Notepad or PowerShell 5.1), read as one character or as its three bytes. }
      if Copy(Line, 1, 1) = #$FEFF then
        Line := Copy(Line, 2, Length(Line))
      else if Copy(Line, 1, 3) = #$EF#$BB#$BF then
        Line := Copy(Line, 4, Length(Line));
      if Pos(Key + '=', Line) = 1 then
        Result := Trim(Copy(Line, Length(Key) + 2, Length(Line)));
    end;
end;

function ServiceInstalled: Boolean;
begin
  Result := RegKeyExists(HKLM, 'SYSTEM\CurrentControlSet\Services\{#Service}');
end;

#include "run.iss"
#include "library.iss"

function Sys(const Exe: String): String;
begin
  Result := ExpandConstant('{sys}\') + Exe;
end;

function PowerShell: String;
begin
  Result := Sys('WindowsPowerShell\v1.0\powershell.exe');
end;

function ServiceRunning: Boolean;
var
  Output: TExecOutput;
  Code: Integer;
begin
  Result := False;
  if ServiceInstalled and ExecAndCaptureOutput(Sys('sc.exe'), 'query {#Service}', '', SW_HIDE, ewWaitUntilTerminated, Code, Output) then
    Result := (Pos('STOPPED', Uppercase(StringJoin(' ', Output.StdOut))) = 0);
end;

function FoundFile: String;
begin
  Result := ExpandConstant('{tmp}\found.txt');
end;

{ The apps already on this PC, as find-apps.ps1 finds them, for the Ready page; what it found goes to relayarr.env
  once the data folder is there. Started as the wizard opens and left to run (it takes several seconds: PowerShell
  starting, then each app's port tried), so the first page shows at once; its answer is collected on leaving the
  Library folder page (FinishFindingApps). }
procedure StartFindingApps;
var
  Script: String;
  Code: Integer;
begin
#ifdef Preview
  { A preview's example: two found, two not. }
  SetArrayLength(FoundRows, 4);
  FoundRows[0] := 'sonarr|1|Windows service - key read from C:\ProgramData\Sonarr\config.xml|http://localhost:8989';
  FoundRows[1] := 'radarr|1|Windows service - key read from C:\ProgramData\Radarr\config.xml|http://localhost:7878';
  FoundRows[2] := 'prowlarr|0|Relayarr can install it for you|';
  FoundRows[3] := 'sabnzbd|0|Relayarr can install it for you|';
  Exit;
#endif
  ExtractTemporaryFile('find-apps.ps1');
  Script := ExpandConstant('{tmp}\find-apps.ps1');
  Exec(PowerShell, '-NoProfile -NonInteractive -ExecutionPolicy Bypass -File "' + Script + '" -Found "' + FoundFile +
    '" -EnvFile "' + ExpandConstant('{tmp}\found.env') + '" -UserProfile "' + ExpandConstant('{%USERPROFILE}') + '"',
    '', SW_HIDE, ewNoWait, Code);
end;

{ The search's answer (found.txt, written whole as its last step), waited for if it isn't there yet, with the window
  answering and saying so meanwhile; nothing found if it doesn't come within a minute. }
procedure FinishFindingApps;
var
  Waited: Integer;
begin
#ifndef Preview
  if not FileExists(FoundFile) then
  begin
    WizardForm.NextButton.Enabled := False;
    LibraryPage.SubCaptionLabel.Caption := 'Looking for apps on this PC' + #$2026;
    Waited := 0;
    while not FileExists(FoundFile) and (Waited < 60000) do
    begin
      Pause(100);
      Waited := Waited + 100;
    end;
    WizardForm.NextButton.Enabled := True;
  end;
  if not LoadStringsFromFile(FoundFile, FoundRows) then
    SetArrayLength(FoundRows, 0);
#endif
end;

function Field(const Row: String; Index: Integer): String;
var
  Rest: String;
  I, P: Integer;
begin
  Rest := Row;
  for I := 0 to Index - 1 do
  begin
    P := Pos('|', Rest);
    if P = 0 then
    begin
      Result := '';
      Exit;
    end;
    Rest := Copy(Rest, P + 1, Length(Rest));
  end;
  P := Pos('|', Rest);
  if P > 0 then
    Result := Copy(Rest, 1, P - 1)
  else
    Result := Rest;
end;

function Title(const Key: String): String;
begin
  if Key = 'sonarr' then Result := 'Sonarr'
  else if Key = 'radarr' then Result := 'Radarr'
  else if Key = 'prowlarr' then Result := 'Prowlarr'
  else Result := 'SABnzbd';
end;

{ Whether any of the apps was found on this PC. }
function AnyFound: Boolean;
var
  I: Integer;
begin
  Result := False;
  for I := 0 to GetArrayLength(FoundRows) - 1 do
    if Field(FoundRows[I], 1) = '1' then
      Result := True;
end;

{ The Ready page, under the heading "Apps on this PC": one row for each app, "Sonarr · found" with how, or "· not
  found" with "Relayarr can install it for you". With none found, that in one line instead, with no list. Then that the
  choice is made in the browser, after setup. }
procedure ShowFoundApps;
var
  I, Top: Integer;
  Page: TNewNotebookPage;
  Name, How: TNewStaticText;
  Found: Boolean;
begin
  Page := WizardForm.ReadyPage;
  WizardForm.ReadyMemo.Visible := False;
  Top := WizardForm.ReadyMemo.Top;
  if AnyFound then
  begin
    Name := TNewStaticText.Create(WizardForm);
    Name.Parent := Page;
    Name.Left := WizardForm.ReadyMemo.Left;
    Name.Top := Top;
    Name.Font.Style := [fsBold];
    Name.Caption := 'Apps on this PC';
    Top := Top + ScaleY(28);
  end
  else
  begin
    How := TNewStaticText.Create(WizardForm);
    How.Parent := Page;
    How.Left := WizardForm.ReadyMemo.Left;
    How.Top := Top;
    How.Width := WizardForm.ReadyMemo.Width;
    How.Height := ScaleY(36);
    How.AutoSize := False;
    How.WordWrap := True;
    How.Caption := 'None of Sonarr, Radarr, Prowlarr or SABnzbd is on this PC. Relayarr can install them for you.';
    Top := Top + ScaleY(44);
  end;
  for I := 0 to GetArrayLength(FoundRows) - 1 do
  begin
    { With none found, the one line above says it: no list of four "not found". }
    if not AnyFound then
      Break;
    Found := Field(FoundRows[I], 1) = '1';
    Name := TNewStaticText.Create(WizardForm);
    Name.Parent := Page;
    Name.Left := WizardForm.ReadyMemo.Left;
    Name.Top := Top;
    Name.Font.Style := [fsBold];
    if Found then
      Name.Caption := #$2713 + '  ' + Title(Field(FoundRows[I], 0)) + ' · found'
    else
      Name.Caption := #$2013 + '  ' + Title(Field(FoundRows[I], 0)) + ' · not found';
    How := TNewStaticText.Create(WizardForm);
    How.Parent := Page;
    How.Left := WizardForm.ReadyMemo.Left + ScaleX(18);
    How.Top := Top + ScaleY(18);
    How.Width := WizardForm.ReadyMemo.Width - ScaleX(18);
    How.AutoSize := False;
    How.Caption := Field(FoundRows[I], 2);
    Top := Top + ScaleY(44);
  end;
  LibraryLabel := TNewStaticText.Create(WizardForm);
  LibraryLabel.Parent := Page;
  LibraryLabel.Left := WizardForm.ReadyMemo.Left;
  LibraryLabel.Top := Top + ScaleY(6);
  LibraryLabel.Font.Style := [fsBold];
  Name := TNewStaticText.Create(WizardForm);
  Name.Parent := Page;
  Name.Left := WizardForm.ReadyMemo.Left;
  Name.Top := Top + ScaleY(32);
  Name.Caption := 'You''ll choose which apps Relayarr runs after setup, in your browser.';
end;

{ The Library folder page, before Ready: where movies and shows go: the folder already in use, else (SuggestedLibrary) one
  Couchdog finds by itself, else C:\Media. }
procedure BrowseLibrary(Sender: TObject);
var
  Dir: String;
begin
  Dir := LibraryPage.Values[0];
  if BrowseForFolder('Choose the folder for your movies and shows.', Dir, True) then
    LibraryPage.Values[0] := Dir;
end;

{ Windows' kind of disk of a drive: 3 is a fixed (local) one, never a mapped network drive, which the service can't see. }
function GetDriveType(Root: String): Cardinal;
  external 'GetDriveTypeW@kernel32.dll stdcall';

{ The folder to offer for the library: the one already in use (relayarr.env), else a Media folder that's already on a
  local drive, else C:\Media. Couchdog, when it's on this PC, finds each of those by itself: it looks in C:\Media and at
  the top of every local drive, for folders called Media, Movies, Films, TV or Shows. }
function SuggestedLibrary: String;
var
  Letter: Integer;
  Root: String;
begin
  Result := EnvValue('RELAYARR_MEDIA', '');
  if Result <> '' then
    Exit;
  for Letter := Ord('C') to Ord('Z') do
  begin
    Root := Chr(Letter) + ':\';
    if (GetDriveType(Root) = 3) and DirExists(Root + 'Media') then
    begin
      Result := Root + 'Media';
      Exit;
    end;
  end;
  Result := 'C:\Media';
end;

{ A text box and Browse of its own, rather than Setup's folder page, whose own check of the path comes first and says
  only "does not exist or is not accessible" (for a mapped drive, or a share): LibraryAllowed says why instead. }
procedure MakeLibraryPage;
var
  Browse: TNewButton;
  Edit: TPasswordEdit;
begin
  LibraryPage := CreateInputQueryPage(wpWelcome, 'Library folder', 'Where your movies and shows go.',
    'Sonarr and Radarr download into this folder, and Couchdog reads your movies and shows from it. Choose a disk with ' +
    'plenty of space.');
  LibraryPage.Add('', False);
  LibraryPage.Values[0] := SuggestedLibrary;
  Edit := LibraryPage.Edits[0];
  Browse := TNewButton.Create(LibraryPage);
  Browse.Parent := Edit.Parent;
  Browse.Caption := 'B&rowse...';
  Browse.Width := ScaleX(75);
  Browse.Height := WizardForm.NextButton.Height;
  Browse.Left := Edit.Left + Edit.Width - Browse.Width;
  Browse.Top := Edit.Top + (Edit.Height - Browse.Height) div 2;
  Edit.Width := Edit.Width - Browse.Width - ScaleX(10);
  Browse.OnClick := @BrowseLibrary;
end;

{ The Installing page's three steps, each ticked once done. }
procedure ShowSteps;
var
  I: Integer;
  Note: TNewStaticText;
begin
  for I := 0 to 2 do
  begin
    StepLabels[I] := TNewStaticText.Create(WizardForm);
    StepLabels[I].Parent := WizardForm.InstallingPage;
    StepLabels[I].Left := WizardForm.ProgressGauge.Left;
    StepLabels[I].Top := WizardForm.ProgressGauge.Top + WizardForm.ProgressGauge.Height + ScaleY(20 + I * 26);
  end;
  StepLabels[0].Caption := '      Copying files';
  StepLabels[1].Caption := '      Relayarr service';
  StepLabels[2].Caption := '      Firewall rule';
  Note := TNewStaticText.Create(WizardForm);
  Note.Parent := WizardForm.InstallingPage;
  Note.Left := WizardForm.ProgressGauge.Left;
  Note.Top := WizardForm.ProgressGauge.Top + WizardForm.ProgressGauge.Height + ScaleY(20 + 3 * 26 + 10);
  Note.Caption := 'Apps you choose later are downloaded by Relayarr itself.';
end;

procedure StepDone(I: Integer);
begin
  StepLabels[I].Caption := #$2713 + '   ' + Trim(StepLabels[I].Caption);
end;

procedure InsetHeaderIcon;
begin
  // Setup puts the icon against the header's top and right edges: inset it from the right as the page's title is
  // from the left, centred in the header. wizard-small-*.png are drawn at this size (40 at 100%), so nothing stretches.
  with WizardForm.WizardSmallBitmapImage do
  begin
    Stretch := True;
    Height := ScaleY(40);
    Width := ScaleX(40);
    Top := (WizardForm.MainPanel.ClientHeight - Height) div 2;
    Left := WizardForm.MainPanel.ClientWidth - Width - WizardForm.PageNameLabel.Left;
  end;
end;

procedure InitializeWizard;
begin
  InsetHeaderIcon;
  MakeLibraryPage;
  StartFindingApps;
  ShowSteps;
end;

function GetDriveType(Root: String): Cardinal;
  external 'GetDriveTypeW@kernel32.dll stdcall';

const
  DRIVE_NO_ROOT_DIR = 1;
  DRIVE_REMOTE = 4;

{ Whether the library folder chosen will do, said on the page if not: a folder, not a whole drive; on this PC, or a
  network share the service can reach. A mapped drive letter is per signed-in person, so the service (and this elevated
  Setup) never sees it: the share's own address is asked for instead. A share's address is allowed after saying that
  the service reaches it as this PC's own account. }
function LibraryAllowed: Boolean;
var
  Dir, Share: String;
begin
  Result := True;
  Dir := MediaDir;
  Share := '\\server\share\Media';
  if not (((Length(Dir) >= 3) and (Dir[2] = ':') and (Dir[3] = '\')) or ((Length(Dir) > 2) and (Copy(Dir, 1, 2) = '\\'))) then
  begin
    MsgBox('Give the folder''s full path, like C:\Media.', mbError, MB_OK);
    Result := False;
  end
  else if (Length(Dir) = 3) and (Dir[2] = ':') then
  begin
    MsgBox('Choose a folder on ' + Dir + ', not the whole drive: ' + Dir + 'Media, for example.', mbError, MB_OK);
    Result := False;
  end
  else if Copy(Dir, 1, 2) = '\\' then
    Result := TaskDialogMsgBox('A network share',
      'Relayarr''s service reaches ' + Dir + ' as this PC''s own account (' + GetComputerNameString + '$), so the share ' +
      'must let that account read and write.', mbConfirmation, MB_OKCANCEL, ['Continue anyway', 'Choose another folder'], 0) = IDOK
  else if (Length(Dir) >= 2) and (Dir[2] = ':') and (GetDriveType(Copy(Dir, 1, 2) + '\') = DRIVE_REMOTE) then
  begin
    MsgBox(Copy(Dir, 1, 2) + ' is a network drive, which Relayarr''s service can''t see. Give the share''s own address ' +
      'instead, like ' + Share + '.', mbError, MB_OK);
    Result := False;
  end
  else if (Length(Dir) >= 2) and (Dir[2] = ':') and (GetDriveType(Copy(Dir, 1, 2) + '\') = DRIVE_NO_ROOT_DIR) then
  begin
    MsgBox('There''s no drive ' + Copy(Dir, 1, 2) + ' on this PC. If it''s a network drive, give the share''s own ' +
      'address instead, like ' + Share + '.', mbError, MB_OK);
    Result := False;
  end;
end;

{ On leaving the Library folder page (its folder checked first, by LibraryNextClick): the apps found, on the Ready
  page (once). }
{ The Library folder page's own Next: the folder checked before Setup's own check of it (which would say only "does
  not exist or is not accessible" for a mapped drive or a share). }
function LibraryNextClick(Sender: TWizardPage): Boolean;
begin
  Result := LibraryAllowed;
end;

function NextButtonClick(CurPageID: Integer): Boolean;
begin
  Result := True;
  if (CurPageID = LibraryPage.ID) and not ShownFoundApps then
  begin
    FinishFindingApps;
    ShowFoundApps;
    ShownFoundApps := True;
  end;
end;

function IsStarted: Boolean;
begin
  Result := Started;
end;

{ The link to open: the page, with the one-time setup code while the account isn't made yet. }
function SetupLink(Param: String): String;
begin
  Result := 'http://localhost:' + EnvValue('RELAYARR_PORT', '{#Port}') + '/';
  if SetupCode <> '' then
    Result := Result + 'welcome?code=' + SetupCode;
end;

{ The one-time setup code Relayarr made itself (SecureRandom), kept in its data folder until the account exists: read
  once it answers, for the link. None once the account exists. }
procedure ReadSetupCode;
var
  Code: AnsiString;
begin
  SetupCode := '';
  if LoadStringFromFile(DataDir + '\setup-code', Code) then
    SetupCode := Trim(String(Code));
end;

{ relayarr.env: what was found this time (the last time's left out), and the library folder. No setup code: Relayarr
  makes its own (an older relayarr.env's is dropped). }
procedure WriteEnv;
var
  Lines, Found, Kept: TArrayOfString;
  I, N: Integer;
begin
  if not LoadStringsFromFile(EnvFile, Lines) then
    SetArrayLength(Lines, 0);
  SetArrayLength(Kept, 0);
  N := 0;
  for I := 0 to GetArrayLength(Lines) - 1 do
  begin
    if (Pos('SONARR_', Lines[I]) = 1) or (Pos('RADARR_', Lines[I]) = 1) or (Pos('PROWLARR_', Lines[I]) = 1) or (Pos('SABNZBD_', Lines[I]) = 1) or
       (Pos('RELAYARR_SETUP_CODE=', Lines[I]) = 1) or (Pos('RELAYARR_MEDIA=', Lines[I]) = 1) then
      Continue;
    SetArrayLength(Kept, N + 1);
    Kept[N] := Lines[I];
    N := N + 1;
  end;
  SetArrayLength(Kept, N + 1);
  Kept[N] := 'RELAYARR_MEDIA=' + MediaDir;
  N := N + 1;
  if LoadStringsFromFile(ExpandConstant('{tmp}\found.env'), Found) then
    for I := 0 to GetArrayLength(Found) - 1 do
    begin
      SetArrayLength(Kept, N + 1);
      Kept[N] := Found[I];
      N := N + 1;
    end;
  SaveStringsToFile(EnvFile, Kept, False);
end;

function WaitUntilAnswering: Boolean;
var
  Script, AddressFile: String;
  Lines: TArrayOfString;
begin
  ExtractTemporaryFile('wait-until-started.ps1');
  Script := ExpandConstant('{tmp}\wait-until-started.ps1');
  AddressFile := ExpandConstant('{tmp}\address.txt');
  Result := Run(PowerShell, '-NoProfile -NonInteractive -ExecutionPolicy Bypass -File "' + Script +
    '" -Port ' + EnvValue('RELAYARR_PORT', '{#Port}') + ' -Seconds 90 -AddressFile "' + AddressFile + '"') = 0;
  if LoadStringsFromFile(AddressFile, Lines) and (GetArrayLength(Lines) > 0) then
    Address := Trim(Lines[0]);
end;

{ Ends any program still running from this install's Java once the service has stopped: one left behind (a launcher or
  Relayarr from an older version's stop) would hold runtime\java.exe, the ports and the apps. Its apps (upstream's
  builds, in Relayarr's Job object) end with it. }
procedure EndLeftovers;
begin
  Run(PowerShell, ExpandConstant('-NoProfile -NonInteractive -Command "' +
    'Get-CimInstance Win32_Process -Filter ''Name=''''java.exe'''''' | ' +
    'Where-Object {{ $_.ExecutablePath -like ''{app}\runtime\*'' } | ' +
    'ForEach-Object {{ Stop-Process -Id $_.ProcessId -Force }"'));
end;

function PrepareToInstall(var NeedsRestart: Boolean): String;
begin
  Result := '';
  ServiceExisted := ServiceInstalled;
  if ServiceRunning then
  begin
    StoppedForUpdate := True;
    Run(Sys('net.exe'), 'stop {#Service}');
    if ServiceRunning then
      Result := 'Relayarr didn''t stop, so it can''t be updated just now. Try again in a minute.';
  end;
#ifndef Preview
  if Result = '' then
    EndLeftovers;
#endif
end;

function RegisterService: Boolean;
begin
  Result := ServiceExisted;
  if Result then
    Exit;
  Result := Run(ExpandConstant('{app}\relayarr-service.exe'), 'install') = 0;
  if Result then
    Result := Run(Sys('sc.exe'), 'config {#Service} obj= "NT SERVICE\{#Service}"') = 0;
end;

function SecureDataFolder: Boolean;
begin
  Result := (Run(Sys('icacls.exe'), '"' + DataDir + '" /inheritance:r /grant:r *S-1-5-18:(OI)(CI)F *S-1-5-32-544:(OI)(CI)F "NT SERVICE\{#Service}:(OI)(CI)F"') = 0)
    and (Run(Sys('icacls.exe'), '"' + DataDir + '" /setowner *S-1-5-32-544') = 0);
end;

function DataFolderIsRelayarrs: Boolean;
begin
  Result := Run(PowerShell, '-NoProfile -NonInteractive -Command "' +
    '$o = (Get-Acl -LiteralPath ''' + DataDir + ''').GetOwner([Security.Principal.SecurityIdentifier]).Value; ' +
    '$s = ([Security.Principal.NTAccount]''NT SERVICE\{#Service}'').Translate([Security.Principal.SecurityIdentifier]).Value; ' +
    'if ($o -in ''S-1-5-32-544'', ''S-1-5-18'', $s) { exit 0 } else { exit 1 }"') = 0;
end;

function MakeDataFolder: Boolean;
begin
  if not DirExists(DataDir) then
  begin
    if not ForceDirectories(DataDir) or not SecureDataFolder then
    begin
      RemoveDir(DataDir);
      DataProblem := 'Its data folder, ' + DataDir + ', couldn''t be made private. Run Setup again.';
    end;
  end
  else if not DataFolderIsRelayarrs then
    DataProblem := DataDir + ' belongs to another account, so Relayarr doesn''t use it. Move it away (or delete it), then run Setup again.'
  else if not ServiceExisted and not SecureDataFolder then
    DataProblem := 'Its data folder, ' + DataDir + ', couldn''t be made private. Run Setup again.';
  Result := DataProblem = '';
  if not Result then
    Log(DataProblem);
end;

{ The library folder the apps Relayarr runs keep movies and shows in (and download to, on the same disk, so imports are
  hardlinks), made where it isn't there yet, with the permissions LibraryPermissions says. }
procedure MakeMediaFolder;
var
  Permissions: String;
begin
  LibraryMade := not DirExists(MediaDir);
  ForceDirectories(MediaDir);
  Permissions := LibraryPermissions(MediaDir, LibraryMade);
  if Permissions = '' then
    Log('The library is on a network share: its permissions are the share''s')
  else
    Run(Sys('icacls.exe'), Permissions);
end;

procedure SetStartWithWindows(Start: Boolean);
begin
  if Start then
    Run(Sys('sc.exe'), 'config {#Service} start= delayed-auto')
  else
    Run(Sys('sc.exe'), 'config {#Service} start= demand');
end;

{ The four apps' ports from the first, as a range (none when it's off or not a port). }
function AppRange(First: String): String;
var
  N: Integer;
begin
  N := StrToIntDef(First, 0);
  if N > 0 then
    Result := ',' + IntToStr(N) + '-' + IntToStr(N + 3)
  else
    Result := '';
end;

{ Its page's port and HTTPS's, and the apps' own pages' ports, as relayarr.env has them (HTTPS's left out when it's off). }
function Ports: String;
var
  Https: String;
  HttpsOn: Boolean;
begin
  Result := EnvValue('RELAYARR_PORT', '{#Port}');
  Https := Lowercase(EnvValue('RELAYARR_HTTPS_PORT', '{#HttpsPort}'));
  HttpsOn := (Pos(',' + Lowercase(EnvValue('RELAYARR_HTTPS', 'on')) + ',', ',off,false,no,none,0,') = 0) and (StrToIntDef(Https, 0) > 0);
  if HttpsOn then
    Result := Result + ',' + Https;
  Result := Result + AppRange(EnvValue('RELAYARR_APPS_PORT', '{#AppsPort}'));
  if HttpsOn then
    Result := Result + AppRange(EnvValue('RELAYARR_APPS_HTTPS_PORT', '{#AppsHttpsPort}'));
end;

{ Other devices on private and work networks (never public ones: a café's Wi-Fi) reach its java.exe on its own ports
  only: the page and HTTPS over TCP, and mDNS (UDP 5353) so Couchdog finds it. Both rules are named Relayarr, so one
  delete removes both. }
procedure AllowThroughFirewall;
var
  Rule: String;
begin
  Rule := ExpandConstant('advfirewall firewall add rule name="Relayarr" dir=in action=allow profile=private,domain enable=yes program="{app}\runtime\bin\java.exe"');
  Run(Sys('netsh.exe'), 'advfirewall firewall delete rule name="Relayarr"');
  Run(Sys('netsh.exe'), Rule + ' protocol=TCP localport=' + Ports + ' description="Relayarr: its page, Couchdog over HTTPS, and the apps opened from its page."');
  Run(Sys('netsh.exe'), Rule + ' protocol=UDP localport=5353 description="Relayarr: found on the network by mDNS."');
end;

procedure CurStepChanged(CurStep: TSetupStep);
begin
#ifdef Preview
  if CurStep = ssPostInstall then
  begin
    Installed := True;
    StepDone(0);
    StepDone(1);
    WizardForm.StatusLabel.Caption := 'Adding the firewall rule...';
    WizardForm.ProgressGauge.Style := npbstMarquee;
    // A step's worth of waiting that, like the real steps' Run, keeps the window answering.
    Pause(5000);
    WizardForm.ProgressGauge.Style := npbstNormal;
    StepDone(2);
    Started := True;
    SetupCode := 'ABCD-EFGH-JKMN';
    Address := '192.168.1.20';
  end;
  Exit;
#endif
  if CurStep = ssPostInstall then
  begin
    Installed := True;
    StepDone(0);
    WizardForm.StatusLabel.Caption := 'Setting up the Relayarr service...';
    Registered := RegisterService;
    if Registered then
      SetStartWithWindows(MakeDataFolder);
    if Registered and (DataProblem = '') then
    begin
      WriteEnv;
      MakeMediaFolder;
      StepDone(1);
      WizardForm.StatusLabel.Caption := 'Adding the firewall rule...';
      WizardForm.ProgressGauge.Style := npbstMarquee;
      AllowThroughFirewall;
      WizardForm.ProgressGauge.Style := npbstNormal;
      StepDone(2);
      WizardForm.StatusLabel.Caption := 'Starting Relayarr. This can take a minute...';
      WizardForm.FilenameLabel.Caption := '';
      WizardForm.ProgressGauge.Style := npbstMarquee;
      Started := Run(Sys('net.exe'), 'start {#Service}') = 0;
      if Started then
        Started := WaitUntilAnswering;
      if Started then
        ReadSetupCode;
      WizardForm.ProgressGauge.Style := npbstNormal;
    end;
  end;
end;

procedure DeinitializeSetup;
begin
  if StoppedForUpdate and not Installed then
    Run(Sys('net.exe'), 'start {#Service}');
end;

procedure CurPageChanged(CurPageID: Integer);
var
  Url: String;
begin
  if CurPageID = LibraryPage.ID then
    LibraryPage.OnNextButtonClick := @LibraryNextClick;
  if CurPageID = wpReady then
    LibraryLabel.Caption := 'Library folder: ' + MediaDir;
  if CurPageID = wpFinished then
  begin
    if Address = '' then
      Address := GetComputerNameString;
    Url := 'http://' + Address + ':' + EnvValue('RELAYARR_PORT', '{#Port}') + '/';
    if SetupCode <> '' then
      Url := Url + 'welcome?code=' + SetupCode;
    if DataProblem <> '' then
      WizardForm.FinishedLabel.Caption := 'Relayarr is installed, but it hasn''t started.' + #13#10#13#10 + DataProblem
    else if not Started then
      WizardForm.FinishedLabel.Caption := 'Relayarr is installed, but it hasn''t started yet.' + #13#10#13#10 +
        'Its log is in ' + DataDir + '\logs (Start menu: Relayarr › Show log).'
    else if ServiceExisted then
      WizardForm.FinishedLabel.Caption := 'Setup has updated Relayarr, and it''s running again.' + #13#10#13#10 +
        'Open Relayarr from this PC or any device on your network:' + #13#10 + Url
    else
      WizardForm.FinishedLabel.Caption := 'Setup has installed Relayarr as a Windows service. It starts with Windows, before anyone signs in.' + #13#10#13#10 +
        'Open Relayarr from this PC or any device on your network:' + #13#10 + Url + #13#10#13#10 +
        'Next, create your admin account in the browser, then connect Relayarr to Couchdog.';
    // Setup sized the label for its own words before this ran: fit it to these, and put the checkbox under them.
    WizardForm.FinishedLabel.AdjustHeight;
    WizardForm.RunList.Top := WizardForm.FinishedLabel.Top + WizardForm.FinishedLabel.Height + ScaleY(12);
  end;
end;

procedure CurUninstallStepChanged(CurUninstallStep: TUninstallStep);
begin
  if CurUninstallStep = usUninstall then
  begin
    if ServiceInstalled then
      Run(Sys('net.exe'), 'stop {#Service}');
    EndLeftovers;
    Run(ExpandConstant('{app}\relayarr-service.exe'), 'uninstall');
    Run(Sys('netsh.exe'), 'advfirewall firewall delete rule name="Relayarr"');
  end;
end;
