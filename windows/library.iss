// Relayarr's Setup: the library folder (included by relayarr.iss, and by test-run.iss, which checks it).

const
  DRIVE_NO_ROOT_DIR = 1;
  DRIVE_REMOTE = 4;
  { Everything Relayarr and Couchdog do in the library: what icacls calls Modify, for the folder and all that's in it. }
  Everything = ':(OI)(CI)M';

{ Windows' kind of disk of a drive: 3 is a fixed (local) one. }
function GetDriveType(Root: String): Cardinal;
  external 'GetDriveTypeW@kernel32.dll stdcall';

{ Whether they can change what's in Dir, or make it where it isn't there yet: tried, as its permissions alone don't say. }
function CanChange(const Dir: String): Boolean;
var
  At, Probe: String;
begin
  At := Dir;
  while (Length(At) > 3) and not DirExists(At) and (ExtractFileDir(At) <> At) do
    At := ExtractFileDir(At);
  Probe := AddBackslash(At) + '.relayarr-' + IntToStr(Random(1000000000));
  Result := CreateDir(Probe);
  if Result then
    Result := RemoveDir(Probe);
end;

{ Whether the library folder chosen will do, said if not: a folder, not a whole drive, that they can change. One on a
  mapped drive is given by the share's own address instead: Couchdog, which reads it too, may run where the letter means
  nothing. }
function LibraryAllowed(var Dir: String): Boolean;
var
  Wrong: String;
begin
  if (Length(Dir) >= 2) and (Dir[2] = ':') and (GetDriveType(Copy(Dir, 1, 2) + '\') = DRIVE_REMOTE) then
    Dir := RemoveBackslashUnlessRoot(ExpandUNCFileName(Dir));
  Wrong := '';
  if not (((Length(Dir) >= 3) and (Dir[2] = ':') and (Dir[3] = '\')) or ((Length(Dir) > 2) and (Copy(Dir, 1, 2) = '\\'))) then
    Wrong := 'Give the folder''s full path, like C:\Media.'
  else if (Length(Dir) = 3) and (Dir[2] = ':') then
    Wrong := 'Choose a folder on ' + Dir + ', not the whole drive: ' + Dir + 'Media, for example.'
  else if (Dir[2] = ':') and (GetDriveType(Copy(Dir, 1, 2) + '\') = DRIVE_NO_ROOT_DIR) then
    Wrong := 'There''s no drive ' + Copy(Dir, 1, 2) + ' on this PC.'
  else if not CanChange(Dir) then
    Wrong := 'Your Windows account can''t change ' + Dir + '. Choose another folder, or give your account permission to change this one.';
  Result := Wrong = '';
  if not Result then
    SuppressibleMsgBox(Wrong, mbError, MB_OK, IDOK);
end;

{ icacls's arguments for the library folder Dir, which Setup made (Made) or found there, for Sid, whose Relayarr it is, and
  for Couchdog, which reads and changes the same folder, where that's a Windows service here (CouchdogService); or none.
  Made here: its own permissions, not the drive's (C:\ lets every signed-in account change what's in a new folder, which
  would let any of them swap the recycle bin's folder for a link): they change it, the PC's users read, SYSTEM and
  Administrators have it all. Found there: only that service is added, and the rest is left as its owner set it. On a
  network share, neither: what it allows is the share's to say. }
function LibraryPermissions(const Dir, Sid: String; Made, CouchdogService: Boolean): String;
var
  Couchdog: String;
begin
  Result := '';
  Couchdog := '';
  if CouchdogService then
    Couchdog := ' "NT SERVICE\Couchdog' + Everything + '"';
  if Copy(Dir, 1, 2) = '\\' then
    Exit;
  if Made then
    Result := '"' + Dir + '" /inheritance:r /grant:r *S-1-5-18:(OI)(CI)F *S-1-5-32-544:(OI)(CI)F *' + Sid + ':(OI)(CI)F *S-1-5-32-545:(OI)(CI)RX' + Couchdog
  else if CouchdogService then
    Result := '"' + Dir + '" /grant' + Couchdog;
end;

{ The library folder, made where it isn't there yet. One found there that isn't theirs to open to Couchdog stays as it is:
  Relayarr can use it all the same. }
procedure MakeLibraryFolder(const Dir, Sid: String);
var
  Permissions: String;
  Made: Boolean;
begin
  Made := not DirExists(Dir);
  ForceDirectories(Dir);
  Permissions := LibraryPermissions(Dir, Sid, Made, RegKeyExists(HKLM, 'SYSTEM\CurrentControlSet\Services\Couchdog'));
  if Permissions <> '' then
    Run(ExpandConstant('{sys}\icacls.exe'), Permissions);
end;
