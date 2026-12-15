// Relayarr's Setup: the library folder's permissions (included by relayarr.iss, and by test-run.iss, which checks it).

{ icacls's arguments for the library folder [Dir], which Setup made ([Made]) or found there; or none, on a network
  share. Made here: its own permissions, not the drive's (C:\ lets every signed-in account change what's in a new
  folder, which would let any of them swap the recycle bin's folder for a link into Relayarr's data): the service
  writes, the PC's users read, SYSTEM and Administrators have it all. Found there: the service's write is added, and the
  rest is left as its owner set it. On a network share, neither: the service reaches it as this PC's own account, which
  these local permissions would leave out (and a Samba share may refuse them), so what it allows is the share's to say. }
function LibraryPermissions(const Dir: String; Made: Boolean): String;
begin
  if Copy(Dir, 1, 2) = '\\' then
    Result := ''
  else if Made then
    Result := '"' + Dir + '" /inheritance:r /grant:r *S-1-5-18:(OI)(CI)F *S-1-5-32-544:(OI)(CI)F "NT SERVICE\Relayarr:(OI)(CI)M" *S-1-5-32-545:(OI)(CI)RX'
  else
    Result := '"' + Dir + '" /grant "NT SERVICE\Relayarr:(OI)(CI)M"';
end;
