// Relayarr's Setup: the folders movies, shows and downloads go in (included by relayarr.iss, and by test-run.iss, which checks it).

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

function IsNetwork(const Dir: String): Boolean;
begin
  Result := Copy(Dir, 1, 2) = '\\';
end;

{ Whether Dir is a whole share, \\nas\movies, which has nothing beside it. }
function IsShare(const Dir: String): Boolean;
var
  Rest: String;
begin
  Rest := Copy(Dir, 3, Length(Dir));
  Delete(Rest, 1, Pos('\', Rest));
  Result := IsNetwork(Dir) and (Rest <> '') and (Pos('\', Rest) = 0);
end;

{ The folder Name beside Dir, on its drive, as Relayarr has it (Config.kt). }
function Beside(const Dir, Name: String): String;
begin
  if IsShare(Dir) then
    Result := Dir + '\' + Name
  else
    Result := AddBackslash(ExtractFileDir(Dir)) + Name;
end;

{ Where downloads go for movies in Dir: beside them, so nothing is copied once it's done; but on this PC where the movies
  are on another computer, as half a download is written many times over. }
function DownloadsFor(const Dir: String): String;
begin
  if IsNetwork(Dir) then
    Result := ExpandConstant('{sd}') + '\Relayarr downloads'
  else
    Result := Beside(Dir, 'Relayarr downloads');
end;

{ Dir as a whole path: a folder Name of its own on a whole drive, and one on a mapped drive by the share's own address, as
  Couchdog, which reads it too, may run where the letter means nothing. }
function Tidied(const Dir, Name: String): String;
begin
  Result := Trim(Dir);
  if (Length(Result) = 2) and (Result[2] = ':') then
    Result := Result + '\';
  Result := RemoveBackslashUnlessRoot(Result);
  if (Length(Result) = 3) and (Copy(Result, 2, 2) = ':\') then
    Result := Result + Name;
  if (Length(Result) >= 2) and (Result[2] = ':') and (GetDriveType(Copy(Result, 1, 2) + '\') = DRIVE_REMOTE) then
    Result := RemoveBackslashUnlessRoot(ExpandUNCFileName(Result));
end;

{ Whether A and B are one folder, or one is in the other. }
function Overlap(const A, B: String): Boolean;
begin
  Result := (Pos(AddBackslash(Lowercase(A)), AddBackslash(Lowercase(B))) = 1) or (Pos(AddBackslash(Lowercase(B)), AddBackslash(Lowercase(A))) = 1);
end;

{ Why the folder Dir won't do, or nothing: a whole path, on a drive that's here, that they can change. }
function FolderProblem(const Dir: String): String;
begin
  Result := '';
  if not (((Length(Dir) > 3) and (Dir[2] = ':') and (Dir[3] = '\')) or ((Length(Dir) > 2) and IsNetwork(Dir))) then
    Result := 'Give the folder''s full path, like C:\Media\movies.'
  else if (Dir[2] = ':') and (GetDriveType(Copy(Dir, 1, 2) + '\') = DRIVE_NO_ROOT_DIR) then
    Result := 'There''s no drive ' + Copy(Dir, 1, 2) + ' on this PC.'
  else if not CanChange(Dir) then
    Result := 'Your Windows account can''t change ' + Dir + '. Choose another folder, or give your account permission to change this one.';
end;

{ Why the movies or TV folder Dir won't do for what's beside it, or nothing: deleted files are kept there. }
function BesideProblem(const Dir: String): String;
begin
  Result := '';
  if not IsShare(Dir) and not CanChange(ExtractFileDir(Dir)) then
    Result := 'Relayarr keeps deleted files beside your movies and TV folders, and your Windows account can''t change ' + ExtractFileDir(Dir) +
      '. Choose another folder, or give your account permission to change this one.';
end;

{ Why these three won't do together, or nothing. }
function FoldersProblem(const Movies, TV, Downloads: String): String;
begin
  Result := '';
  if CompareText(Movies, TV) = 0 then
    Result := 'Choose different folders for movies and TV. In the same one, Couchdog couldn''t tell which are which.'
  else if Overlap(Movies, TV) then
    Result := 'Choose folders for movies and TV that aren''t inside each other. Couchdog would find the same files twice.'
  else if Overlap(Movies, Downloads) or Overlap(TV, Downloads) then
    Result := 'Choose a downloads folder that isn''t your movies or TV folder, or inside one. Couchdog would show downloads that aren''t finished.'
  else if IsNetwork(Downloads) then
    Result := 'Choose a downloads folder on a drive in this PC. Finished downloads are then moved to your movies and TV folders.';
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

{ One of the folders, made where it isn't there yet, with whatever it's in that isn't either: the permissions go on the first
  of those, and on all that's in it. One found there that isn't theirs to open to Couchdog stays as it is: Relayarr can use
  it all the same. }
procedure MakeLibraryFolder(const Dir, Sid: String);
var
  Permissions, First: String;
  Made: Boolean;
begin
  Made := not DirExists(Dir);
  First := Dir;
  while Made and not DirExists(ExtractFileDir(First)) and (ExtractFileDir(First) <> First) and (Length(ExtractFileDir(First)) > 3) do
    First := ExtractFileDir(First);
  ForceDirectories(Dir);
  Permissions := LibraryPermissions(First, Sid, Made, RegKeyExists(HKLM, 'SYSTEM\CurrentControlSet\Services\Couchdog'));
  if Permissions <> '' then
    Run(ExpandConstant('{sys}\icacls.exe'), Permissions);
end;
