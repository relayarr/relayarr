; Checks run.iss (Setup's way of running a command) and library.iss (the library folder's permissions) as Setup runs
; them: built and run by test-run.ps1 with /SILENT, it shows its wizard's progress page, runs the checks where
; relayarr.iss runs its commands (ssPostInstall), writes what it found to /RESULT=<file>, one "name: ok" or
; "name: FAILED ..." line per check, and ends.

[Setup]
AppName=Relayarr Run check
AppVersion=1
CreateAppDir=no
Uninstallable=no
PrivilegesRequired=lowest
OutputBaseFilename=test-run
; As relayarr.iss: run.iss's records are 64-bit Windows'.
SetupArchitecture=x64
ArchitecturesAllowed=x64compatible
AppPublisher=Relayarr
VersionInfoDescription=Relayarr Setup check
VersionInfoProductName=Relayarr
SetupIconFile=relayarr.ico

[Code]
#include "run.iss"
#include "library.iss"

var
  Results: TArrayOfString;

procedure Check(const Name: String; Ok: Boolean; const Said: String);
var
  N: Integer;
begin
  N := GetArrayLength(Results);
  SetArrayLength(Results, N + 1);
  if Ok then
    Results[N] := Name + ': ok'
  else
    Results[N] := Name + ': FAILED ' + Said;
end;

procedure CurStepChanged(CurStep: TSetupStep);
var
  Cmd, Folder: String;
  Code, I: Integer;
  Folders: array of String;
begin
  if CurStep <> ssPostInstall then
    Exit;
  Cmd := ExpandConstant('{cmd}');
  Code := Run(Cmd, '/c exit 3');
  Check('exit code', Code = 3, 'got ' + IntToStr(Code));
  Code := Run(Cmd, '/c exit 0');
  Check('exit code 0', Code = 0, 'got ' + IntToStr(Code));
  Code := Run(ExpandConstant('{sys}\no-such-program.exe'), '');
  Check('not started', Code = -1, 'got ' + IntToStr(Code));
  // Folders named as a library folder or an account's profile can be (Setup's {tmp} is in the profile), each found by
  // that very name (-LiteralPath: no wildcards, so a letter turned into ? isn't found): % kept rather than PATH's value
  // put in its place, letters outside the ANSI code page kept, & and brackets inside quotes.
  SetArrayLength(Folders, 4);
  Folders[0] := 'a%PATH%b';
  Folders[1] := 'Jos' + #$E9;
  Folders[2] := #$732B;
  Folders[3] := 'Tom & Jerry (Admin)';
  for I := 0 to GetArrayLength(Folders) - 1 do
  begin
    Folder := ExpandConstant('{tmp}\') + Folders[I];
    ForceDirectories(Folder);
    Code := Run(ExpandConstant('{sys}\WindowsPowerShell\v1.0\powershell.exe'),
      '-NoProfile -NonInteractive -Command "if (Test-Path -LiteralPath ''' + Folder + ''') { exit 0 } else { exit 5 }"');
    Check('folder ' + IntToStr(I + 1) + ' found by its name', Code = 0, 'exit ' + IntToStr(Code));
  end;
  // A program whose own path has & and brackets, as one under such a profile does.
  FileCopy(ExpandConstant('{sys}\icacls.exe'), Folder + '\icacls.exe', False);
  Code := Run(Folder + '\icacls.exe', '"' + Folder + '"');
  Check('program in folder 4 runs', Code = 0, 'exit ' + IntToStr(Code));
  // The wizard stays enabled and answering while Setup waits on a command: Inno's own wait disables it, so it can't be
  // moved (test-answers.ps1: 1 a window disabled, 3 one not answering, 2 none shown, 4 it couldn't look).
  Code := Run(ExpandConstant('{sys}\WindowsPowerShell\v1.0\powershell.exe'),
    '-NoProfile -NonInteractive -ExecutionPolicy Bypass -File "' + ExpandConstant('{param:answers}') + '" -SetupPid ' +
    IntToStr(GetCurrentProcessId));
  Check('wizard enabled while waiting', Code = 0, 'exit ' + IntToStr(Code));
  // The library's permissions: its own for a folder Setup made, only Couchdog's service added to one found there, and none
  // set on a network share (the share's to say).
  Check('library made here', LibraryPermissions('D:\Media', 'S-1-5-21-1', True, False) =
    '"D:\Media" /inheritance:r /grant:r *S-1-5-18:(OI)(CI)F *S-1-5-32-544:(OI)(CI)F *S-1-5-21-1:(OI)(CI)F *S-1-5-32-545:(OI)(CI)RX',
    LibraryPermissions('D:\Media', 'S-1-5-21-1', True, False));
  Check('library made here beside Couchdog''s service', Pos(' "NT SERVICE\Couchdog:(OI)(CI)M"', LibraryPermissions('D:\Media', 'S-1-5-21-1', True, True)) > 0, '');
  Check('library found there', LibraryPermissions('D:\Media', 'S-1-5-21-1', False, False) = '', '');
  Check('library found there beside Couchdog''s service', LibraryPermissions('D:\Media', 'S-1-5-21-1', False, True) = '"D:\Media" /grant "NT SERVICE\Couchdog:(OI)(CI)M"', '');
  Check('library on a share', LibraryPermissions('\\nas\media', 'S-1-5-21-1', True, True) = '', '');
  // The three folders: a whole drive gets one of its own, downloads are beside the movies but never on another computer, and
  // none is in another.
  Check('a folder on a whole drive', (Tidied('C:', 'Movies') = 'C:\Movies') and (Tidied(' C:\ ', 'TV') = 'C:\TV') and (Tidied('C:\Media\', 'TV') = 'C:\Media'), '');
  Check('downloads beside the movies', (DownloadsFor('D:\Movies') = 'D:\Relayarr downloads') and (DownloadsFor('D:\Media\movies') = 'D:\Media\Relayarr downloads'), '');
  Check('downloads stay on this PC', DownloadsFor('\\nas\movies') = ExpandConstant('{sd}\Relayarr downloads'), '');
  Check('beside a share is in it', (Beside('\\nas\movies', 'x') = '\\nas\movies\x') and (Beside('\\nas\media\movies', 'x') = '\\nas\media\x'), '');
  Check('three apart', FoldersProblem('D:\Movies', 'E:\TV', 'D:\Relayarr downloads') = '', '');
  Check('two the same', FoldersProblem('D:\Media', 'd:\media', 'D:\x') <> '', '');
  Check('one in the other', (FoldersProblem('D:\Media', 'D:\Media\TV', 'D:\x') <> '') and (FoldersProblem('D:\Media', 'D:\Media TV', 'D:\x') = ''), '');
  Check('downloads in the movies', FoldersProblem('D:\Movies', 'E:\TV', 'D:\Movies\new') <> '', '');
  Check('downloads on another computer', FoldersProblem('D:\Movies', 'E:\TV', '\\nas\new') <> '', '');
  // One they can change, there or not yet, and one they can't.
  Check('a folder of theirs', CanChange(Folder) and CanChange(Folder + '\a\b') and not DirExists(Folder + '\a'), '');
  ForceDirectories(Folder + '\denied');
  Run(ExpandConstant('{sys}\icacls.exe'), '"' + Folder + '\denied" /deny *S-1-1-0:(WD,AD)');
  Check('beside a folder of theirs', BesideProblem(Folder + '\a') = '', '');
  Check('beside one that isn''t', Pos(Folder + '\denied.', BesideProblem(Folder + '\denied\a')) > 0, '');
  Check('a whole share has nothing beside it', BesideProblem('\\nas\movies') = '', '');
  Check('a folder that isn''t', not CanChange(Folder + '\denied') and not CanChange(Folder + '\denied\a'), '');
  SaveStringsToFile(ExpandConstant('{param:result}'), Results, False);
end;
