// Relayarr's Setup: running a command while the wizard keeps answering (included by relayarr.iss, and by
// test-run.iss, which checks it). Inno's Exec with ewWaitUntilTerminated doesn't handle the window's messages while
// it waits, so the window can't be moved or redrawn meanwhile; Run does.

{ Windows' own message pump, for waiting without freezing the window: Exec's ewWaitUntilTerminated doesn't handle the
  window's messages while it waits, so it can't be moved or redrawn meanwhile. }
type
  { MSG as 64-bit Windows lays it out: 48 bytes, never read here, only handed back. }
  TMsg = record
    A, B, C, D, E, F: Int64;
  end;

const
  PM_REMOVE = 1;

function PeekMessage(var lpMsg: TMsg; hWnd: HWND; wMsgFilterMin, wMsgFilterMax, wRemoveMsg: Cardinal): Boolean;
  external 'PeekMessageW@user32.dll stdcall';
function TranslateMessage(var lpMsg: TMsg): Boolean;
  external 'TranslateMessage@user32.dll stdcall';
function DispatchMessage(var lpMsg: TMsg): Int64;
  external 'DispatchMessageW@user32.dll stdcall';

procedure HandleMessages;
var
  Msg: TMsg;
begin
  while PeekMessage(Msg, 0, 0, 0, PM_REMOVE) do
  begin
    TranslateMessage(Msg);
    DispatchMessage(Msg);
  end;
end;

{ Waits about Ms milliseconds, handling the window's messages all the while. }
procedure Pause(Ms: Integer);
var
  I: Integer;
begin
  for I := 1 to Ms div 25 do
  begin
    HandleMessages;
    Sleep(25);
  end;
end;

var
  Runs: Integer;

{ Runs Exe with Params, hidden, and gives its exit code (-1 if it didn't start), with the window answering all the
  while: the command runs from a .cmd of its own that writes its exit code last, and this waits for that file. }
function Run(const Exe, Params: String): Integer;
var
  Script, Done, Line: String;
  Lines: TArrayOfString;
  Code, Waited: Integer;
begin
  Runs := Runs + 1;
  Script := ExpandConstant('{tmp}\run-' + IntToStr(Runs) + '.cmd');
  Done := ExpandConstant('{tmp}\run-' + IntToStr(Runs) + '.done');
  // The redirect first: "echo 0> file" would read as redirecting handle 0.
  // cmd reads % as the start of a variable, in a .cmd file as anywhere: each one doubled stays itself.
  Line := '"' + Exe + '" ' + Params;
  StringChangeEx(Line, '%', '%%', True);
  SaveStringToFile(Script, '@echo off' + #13#10 + Line + #13#10 +
    '>"' + Done + '.part" echo %ERRORLEVEL%' + #13#10 + 'move /y "' + Done + '.part" "' + Done + '" >nul' + #13#10, False);
  Result := -1;
  if Exec(ExpandConstant('{cmd}'), '/c "' + Script + '"', '', SW_HIDE, ewNoWait, Code) then
  begin
    Waited := 0;
    while not FileExists(Done) and (Waited < 600000) do
    begin
      Pause(50);
      Waited := Waited + 50;
    end;
    if LoadStringsFromFile(Done, Lines) and (GetArrayLength(Lines) > 0) then
      Result := StrToIntDef(Trim(Lines[0]), -1);
  end;
  Log(Format('%s %s: %d', [Exe, Params, Result]));
end;
