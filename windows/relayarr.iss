; Relayarr's installer for Windows (docs/setup.md, "On Windows"): Relayarr in the profile of whoever runs it, as them, from
; when they sign in, on Java of its own. One model with Linux: it installs only Relayarr and records the apps it finds;
; Relayarr itself fetches upstream's own Windows builds of the apps chosen on its page, and runs them as its children.
; Built by build-installer.ps1, which stages what goes in (the Java runtime, the starter, the launcher and its key, and
; Relayarr: its jar and bundle.info, in app\) and passes Version and Stage.
; What it installs is the runtime: the starter (starter\) runs the launcher (relaunch.jar, relaunch's), which runs
; the Relayarr in app\ or a newer one it updated itself to, from Relayarr's signed bundles. So Setup is run again only for
; a release that needs a newer runtime (Relayarr says so on its page and to Couchdog).
;
; What it does, in order:
;   1. "Movies and TV folders": where movies, shows and downloads go. "Ready to install": looks for Sonarr, Radarr, Prowlarr and SABnzbd on
;      this PC (find-apps.ps1: their services, config files and ports) and shows what it found, each key read from the
;      app's own config where it can be.
;   2. Stops Relayarr if it's there (an update), then puts the program in %LOCALAPPDATA%\Programs\Relayarr.
;   3. Writes what it found and those folders in %LOCALAPPDATA%\Relayarr\relayarr.env. Makes the folders that are
;      new, for them to change and the PC's other users to read (library.iss).
;   4. Registers their own tasks (Relayarr.exe register): one starts it as they sign in, and again if it ends; one runs
;      update.ps1, which only puts right an update that was cut off.
;   5. Lets other devices reach it through Windows Firewall, for Relayarr's java.exe only, on every network profile:
;      Windows calls a network Public unless someone says otherwise, and a rule for Private networks only leaves other
;      devices unable to find it there. Other devices can see that Relayarr is here and its version. Anything else needs a
;      sign-in or a pairing. The one thing Windows asks an administrator for,
;      and only while there's no rule.
;   6. Starts it, waits until it answers, and offers to open its page, with the setup code Relayarr made in the link. Where
;      something else has one of the two ports it can't start without, 8789 and 8790, it names it and has Try again: those
;      never move by themselves, as Couchdog looks for Relayarr there. The apps' pages' ports do (Ports.kt).
;   7. Says how to have Windows sign them in automatically, and what that means. It never turns it on.
; The Start menu gets Relayarr › Open, Restart, Show log and Reset password. None asks for an administrator.
; Uninstalling removes the tasks, the firewall rule and the program, and keeps the data folder, %LOCALAPPDATA%\Relayarr
; (with the versions it updated itself to, so an install again runs the newest it had), and the library.
;
; Where Relayarr is still the Windows service it was (C:\Program Files\Relayarr), its data is moved instead of 1, 3, 5
; and 6 (starter\Mover.cs), and the service runs on unless the new one answers. The administrator's yes is for this same
; Setup, held so nothing can change it meanwhile, which has the move made from what it unpacks itself (/MOVE=<the process
; it's for>): nothing in the person's profile, which any program of theirs can change, runs as an administrator. Run as
; SYSTEM (a PC managed from elsewhere), Setup has it moved for whoever is signed in, or leaves it as it is. Where no move
; was made, what it installed goes again, if the service answers (Relayarr.exe give-up). Setup and the uninstaller take the
; move's lock, so neither changes anything in the middle of one.
; What a service kept in C:\ProgramData\Relayarr as it was uninstalled is brought over the same way, until the person has set
; up a new one. If it can't be, Relayarr is installed new, and the last page says where that data is.
;
; Updates run the next version's installer over this one, silently: /VERYSILENT /SUPPRESSMSGBOXES /NORESTART.
; /MOVING (the move's own, run as them): puts the program and the tasks in place, and starts nothing.
; The uninstaller's /UNDOING: run by what has the move's lock already.

#ifndef Version
  #error Pass the version: ISCC /DVersion=0.1.0 /DStage=<staged folder> relayarr.iss
#endif
#ifndef Stage
  #error Pass the staged folder: ISCC /DVersion=0.1.0 /DStage=<staged folder> relayarr.iss
#endif
; Light or dark as Windows is; Theme=light or Theme=dark only for pictures of it.
#ifndef Theme
  #define Theme "dynamic"
#endif
; A test's Setup, made in seconds.
#ifndef Compression
  #define Compression "lzma2/max"
#endif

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
; %LOCALAPPDATA%\Programs\Relayarr, where Windows has programs one person installs. Always: the firewall's rule names it.
DefaultDirName={userpf}\Relayarr
DefaultGroupName=Relayarr
DisableProgramGroupPage=yes
DisableDirPage=yes
DisableWelcomePage=yes
PrivilegesRequired=lowest
UsePreviousAppDir=no
SetupArchitecture=x64
ArchitecturesAllowed=x64compatible
; Windows 10 1809 and Windows Server 2019, or later.
MinVersion=10.0.17763
SetupIconFile=relayarr.ico
; The same in dark: without these, Setup following Windows into dark mode shows Inno's own pictures. The icon's
; waves are white there, and dark on the light header.
WizardImageFile=wizard-100.png,wizard-125.png,wizard-150.png,wizard-200.png
WizardImageFileDynamicDark=wizard-100.png,wizard-125.png,wizard-150.png,wizard-200.png
WizardSmallImageFile=wizard-small-light-100.png,wizard-small-light-125.png,wizard-small-light-150.png,wizard-small-light-200.png
WizardSmallImageFileDynamicDark=wizard-small-100.png,wizard-small-125.png,wizard-small-150.png,wizard-small-200.png
UninstallDisplayIcon={app}\relayarr.ico
UninstallDisplayName=Relayarr
WizardStyle=modern {#Theme} windows11
Compression={#Compression}
SolidCompression=yes
; Relayarr is stopped by PrepareToInstall below, not by Restart Manager.
CloseApplications=no
OutputBaseFilename=Relayarr-Setup-{#Version}

[Messages]
WizardReady=Ready to install
ButtonInstall=&Install
WizardInstalling=Installing
InstallingLabel=Please wait while Setup installs Relayarr.
FinishedHeadingLabel=Relayarr is running
ClickFinish=
; The uninstaller's last words.
UninstalledAll=Relayarr is uninstalled. Your movies and shows weren't touched.%n%nRelayarr's settings and history are still in AppData\Local\Relayarr, in your user folder.
UninstalledMost=Relayarr is uninstalled, but some of its files couldn't be deleted. Your movies and shows weren't touched.%n%nRelayarr's settings and history are still in AppData\Local\Relayarr, in your user folder.

[Dirs]
; Made before Inno does (CurStepChanged), so it's told to take it away again.
Name: "{app}"; Flags: uninsalwaysuninstall

[InstallDelete]
; The last version's Relayarr and runtime, so nothing stale is left among them.
Type: filesandordirs; Name: "{app}\app"
Type: filesandordirs; Name: "{app}\runtime"

[Files]
; Setup's own first: the archive is one solid stream, so a file is only reached by unpacking all before it, and
; find-apps.ps1 is wanted as the wizard opens (after the Java runtime, that took ~3 s).
Source: "find-apps.ps1"; Flags: dontcopy
; For a move, by the Setup that installs nothing of its own (/MOVE, SYSTEM).
Source: "{#Stage}\Relayarr.exe"; Flags: dontcopy
Source: "{#Stage}\Relayarr.xml"; Flags: dontcopy
Source: "{#Stage}\*"; DestDir: "{app}"; Flags: recursesubdirs createallsubdirs ignoreversion

[Icons]
Name: "{group}\Open"; Filename: "{app}\Relayarr.exe"; Parameters: "open"; Comment: "Relayarr's page"
Name: "{group}\Restart"; Filename: "{app}\Relayarr.exe"; Parameters: "restart"; Comment: "Stops Relayarr and its apps, and starts them again"
; Its log, which holds the setup link until the account exists.
Name: "{group}\Show log"; Filename: "{sys}\notepad.exe"; Parameters: """{localappdata}\Relayarr\logs\relayarr.log"""; IconFilename: "{app}\relayarr.ico"; Comment: "Relayarr's log"
; The reset window (relayarr reset-password --window), by the Relayarr Setup installed. It keeps what a newer Relayarr it
; updated itself to has in settings.json (keepUnknown).
Name: "{group}\Reset password"; Filename: "{app}\runtime\bin\javaw.exe"; Parameters: "-jar ""{app}\app\relayarr.jar"" reset-password --window"; \
  IconFilename: "{app}\relayarr.ico"; Comment: "A new password for Relayarr's account"

[UninstallDelete]
; Where update.ps1 downloads an installer, if one was left there, and its logs.
Type: filesandordirs; Name: "{app}\updates"
Type: filesandordirs; Name: "{app}\logs"
Type: files; Name: "{app}\installing"
; A test's own place to take releases from (update.ps1), never left behind.
Type: files; Name: "{app}\update-source.txt"
; Where the launcher unpacked the version it ran, made afresh at each start: nothing of theirs.
Type: filesandordirs; Name: "{localappdata}\Relayarr\launcher\run"

[Code]
{ Run: every command Setup waits for, with its wizard still movable meanwhile (never Exec's ewWaitUntilTerminated). }
#include "run.iss"
{ The folders: whether those chosen will do, and their permissions. }
#include "library.iss"

const
  { What Relayarr.exe move-me and allow give when Windows asked and they said no, and what else a move can end with
    (Mover.cs). }
  TurnedDown = 1223;
  LinkedFolder = 3;
  NoSpace = 4;
  CantUseFolder = 5;
  NothingRuns = 6;
  TaskRefused = 7; { Setup's own, not the starter's }
  NotOurs = 8;
  WinlogonKey = 'SOFTWARE\Microsoft\Windows NT\CurrentVersion\Winlogon';
  MoveKey = 'SOFTWARE\Relayarr\Move';
  { Gone with a restart: why one wasn't made. }
  MoveNowKey = 'SOFTWARE\Relayarr-Now';
  ServiceKey = 'SYSTEM\CurrentControlSet\Services\Relayarr';

var
  { Installed for them already, so this is an update. }
  Update: Boolean;
  { Relayarr is still the Windows service it was, to move, or KeptData. }
  ToMove: Boolean;
  { That service was uninstalled, and the data it kept is brought over. }
  KeptData: Boolean;
  { Stopped by this Setup for an update, and so started again however Setup ends. }
  Stopped: Boolean;
  Installed: Boolean;
  Started: Boolean;
  { 1: another program has a port it can't start without, Port. 2: another account's Relayarr has. 3: Windows itself has. }
  PortTaken: Integer;
  Port: String;
  { That program, where Windows tells. }
  PortTakenBy: String;
  { How the move ended (0: moved) and what stood in its way, and whether other devices are let in. }
  MoveResult: Integer;
  MoveWhy: String;
  { The folder an uninstalled service would have kept its data in, where it's another account's own. }
  OthersFolder: String;
  RefusedTask: String;
  LetIn: Boolean;
  Address: String;
  { Its page, for a browser on this PC. }
  PageHere: String;
  { The last page closed by its X, which opens nothing. }
  JustClose: Boolean;
  { Relayarr's one-time setup code, while there's no account. }
  SetupCode: String;
  { The apps found, for the Ready page: their names, whether found, and how. }
  FoundRows: TArrayOfString;
  ShownFoundApps: Boolean;
  StepLabels: array[0..2] of TNewStaticText;
  LibraryPage: TInputQueryWizardPage;
  { The folders in use before this, or ones to offer; and where downloads would go for the movies folder on the page. }
  OfferedFolders: array[0..2] of String;
  DownloadsOffered: String;
  FoldersInUse: Boolean;
  LibraryLabel: TNewStaticText;
  { The starter's own lock, held while files are put in place: its task's five-minute look does nothing meanwhile, and
    Windows lets go of it however Setup ends. }
  StarterLock: Int64;
  { The move's, one for the whole PC (Journal.cs): nothing is installed or uninstalled while a move is being made or undone. }
  MoveLock: Int64;
  { There from before those are let go of until the move has ended: what this put in place isn't an earlier move's to take
    away (Mover.cs). }
  SetupLock: Int64;
  { This file, held open so nothing can put another in its place between Windows' question and the run. }
  Held: TFileStream;

function OpenProcessToken(Process: Int64; Access: Cardinal; var Token: Int64): Boolean;
  external 'OpenProcessToken@advapi32.dll stdcall';
function GetTokenInformation(Token: Int64; What: Integer; var Value: Cardinal; Length: Cardinal; var Returned: Cardinal): Boolean;
  external 'GetTokenInformation@advapi32.dll stdcall';

function OpenMutex(Attributes: Int64; Owned: Boolean; Name: String): Int64;
  external 'CreateMutexW@kernel32.dll stdcall';
function OpenExistingMutex(Access: Cardinal; Inherit: Boolean; Name: String): Int64;
  external 'OpenMutexW@kernel32.dll stdcall';
function ReleaseMutex(Mutex: Int64): Boolean;
  external 'ReleaseMutex@kernel32.dll stdcall';
procedure ExitProcess(Code: Cardinal);
  external 'ExitProcess@kernel32.dll stdcall';
function GetSystemMenu(Window: HWND; Revert: Boolean): Int64;
  external 'GetSystemMenu@user32.dll stdcall';
function EnableMenuItem(Menu: Int64; Item, How: Cardinal): Integer;
  external 'EnableMenuItem@user32.dll stdcall';

function Starter(const Params: String): Integer;
begin
  Result := Run(ExpandConstant('{app}\Relayarr.exe'), Params);
end;

function DataDir: String;
begin
  Result := ExpandConstant('{localappdata}\Relayarr');
end;

function Moving: Boolean;
begin
  Result := Pos('/MOVING', Uppercase(GetCmdTail)) > 0;
end;

{ Their SID, as the starter's lock is named by it. }
function GetSidOfMe: String;
var
  Output: TExecOutput;
  Code, At: Integer;
begin
  Result := '';
  if ExecAndCaptureOutput(ExpandConstant('{sys}\whoami.exe'), '/user /fo csv /nh', '', SW_HIDE, ewWaitUntilTerminated, Code, Output) then
  begin
    Result := Trim(StringJoin('', Output.StdOut));
    At := Pos('"S-1-', Result);
    Result := Copy(Result, At + 1, Length(Result) - At - 1);
  end;
end;

{ Run with "Run as administrator", or from an administrator's window: it would install for whoever said yes, who may not
  be who's signed in, and run there as an administrator. Not so where Windows asks nothing (UAC off): that's just them. }
function Elevated: Boolean;
var
  Token: Int64;
  Kind, Returned: Cardinal;
begin
  Result := False;
  if OpenProcessToken(-1, 8, Token) then
  begin
    { TokenElevationType: 2, the whole half of an administrator's two. }
    Result := GetTokenInformation(Token, 18, Kind, 4, Returned) and (Kind = 2);
    CloseHandle(Token);
  end;
end;

{ Has the move made, by the starter unpacked here, for who runs process Pid, or for whoever is signed in. Setup's log says
  why it wasn't, as whoever reads an update's log has only that one. }
function MoveIt(const Setup, Pid: String): Integer;
var
  Lines: TArrayOfString;
  I, Before: Integer;
  MoveLog: String;
begin
  MoveLog := ExpandConstant('{commonpf}\Relayarr\logs\move.log');
  Before := 0;
  if LoadStringsFromFile(MoveLog, Lines) then
    Before := GetArrayLength(Lines);
  ExtractTemporaryFile('Relayarr.exe');
  ExtractTemporaryFile('Relayarr.xml');
  Result := Run(ExpandConstant('{tmp}\Relayarr.exe'), 'begin "' + Setup + '" ' + Pid);
  if (Result <> 0) and LoadStringsFromFile(MoveLog, Lines) then
    for I := Before to GetArrayLength(Lines) - 1 do
      Log(Lines[I]);
end;

{ Ends Setup here with Code: one that installs nothing would otherwise end with 1, a failure, whatever it did. }
procedure EndWith(Code: Integer);
begin
  DelTree(ExpandConstant('{tmp}'), True, True, True);
  ExitProcess(Code);
end;

{ The service is gone, or about to be (Windows waits for whatever has it open), or only its leaving is left, which is the
  move's own task's to do. }
function HasMoved: Boolean;
var
  Deleted: Cardinal;
  Phase: String;
begin
  Result := not RegKeyExists(HKLM, ServiceKey)
    or (RegQueryDWordValue(HKLM, ServiceKey, 'DeleteFlag', Deleted) and (Deleted = 1))
    or (RegQueryStringValue(HKLM, MoveKey, 'Phase', Phase) and (Phase = 'moved'));
end;

{ False when one is being made or undone just now. Only where there can be one. Let go of with Setup's end, at the latest. }
function TakeMoveLock: Boolean;
begin
  Result := True;
  if not KeptData and not RegKeyExists(HKLM, ServiceKey) and not RegKeyExists(HKLM, MoveKey) then
    Exit;
  MoveLock := OpenExistingMutex($100001, False, 'Global\Relayarr-Move');
  if MoveLock = 0 then
    MoveLock := OpenMutex(0, False, 'Global\Relayarr-Move');
  if MoveLock <> 0 then
    case WaitForSingleObject(MoveLock, 10000) of
      0, 128: Exit;
    end;
  Result := False;
  if MoveLock <> 0 then
    CloseHandle(MoveLock);
  MoveLock := 0;
end;

{ The same, as what was unpacked here says it: what a service kept as it was uninstalled is still to be brought over. }
function HasKeptData: Boolean;
begin
  Result := DirExists(ExpandConstant('{commonappdata}\Relayarr'));
  if not Result then
    Exit;
  ExtractTemporaryFile('Relayarr.exe');
  ExtractTemporaryFile('Relayarr.xml');
  Result := Run(ExpandConstant('{tmp}\Relayarr.exe'), 'kept') = 1;
end;

const
  MovingNow = 'Relayarr is being updated right now. Try again in a few minutes.';

function InitializeSetup: Boolean;
begin
  Result := True;
  Update := FileExists(ExpandConstant('{userpf}\Relayarr\Relayarr.exe'));
  ToMove := not HasMoved;
  if ExpandConstant('{param:MOVE}') <> '' then
    EndWith(MoveIt(ExpandConstant('{srcexe}'), IntToStr(StrToInt(ExpandConstant('{param:MOVE}')))))
  else if Pos('\config\systemprofile', Lowercase(ExpandConstant('{localappdata}'))) > 0 then
  begin
    { SYSTEM. Moved or not, there's nothing here to install for it. }
    if ToMove then
      EndWith(MoveIt(ExpandConstant('{srcexe}'), ''))
    else
      EndWith(0);
  end
  else if Elevated then
  begin
    SuppressibleMsgBox('Open Setup without "Run as administrator". Relayarr installs for the person who opens it.', mbError, MB_OK, IDOK);
    Result := False;
  end
  else if not ToMove and not Moving then
  begin
    KeptData := HasKeptData;
    ToMove := KeptData;
  end;
end;

function EnvFile: String;
begin
  Result := DataDir + '\relayarr.env';
end;

{ The folders chosen on their page. }
function MoviesDir: String;
begin
  Result := LibraryPage.Values[0];
end;
function TvDir: String;
begin
  Result := LibraryPage.Values[1];
end;
function DownloadsDir: String;
begin
  Result := LibraryPage.Values[2];
end;

{ Whether Relayarr was here before, with the folders it has: then they, and their lines in relayarr.env, stay as they are,
  even while a drive is away. }
function KeepsFolders: Boolean;
begin
  Result := FoldersInUse and (MoviesDir = OfferedFolders[0]) and (TvDir = OfferedFolders[1]) and (DownloadsDir = OfferedFolders[2]);
end;

{ A line of relayarr.env without a byte order mark (the file saved by Notepad or PowerShell 5.1), read as one character or as
  its three bytes. }
function EnvLine(const Line: String): String;
begin
  Result := Trim(Line);
  if Copy(Result, 1, 1) = #$FEFF then
    Result := Copy(Result, 2, Length(Result))
  else if Copy(Result, 1, 3) = #$EF#$BB#$BF then
    Result := Copy(Result, 4, Length(Result));
end;

{ The setting a line is about, as Relayarr reads it (EnvFile): spaces around it are no part of it. }
function EnvKey(const Line: String): String;
begin
  Result := Trim(Copy(EnvLine(Line), 1, Pos('=', EnvLine(Line)) - 1));
end;

{ KEY's value in relayarr.env, else Default: so an update offers the folders already in use. Read as Relayarr does:
  the last one, without the spaces and double quotes around it. }
function EnvValue(const Key, Default: String): String;
var
  Lines: TArrayOfString;
  I: Integer;
  Line: String;
begin
  Result := Default;
  if LoadStringsFromFile(EnvFile, Lines) then
    for I := 0 to GetArrayLength(Lines) - 1 do
      if EnvKey(Lines[I]) = Key then
      begin
        Line := EnvLine(Lines[I]);
        Result := Trim(Copy(Line, Pos('=', Line) + 1, Length(Line)));
        if (Length(Result) >= 2) and (Result[1] = '"') and (Result[Length(Result)] = '"') then
          Result := Copy(Result, 2, Length(Result) - 2);
      end;
end;

function PowerShell: String;
begin
  Result := ExpandConstant('{sys}\WindowsPowerShell\v1.0\powershell.exe');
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

{ What Setup will do, on the last page before it does. Said as it opens, when Inno puts its own words there. }
procedure SayWhatItWillDo;
begin
  if KeptData then
    WizardForm.ReadyLabel.Caption :=
      'Relayarr was on this PC before. Its settings, apps and download history will be brought back.' + #13#10#13#10 +
      'Relayarr and its apps will run only while you''re signed in to this PC. Downloads wait until you are.' + #13#10#13#10 +
      'Click Install to continue.'
  else if ToMove then
    WizardForm.ReadyLabel.Caption :=
      'Relayarr will be updated. Your settings, apps and download history are kept.' + #13#10#13#10 +
      'Relayarr and its apps will now run only while you''re signed in to this PC. Downloads wait until you are.' + #13#10#13#10 +
      'Click Install to continue.'
  else if Update then
    WizardForm.ReadyLabel.Caption := 'Relayarr will be updated. Your settings are kept.'
  else
    WizardForm.ReadyLabel.Caption :=
      'Relayarr will run in the background while you''re signed in to this PC. Couchdog and your other devices can connect to it.';
  WizardForm.ReadyLabel.AdjustHeight;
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
  SayWhatItWillDo;
  Top := WizardForm.ReadyLabel.Top + WizardForm.ReadyLabel.Height + ScaleY(12);
  if AnyFound then
  begin
    Name := TNewStaticText.Create(WizardForm);
    Name.Parent := Page;
    Name.Left := WizardForm.ReadyMemo.Left;
    Name.Top := Top;
    Name.Font.Style := [fsBold];
    Name.Caption := 'Apps on this PC';
    Top := Top + ScaleY(24);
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
  { With none found, the one line above says it: no list of four "not found". }
  if AnyFound then
  for I := 0 to GetArrayLength(FoundRows) - 1 do
  begin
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
    How.Top := Top + ScaleY(16);
    How.Width := WizardForm.ReadyMemo.Width - ScaleX(18);
    How.AutoSize := False;
    How.Caption := Field(FoundRows[I], 2);
    Top := Top + ScaleY(37);
  end;
  LibraryLabel := TNewStaticText.Create(WizardForm);
  LibraryLabel.Parent := Page;
  LibraryLabel.Left := WizardForm.ReadyMemo.Left;
  LibraryLabel.Top := Top + ScaleY(6);
  LibraryLabel.Font.Style := [fsBold];
  Name := TNewStaticText.Create(WizardForm);
  Name.Parent := Page;
  Name.Left := WizardForm.ReadyMemo.Left;
  Name.Top := Top + ScaleY(58);
  Name.Caption := 'You''ll choose which apps Relayarr runs after setup, in your browser.';
end;

{ Downloads go beside the movies, until someone says otherwise. }
procedure MoviesChanged(Sender: TObject);
var
  Follow: Boolean;
begin
  Follow := DownloadsDir = DownloadsOffered;
  DownloadsOffered := DownloadsFor(Tidied(MoviesDir, 'Movies'));
  if Follow then
    LibraryPage.Values[2] := DownloadsOffered;
end;

procedure BrowseFolder(Sender: TObject);
var
  Dir: String;
  I: Integer;
begin
  I := TNewButton(Sender).Tag;
  Dir := LibraryPage.Values[I];
  if BrowseForFolder('Choose a folder.', Dir, True) then
    LibraryPage.Values[I] := Dir;
end;

{ A folder one of these names at the top of a local drive, or Default. Couchdog, when it's on this PC, finds each of those
  by itself: it looks in C:\Media and at the top of every local drive, for folders called Media, Movies, Films, TV or Shows. }
function FoundOnADrive(const One, Other, InMedia: String): String;
var
  Letter: Integer;
  Root: String;
begin
  for Letter := Ord('C') to Ord('Z') do
  begin
    Root := Chr(Letter) + ':\';
    if GetDriveType(Root) <> 3 then
      Continue;
    Result := Root + 'Media\' + InMedia;
    if DirExists(Root + 'Media') then
      Exit;
    Result := Root + One;
    if DirExists(Result) then
      Exit;
    Result := Root + Other;
    if DirExists(Result) then
      Exit;
  end;
  Result := 'C:\Media\' + InMedia;
end;

{ The folders to offer: the ones in use (relayarr.env; an older Relayarr had one for everything), else any already there. }
procedure OfferFolders;
var
  Media: String;
begin
  Media := EnvValue('RELAYARR_MEDIA', '');
  FoldersInUse := (Media <> '') or (EnvValue('RELAYARR_MOVIES_FOLDER', '') <> '');
  if not FoldersInUse then
  begin
    OfferedFolders[0] := FoundOnADrive('Movies', 'Films', 'movies');
    OfferedFolders[1] := FoundOnADrive('TV', 'Shows', 'tv');
    OfferedFolders[2] := DownloadsFor(OfferedFolders[0]);
    Exit;
  end;
  if Media = '' then
    Media := 'C:\Media';
  OfferedFolders[0] := EnvValue('RELAYARR_MOVIES_FOLDER', AddBackslash(Media) + 'movies');
  OfferedFolders[1] := EnvValue('RELAYARR_TV_FOLDER', AddBackslash(Media) + 'tv');
  OfferedFolders[2] := EnvValue('RELAYARR_USENET_FOLDER', EnvValue('RELAYARR_DOWNLOADS_FOLDER', AddBackslash(Media) + 'usenet'));
end;

{ The Folders page, before Ready. Text boxes and Browse of its own, rather than Setup's folder page, whose own check of the
  path comes first and says only "does not exist or is not accessible" (for a mapped drive, or a share). }
procedure MakeLibraryPage;
var
  Browse: TNewButton;
  Edit: TPasswordEdit;
  I: Integer;
begin
  OfferFolders;
  LibraryPage := CreateInputQueryPage(wpWelcome, 'Movies and TV folders', 'Where new movies and shows go.',
    'The folders can be on different drives. Files already in them stay as they are. If you already have Sonarr or Radarr, they ' +
    'keep their own folders: these are only for apps Relayarr installs.');
  LibraryPage.Add('&Movies:', False);
  LibraryPage.Add('&TV:', False);
  LibraryPage.Add('&Downloads, until they''re finished (quickest on the same drive as your movies):', False);
  DownloadsOffered := DownloadsFor(OfferedFolders[0]);
  for I := 0 to 2 do
  begin
    LibraryPage.Values[I] := OfferedFolders[I];
    Edit := LibraryPage.Edits[I];
    Browse := TNewButton.Create(LibraryPage);
    Browse.Parent := Edit.Parent;
    Browse.Tag := I;
    Browse.Caption := 'Browse...';
    Browse.Width := ScaleX(75);
    Browse.Height := WizardForm.NextButton.Height;
    Browse.Left := Edit.Left + Edit.Width - Browse.Width;
    Browse.Top := Edit.Top + (Edit.Height - Browse.Height) div 2;
    Browse.TabOrder := Edit.TabOrder + 1;
    Edit.Width := Edit.Width - Browse.Width - ScaleX(10);
    Browse.OnClick := @BrowseFolder;
  end;
  LibraryPage.Edits[0].OnChange := @MoviesChanged;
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
  if ToMove then
    StepLabels[1].Caption := '      Moving your settings and apps'
  else
    StepLabels[1].Caption := '      Letting your other devices connect';
  StepLabels[2].Caption := '      Starting Relayarr';
  if ToMove then
    Exit;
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
  { The files' names aren't shown as they're copied: they mean nothing to whoever is installing. The bar shows it's moving. }
  WizardForm.FilenameLabel.Visible := False;
  InsetHeaderIcon;
  MakeLibraryPage;
  if not ToMove and not Moving then
    StartFindingApps;
  ShowSteps;
end;

{ And worth opening: not where that would have them make a new account, with what they had still to be brought over. }
function IsStarted: Boolean;
begin
  Result := Started and (MoveResult = 0);
end;

function ShouldSkipPage(PageID: Integer): Boolean;
begin
  { A move keeps the folders and the apps as they are. }
  Result := (PageID = LibraryPage.ID) and (ToMove or Moving);
end;

{ The Folders page's own Next: the folders checked before Setup's own check of them (which would say only "does not exist
  or is not accessible"). A whole drive gets a folder of its own, said. }
function LibraryNextClick(Sender: TWizardPage): Boolean;
var
  I: Integer;
  Names: array[0..2] of String;
  Given, Made, Wrong: String;
begin
  Result := True;
  if KeepsFolders then
    Exit;
  Names[0] := 'Movies';
  Names[1] := 'TV';
  Names[2] := 'Relayarr downloads';
  Wrong := '';
  Made := '';
  for I := 0 to 2 do
  begin
    Given := RemoveBackslash(Trim(LibraryPage.Values[I]));
    LibraryPage.Values[I] := Tidied(Given, Names[I]);
    if (Length(Given) = 2) and (Given[2] = ':') then
      Made := Made + #13#10 + LibraryPage.Values[I];
    if Wrong = '' then
      Wrong := FolderProblem(LibraryPage.Values[I]);
    if (Wrong = '') and (I < 2) then
      Wrong := BesideProblem(LibraryPage.Values[I]);
  end;
  if Wrong = '' then
    Wrong := FoldersProblem(MoviesDir, TvDir, DownloadsDir);
  Result := Wrong = '';
  if not Result then
    SuppressibleMsgBox(Wrong, mbError, MB_OK, IDOK)
  else if Made <> '' then
    SuppressibleMsgBox('You chose a whole drive, so Relayarr uses a folder on it:' + #13#10 + Made, mbInformation, MB_OK, IDOK);
end;

{ On leaving the Folders page: the apps found, on the Ready page (once). }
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

{ The link to open: the page, with the one-time setup code while the account isn't made yet. }
function SetupLink(Param: String): String;
begin
  Result := PageHere;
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

{ relayarr.env: what was found this time (the last time's left out), and the folders, where they're new. No setup code: Relayarr
  makes its own (an older relayarr.env's is dropped). }
procedure WriteEnv;
var
  Lines, Found, Kept: TArrayOfString;
  I, N: Integer;
  Key: String;
begin
  if not LoadStringsFromFile(EnvFile, Lines) then
    SetArrayLength(Lines, 0);
  SetArrayLength(Kept, 0);
  N := 0;
  for I := 0 to GetArrayLength(Lines) - 1 do
  begin
    Key := EnvKey(Lines[I]);
    if (Pos('SONARR_', Key) = 1) or (Pos('RADARR_', Key) = 1) or (Pos('PROWLARR_', Key) = 1) or (Pos('SABNZBD_', Key) = 1) or
       (Key = 'RELAYARR_SETUP_CODE') or
       (not KeepsFolders and ((Key = 'RELAYARR_MOVIES_FOLDER') or (Key = 'RELAYARR_TV_FOLDER') or (Key = 'RELAYARR_DOWNLOADS_FOLDER') or (Key = 'RELAYARR_USENET_FOLDER'))) then
      Continue;
    SetArrayLength(Kept, N + 1);
    Kept[N] := Lines[I];
    N := N + 1;
  end;
  if not KeepsFolders then
  begin
    SetArrayLength(Kept, N + 3);
    Kept[N] := 'RELAYARR_MOVIES_FOLDER=' + MoviesDir;
    Kept[N + 1] := 'RELAYARR_TV_FOLDER=' + TvDir;
    Kept[N + 2] := 'RELAYARR_DOWNLOADS_FOLDER=' + DownloadsDir;
    N := N + 3;
  end;
  if LoadStringsFromFile(ExpandConstant('{tmp}\found.env'), Found) then
    for I := 0 to GetArrayLength(Found) - 1 do
    begin
      SetArrayLength(Kept, N + 1);
      Kept[N] := Found[I];
      N := N + 1;
    end;
  { Nobody has run Relayarr yet on a new install, so nobody has made its folder. }
  ForceDirectories(DataDir);
  if not SaveStringsToFile(EnvFile, Kept, False) then
    SuppressibleMsgBox('Setup couldn''t save your folders in ' + EnvFile + '. Run Setup again.', mbError, MB_OK, IDOK);
end;

{ An update stops Relayarr first, so its files can be replaced; one that won't stop stops the update before anything
  changes, rather than leave a Relayarr half replaced. Then it's kept from starting until they're in place. }
function PrepareToInstall(var NeedsRestart: Boolean): String;
var
  Tries: Integer;
begin
  Result := '';
  { The move's own has it held for it. }
  if not Moving and not TakeMoveLock then
  begin
    Result := MovingNow;
    Exit;
  end;
  StarterLock := OpenMutex(0, False, 'Global\Relayarr-' + GetSidOfMe);
  for Tries := 1 to 3 do
  begin
    if Update then
    begin
      Stopped := True;
      Starter('stop');
    end;
    { Its task may have started it again just then. Left behind by one that was ended (128), it's free. }
    case WaitForSingleObject(StarterLock, 2000) of
      0, 128: Exit;
    end;
  end;
  Result := 'Couldn''t stop Relayarr to update it. Restart this PC, then try again.';
end;

procedure LetItRun;
begin
  if StarterLock <> 0 then
  begin
    ReleaseMutex(StarterLock);
    CloseHandle(StarterLock);
    StarterLock := 0;
  end;
  if MoveLock <> 0 then
  begin
    ReleaseMutex(MoveLock);
    CloseHandle(MoveLock);
    MoveLock := 0;
  end;
end;

{ The file Windows asks about, and runs: this one, held so it can't be changed, or a copy of it where an administrator
  may not reach it (a network drive is one person's). }
function SetupToAskFor: String;
begin
  Result := ExpandConstant('{srcexe}');
  if (Copy(Result, 1, 2) = '\\') or (GetDriveType(ExtractFileDrive(Result) + '\') = 4) then
  begin
    Result := ExpandConstant('{tmp}\Relayarr-Setup.exe');
    CopyFile(ExpandConstant('{srcexe}'), Result, False);
  end;
  Held := TFileStream.Create(Result, fmOpenRead or fmShareDenyWrite);
end;

{ Whether it can have the ports it can't start without, and who has one it can't. }
procedure LookAtPorts;
var
  PortFile: String;
  Lines: TArrayOfString;
begin
  PortFile := ExpandConstant('{tmp}\port.txt');
  PortTaken := Starter('port "' + PortFile + '"');
  { Anything else says nothing of the ports: starting it will tell. }
  if (PortTaken < 1) or (PortTaken > 3) then
    PortTaken := 0;
  PortTakenBy := '';
  if LoadStringsFromFile(PortFile, Lines) and (GetArrayLength(Lines) > 0) then
  begin
    Port := Trim(Lines[0]);
    if GetArrayLength(Lines) > 1 then
      PortTakenBy := Trim(Lines[1]);
  end;
  if PortTaken <> 0 then
    Log(Format('Port %s is taken (%d) by %s', [Port, PortTaken, PortTakenBy]));
end;

function WhoHasThePort: String;
begin
  if PortTaken = 3 then
    Result := 'Windows is holding port ' + Port + ', which Relayarr needs.'
  else if PortTakenBy <> '' then
    Result := PortTakenBy + ' is using port ' + Port + ', which Relayarr needs.'
  else
    Result := 'Another program on this PC is using port ' + Port + ', which Relayarr needs.';
end;

{ Asks them to free the port, and whether to try again. Never where nobody is there to answer. }
function TryAgain: Boolean;
var
  Words: String;
begin
  if PortTaken = 3 then
    Words := 'Restart this PC. Relayarr starts by itself once the port is free.'
  else if PortTakenBy <> '' then
    Words := 'Close it, then choose Try again.'
  else
    Words := 'Close that program, then choose Try again. If you don''t know which it is, restart this PC. Relayarr starts by itself once the port is free.';
  Result := SuppressibleTaskDialogMsgBox('Relayarr can''t start yet', WhoHasThePort + #13#10#13#10 + Words, mbError,
    MB_RETRYCANCEL, ['Try again', 'Not now'], 0, IDCANCEL) = IDRETRY;
end;

{ Started, and answering or not: it gives up as soon as it's known that it can't start. }
procedure StartAndWait;
var
  AddressFile: String;
  Lines: TArrayOfString;
begin
  { Starting can take a while (seconds, or a minute on a busy PC): the bar moves meanwhile, and Run keeps the wizard
    movable, so it doesn't look stuck. }
  WizardForm.StatusLabel.Caption := 'Starting Relayarr. This can take a minute...';
  AddressFile := ExpandConstant('{tmp}\address.txt');
  if Starter('start') <> 0 then
    Exit;
  Started := Starter('wait "' + AddressFile + '"') = 0;
  if Started then
    ReadSetupCode;
  if LoadStringsFromFile(AddressFile, Lines) and (GetArrayLength(Lines) > 2) then
  begin
    PageHere := Trim(Lines[2]);
    Address := 'http://' + Trim(Lines[0]) + ':' + Trim(Lines[1]);
  end;
end;

{ After a move too: one made meanwhile may have been for someone else. Left with a port taken, its task is started all the
  same: it tries again each minute, so Relayarr runs once the port is free. }
procedure StartIt;
begin
  LookAtPorts;
  while not Started do
  begin
    if PortTaken = 0 then
    begin
      StartAndWait;
      if Started then
        Exit;
      { Something may have taken one just then. }
      LookAtPorts;
      if PortTaken = 0 then
        Exit;
    end;
    if PortTaken = 2 then
      Exit;
    if not TryAgain then
    begin
      Starter('start');
      Exit;
    end;
    { Its task may have started it meanwhile, and it waits a minute between tries: afresh instead. }
    Starter('stop');
    LookAtPorts;
  end;
end;

{ What a new install has of its own: its settings, with the apps found here, and its folders, with the ones deleted files
  are kept in beside them (Config.kt). Those of an install that was here are as they were, and may be on a drive that's away. }
procedure MakeItsOwn;
var
  Sid: String;
begin
  WriteEnv;
  if KeepsFolders then
    Exit;
  Sid := GetSidOfMe;
  MakeLibraryFolder(MoviesDir, Sid);
  MakeLibraryFolder(TvDir, Sid);
  MakeLibraryFolder(DownloadsDir, Sid);
  MakeLibraryFolder(Beside(MoviesDir, 'Relayarr deleted files'), Sid);
  MakeLibraryFolder(Beside(TvDir, 'Relayarr deleted files'), Sid);
end;

{ Not where it lets this do anything already: UAC off, or Windows' own Administrator. }
function WindowsAsks: Boolean;
var
  Token: Int64;
  Whole, Returned: Cardinal;
begin
  Result := True;
  if OpenProcessToken(-1, 8, Token) then
  begin
    { TokenElevation }
    Result := not (GetTokenInformation(Token, 20, Whole, 4, Returned) and (Whole <> 0));
    CloseHandle(Token);
  end;
end;

{ Just before Windows asks: why, what it shows, and what No means. }
procedure SayWhyWindowsAsks(const Why, IfNo: String);
begin
  if not WizardSilent and WindowsAsks then
    TaskDialogMsgBox('Windows will ask for permission next', Why + #13#10#13#10 +
      'If your account isn''t an administrator''s, Windows will ask for an administrator''s password.' + #13#10#13#10 +
      'If you choose No, ' + IfNo, mbInformation, MB_OK, ['Continue'], IDOK);
end;

procedure CurStepChanged(CurStep: TSetupStep);
var
  Window: String;
  Names: TArrayOfString;
begin
  { Cut off after this, the starter has it all put in place again (Runner.cs). }
  if CurStep = ssInstall then
  begin
    ForceDirectories(ExpandConstant('{app}'));
    SaveStringToFile(ExpandConstant('{app}\installing'), '', False);
  end;
  if CurStep <> ssPostInstall then
    Exit;
  Installed := True;
  if Starter('register "' + ExpandConstant('{tmp}\task.txt') + '"') <> 0 then
  begin
    RefusedTask := 'Relayarr-' + GetSidOfMe;
    if LoadStringsFromFile(ExpandConstant('{tmp}\task.txt'), Names) and (GetArrayLength(Names) > 0) then
      RefusedTask := Names[0];
    Log('Windows refused the task ' + RefusedTask);
  end;
  DeleteFile(ExpandConstant('{app}\installing'));
  { It can't start by itself, so nothing is moved to it. }
  if RefusedTask <> '' then
  begin
    LetItRun;
    if ToMove and not KeptData then
      MoveResult := TaskRefused;
    Exit;
  end;
  if ToMove and not Moving then
    SetupLock := OpenMutex(0, False, 'Global\Relayarr-Setup-' + GetSidOfMe);
  LetItRun;
  if Moving then
    Exit;
  StepDone(0);
  if not ToMove then
    MakeItsOwn;
  WizardForm.ProgressGauge.Style := npbstMarquee;
  Window := IntToStr(WizardForm.Handle);
  if ToMove then
  begin
    WizardForm.StatusLabel.Caption := 'Moving your settings and apps. This can take a few minutes...';
    if KeptData then
      SayWhyWindowsAsks('To bring back your settings, apps and download history, Windows will ask about Relayarr Setup.',
        'Relayarr is installed without them. They stay where they are, and you can run Setup again.')
    else
      SayWhyWindowsAsks('To update Relayarr and keep your settings, apps and download history, Windows will ask about Relayarr Setup.',
        'Relayarr isn''t updated. It still runs as it did before.');
    MoveResult := Starter('move-me "' + SetupToAskFor + '" ' + IntToStr(GetCurrentProcessId) + ' ' + Window);
    { What it waited for may have been ended once the new one had answered. }
    if (KeptData and not HasKeptData) or (not KeptData and HasMoved) then
      MoveResult := 0;
    if MoveResult <> 0 then
      RegQueryStringValue(HKLM, MoveNowKey, 'Why', MoveWhy);
    if (MoveResult <> 0) and KeptData then
    begin
      { There's no service to go back to, so it's installed new, before anything may start it. }
      Log('What is in ' + ExpandConstant('{commonappdata}') + '\Relayarr was not brought over: it stays there.');
      StartFindingApps;
      FinishFindingApps;
      MakeItsOwn;
      { Anyone here can make that folder. One that someone did is none of theirs, and no reason not to go on. }
      if MoveResult = NotOurs then
      begin
        OthersFolder := MoveWhy;
        Log(OthersFolder + ' belongs to another account, so it was not used.');
        MoveResult := 0;
        KeptData := False;
        ToMove := False;
      end;
    end;
    CloseHandle(SetupLock);
    LetIn := Starter('lets-in') = 0;
  end
  else if WizardSilent then
    { An update nobody is there to see: never a question from Windows. }
    LetIn := True
  else
  begin
    WizardForm.StatusLabel.Caption := 'Letting your other devices connect...';
    if Starter('lets-in') <> 0 then
      SayWhyWindowsAsks('So Couchdog and your other devices can reach Relayarr, Windows will ask about "Network Command Shell", a part of Windows. ' +
        'Once Relayarr is set up, nobody gets in without signing in.',
        'Relayarr works on this PC only, until you run Setup again.');
    LetIn := Starter('allow ' + Window) = 0;
  end;
  if (MoveResult = 0) or KeptData then
  begin
    if LetIn and (MoveResult = 0) then
      StepDone(1);
    StartIt;
    if Started then
      StepDone(2);
  end;
  WizardForm.ProgressGauge.Style := npbstNormal;
  Log(Format('Answering: %d', [Ord(Started)]));
end;

{ Ends as it began where it didn't get there: an update that stopped Relayarr and was cancelled, or failed part way,
  starts it again; a move that wasn't made leaves only the service, where that answers. }
procedure DeinitializeSetup;
begin
  LetItRun;
  if Stopped and not Installed then
    Starter('start')
  else if (MoveResult <> 0) and not KeptData then
  begin
    { It looks again at what's there, as a move may have been made since (Mover.cs). From here, as what it takes away
      can't be what runs it. }
    ExtractTemporaryFile('Relayarr.exe');
    ExtractTemporaryFile('Relayarr.xml');
    Run(ExpandConstant('{tmp}\Relayarr.exe'), 'give-up');
  end;
end;

{ A move that wasn't made is a failure to whoever ran Setup silently. }
function GetCustomSetupExitCode: Integer;
begin
  Result := Ord((MoveResult <> 0) or (RefusedTask <> '') or (Installed and not Moving and not Started));
end;

function AboutTheTask: String;
begin
  Result := 'Windows wouldn''t add Relayarr''s task to Task Scheduler. If there''s already a task named ' + RefusedTask +
    ', ask an administrator to delete it. Then run Setup again.';
end;

{ What stood in a move's way, and what to do about it. }
function AboutTheMove: String;
begin
  case MoveResult of
    LinkedFolder: Result := MoveWhy + ' is a link to another folder. Replace it with the folder itself, then run Setup again.';
    NoSpace: Result := 'There isn''t enough space. Free up ' + MoveWhy + ', then run Setup again.';
    CantUseFolder: Result := 'Your Windows account can''t change ' + MoveWhy + '. Give it permission to, then run Setup again.';
    TaskRefused: Result := AboutTheTask;
  else
    Result := 'To see why, open move.log in ' + ExpandConstant('{commonpf}\Relayarr\logs') + '.';
  end;
end;

{ What a service kept, where it wasn't brought over: nobody else has it, so it's never called an old copy. }
function AboutKeptData: String;
begin
  Result := 'Your settings, apps and download history from before weren''t brought over. They''re in ' +
    ExpandConstant('{commonappdata}') + '\Relayarr. Don''t delete that folder.';
end;

{ Setup's own does nothing with it on the last page. }
procedure LastPageClosed(Sender: TObject; var Action: TCloseAction);
begin
  Action := caNone;
  JustClose := True;
  WizardForm.NextButton.OnClick(WizardForm.NextButton);
end;

{ The last page's one button. }
<event('NextButtonClick')>
function LastPageNext(CurPageID: Integer): Boolean;
var
  Code: Integer;
begin
  Result := True;
  if (CurPageID = wpFinished) and IsStarted and not JustClose and not WizardSilent then
    ShellExec('open', SetupLink(''), '', '', SW_SHOWNORMAL, ewNoWait, Code);
end;

procedure CurPageChanged(CurPageID: Integer);
var
  Words: String;
begin
  if CurPageID = LibraryPage.ID then
    LibraryPage.OnNextButtonClick := @LibraryNextClick;
  if CurPageID = wpReady then
  begin
    SayWhatItWillDo;
    WizardForm.ReadyMemo.Visible := False;
    if not ToMove then
      LibraryLabel.Caption := 'Movies: ' + MoviesDir + #13#10 + 'TV: ' + TvDir + #13#10 + 'Downloads: ' + DownloadsDir;
  end;
  if CurPageID <> wpFinished then
    Exit;
  if MoveResult = NothingRuns then
    WizardForm.FinishedHeadingLabel.Caption := 'Relayarr isn''t running'
  else if (MoveResult <> 0) and KeptData then
    WizardForm.FinishedHeadingLabel.Caption := 'Your settings weren''t moved'
  else if MoveResult <> 0 then
    WizardForm.FinishedHeadingLabel.Caption := 'Relayarr wasn''t updated'
  else if not Started then
    WizardForm.FinishedHeadingLabel.Caption := 'Relayarr hasn''t started';
  if (MoveResult <> 0) and KeptData then
  begin
    Words := AboutKeptData + #13#10#13#10;
    case MoveResult of
      TurnedDown: Words := Words + 'To bring them over, run Setup again. When Windows asks for permission, choose Yes.';
      LinkedFolder, NoSpace, CantUseFolder: Words := Words + AboutTheMove;
    else
      Words := Words + 'To see why, open move.log in ' + DataDir + '\logs. To try again, run Setup again.';
    end;
    Words := Words + ' Don''t create an account in Relayarr until then.';
  end
  else if MoveResult = TurnedDown then
    Words := 'Relayarr wasn''t updated. It still runs as it did before.' + #13#10#13#10 +
      'To update it, run Setup again. When Windows asks for permission, choose Yes.'
  else if MoveResult = NothingRuns then
    Words := 'Couldn''t update Relayarr, and it isn''t running. Nothing is lost.' + #13#10#13#10 + 'Restart this PC, then run Setup again.'
  else if MoveResult <> 0 then
    Words := 'Couldn''t update Relayarr. It still runs as it did before, and nothing is lost.' + #13#10#13#10 + AboutTheMove
  else if RefusedTask <> '' then
  begin
    Words := 'Relayarr is installed, but it can''t start.' + #13#10#13#10 + AboutTheTask;
    if KeptData then
      Words := Words + #13#10#13#10 + AboutKeptData;
  end
  else if PortTaken = 2 then
    Words := 'Relayarr is already running on this PC for someone else, so yours can''t start.' + #13#10#13#10 +
      'To use yours, have them uninstall theirs first.'
  else if PortTaken <> 0 then
  begin
    Words := 'Relayarr is installed, but it can''t start. ' + WhoHasThePort + #13#10#13#10;
    if PortTaken = 3 then
      Words := Words + 'Restart this PC. Relayarr starts by itself once the port is free. If Windows still has it then, give Relayarr another one: '
    else if PortTakenBy <> '' then
      Words := Words + 'Close it. Relayarr then starts by itself, in a minute or two. To keep using that program, give Relayarr another port: '
    else
      Words := Words + 'Close that program, or restart this PC. Relayarr starts by itself once the port is free. To keep using that program, ' +
        'give Relayarr another port: ';
    Words := Words + 'github.com/relayarr/relayarr#another-port';
  end
  else if not Started then
    Words := 'Relayarr is installed, but it hasn''t started yet.' + #13#10#13#10 + 'To see why, choose Relayarr › Show log in the Start menu.'
  else if ToMove then
  begin
    if KeptData then
      Words := 'Relayarr is running, with your settings, apps and download history from before.'
    else
      Words := 'Relayarr is updated and running again.';
    Words := Words + ' On your other devices it''s at ' + Address + '.' + #13#10#13#10 +
      'The old copy of its data is in ' + ExpandConstant('{commonappdata}') + '\Relayarr. When everything looks right, you can delete that folder.';
  end
  else if SetupCode = '' then
    Words := 'Relayarr is running. On your other devices it''s at ' + Address + '.'
  else
  begin
    Words := 'A few steps are left, in your browser.';
    if LetIn then
      Words := Words + #13#10#13#10 + 'You can also do them on another device on your network:' + #13#10 + Address + '/welcome?code=' + SetupCode;
  end;
  if OthersFolder <> '' then
    Words := Words + #13#10#13#10 + 'The folder ' + OthersFolder + ' belongs to another Windows account, so Setup didn''t use it.';
  if Started and not LetIn and (MoveResult = 0) then
    Words := Words + #13#10#13#10 + 'Your other devices can''t connect yet. To let them, run Setup again. When Windows asks for permission, choose Yes.';
  WizardForm.FinishedLabel.Caption := Words;
  WizardForm.FinishedLabel.AdjustHeight;
  WizardForm.BackButton.Visible := False;
  if IsStarted then
  begin
    WizardForm.NextButton.Caption := 'Open Relayarr';
    WizardForm.NextButton.Width := ScaleX(110);
  end
  else
    WizardForm.NextButton.Caption := 'Close';
  { Where Cancel was, which this page doesn't have. }
  WizardForm.NextButton.Left := WizardForm.CancelButton.Left + WizardForm.CancelButton.Width - WizardForm.NextButton.Width;
  { Inno turns the X off on this page (SC_CLOSE). }
  WizardForm.OnClose := @LastPageClosed;
  EnableMenuItem(GetSystemMenu(WizardForm.Handle, False), $F060, 0);
end;

{ Not while a move is being made or undone, but for its own (/UNDOING), which has the lock. }
function InitializeUninstall: Boolean;
begin
  Result := (Pos('/UNDOING', Uppercase(GetCmdTail)) > 0) or TakeMoveLock;
  if not Result then
    SuppressibleMsgBox(MovingNow, mbInformation, MB_OK, IDOK);
end;

procedure CurUninstallStepChanged(CurUninstallStep: TUninstallStep);
var
  On: String;
begin
  if CurUninstallStep = usDone then
  begin
    { They may have set it for Relayarr, and it lets in anyone who walks up. }
    if not UninstallSilent and RegQueryStringValue(HKLM, WinlogonKey, 'AutoAdminLogon', On) and (On = '1') then
      MsgBox('This PC still signs in to Windows automatically.' + #13#10#13#10 +
        'To have it ask for a password again, press Windows+R, type netplwiz, then press Enter. Select "Users must enter a user name and password to use this computer", then click OK.', mbInformation, MB_OK);
  end
  else if CurUninstallStep = usUninstall then
  begin
    { Its tasks first, or one would start it again. }
    Starter('unregister');
    Starter('stop');
    if not UninstallSilent then
      Starter('disallow ' + IntToStr(UninstallProgressForm.Handle));
  end;
end;
