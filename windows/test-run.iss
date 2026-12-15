; Checks run.iss (Setup's way of running a command) and library.iss (the library folder's permissions) as Setup runs them: built and run by test-run.ps1, it shows no window,
; writes what it found to /RESULT=<file>, one "name: ok" or "name: FAILED ..." line per check, and exits.

[Setup]
AppName=Relayarr Run check
AppVersion=1
CreateAppDir=no
Uninstallable=no
PrivilegesRequired=lowest
OutputBaseFilename=test-run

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

function InitializeSetup: Boolean;
var
  Cmd, Folder: String;
  Code: Integer;
begin
  Cmd := ExpandConstant('{cmd}');
  Code := Run(Cmd, '/c exit 3');
  Check('exit code', Code = 3, 'got ' + IntToStr(Code));
  Code := Run(Cmd, '/c exit 0');
  Check('exit code 0', Code = 0, 'got ' + IntToStr(Code));
  // A folder whose name has % in it, as a library folder's might: given to icacls (as Setup gives it) by that very
  // name, not with PATH's value put in its place, which would be a folder that isn't there (exit 2).
  Folder := ExpandConstant('{tmp}\a%PATH%b');
  ForceDirectories(Folder);
  Code := Run(ExpandConstant('{sys}\icacls.exe'), '"' + Folder + '"');
  Check('percent kept for icacls', Code = 0, 'exit ' + IntToStr(Code));
  // The library's permissions: its own for a folder Setup made, the service's write added to one found there, and none
  // set on a network share (the share's to say).
  Check('library made here', Pos('/inheritance:r', LibraryPermissions('D:\Media', True)) > 0, LibraryPermissions('D:\Media', True));
  Check('library found there', Pos('/grant "NT SERVICE', LibraryPermissions('D:\Media', False)) > 0, LibraryPermissions('D:\Media', False));
  Check('library on a share, made', LibraryPermissions('\\nas\media', True) = '', LibraryPermissions('\\nas\media', True));
  Check('library on a share, found', LibraryPermissions('\\nas\media', False) = '', LibraryPermissions('\\nas\media', False));
  SaveStringsToFile(ExpandConstant('{param:result}'), Results, False);
  Result := False;
end;
